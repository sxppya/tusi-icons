package com.alice.tusi.catalog

import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.LruCache
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.ConcurrentHashMap
import java.util.zip.ZipFile

enum class IconAssetKind(val pathSegment: String) {
    MAIN("main"),
    SERIES("series"),
    ORIGINAL("originals"),
}

data class IconAssetKey(
    val styleId: String,
    val kind: IconAssetKind,
    val iconId: String,
) {
    val normalizedStyle: String get() = normalizeStyleId(styleId)
    val cacheKey: String get() = "$normalizedStyle/${kind.pathSegment}/$iconId"
}

/**
 * Hybrid local-first + CDN on-demand icon asset loader.
 * Lookup order:
 * 1. Installed official Toast icon pack APK (0 network traffic, instant)
 * 2. Local disk cache (cacheDir/icon-cache/, LRU trimmed to 256 MiB)
 * 3. tusi.cc CDN (/img/<styleId>/<main|series>/<iconId>.png)
 */
class HybridIconAssetStore(
    context: Context,
    private val imageBaseUrl: String = RemoteCatalogRepository.DEFAULT_IMAGE_BASE_URL,
    private val mirrorPrefixes: List<String> = DEFAULT_MIRROR_PREFIXES,
) {
    private val appContext = context.applicationContext
    private val diskCacheDir = File(appContext.cacheDir, "icon-cache").apply { mkdirs() }
    private val networkSemaphore = Semaphore(MAX_CONCURRENT_DOWNLOADS)
    private val apkPathCache = ConcurrentHashMap<String, String>()
    private val bitmapMemCache = object : LruCache<String, Bitmap>(MEM_CACHE_BYTES) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount
    }

    companion object {
        private const val MAX_CONCURRENT_DOWNLOADS = 8
        private const val MAX_DISK_CACHE_BYTES = 256L * 1024L * 1024L
        private const val MEM_CACHE_BYTES = 18 * 1024 * 1024
        private const val CONNECT_TIMEOUT_MS = 6_000
        private const val READ_TIMEOUT_MS = 12_000
        private val SAFE_ID_RE = Regex("^[a-z0-9_]+$")
        private val PNG_MAGIC = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
        private val WEBP_RIFF = byteArrayOf(0x52, 0x49, 0x46, 0x46)
        val DEFAULT_MIRROR_PREFIXES = listOf(
            "https://gh-proxy.com/",
            "https://gh-proxy.org/",
            "https://cdn.gh-proxy.org/",
            "https://edgeone.gh-proxy.org/",
        )

        internal fun looksLikeImageBytes(bytes: ByteArray): Boolean {
            if (bytes.size < 16) return false
            val isPng = PNG_MAGIC.indices.all { bytes[it] == PNG_MAGIC[it] }
            if (isPng) return true
            val isWebp = WEBP_RIFF.indices.all { bytes[it] == WEBP_RIFF[it] } &&
                bytes[8] == 'W'.code.toByte() &&
                bytes[9] == 'E'.code.toByte() &&
                bytes[10] == 'B'.code.toByte() &&
                bytes[11] == 'P'.code.toByte()
            return isWebp
        }
    }

    fun invalidateInstalledApkCache() {
        apkPathCache.clear()
    }

    fun diskCacheSizeBytes(): Long = computeDirSize(diskCacheDir)

    fun clearDiskCache(): Long {
        val before = diskCacheSizeBytes()
        bitmapMemCache.evictAll()
        diskCacheDir.deleteRecursively()
        diskCacheDir.mkdirs()
        return before
    }

    fun clearMemoryCache() {
        bitmapMemCache.evictAll()
    }

    suspend fun loadBytes(key: IconAssetKey): ByteArray? = withContext(Dispatchers.IO) {
        if (!SAFE_ID_RE.matches(key.iconId)) return@withContext null

        // 0. sxppya bundled extras (sugar style, local assets).
        if (key.kind == IconAssetKind.MAIN && key.normalizedStyle == "sugar" && key.iconId in SxppyaExtras.ids) {
            runCatching {
                appContext.assets.open("sxppya/${key.iconId}.png").use { it.readBytes() }
            }.getOrNull()?.takeIf { looksLikeImageBytes(it) }?.let { return@withContext it }
        }

        // 1. Installed official APK (zero network).
        readFromInstalledApk(key)?.let { return@withContext it }

        // 2. Local disk cache.
        val cachedFile = diskFileFor(key)
        if (cachedFile.isFile && cachedFile.length() > 16L) {
            runCatching { cachedFile.readBytes() }
                .getOrNull()
                ?.takeIf { looksLikeImageBytes(it) }
                ?.let {
                    cachedFile.setLastModified(System.currentTimeMillis())
                    return@withContext it
                }
        }

        // 3. Remote CDN fetch with single retry.
        networkSemaphore.withPermit {
            val remote = fetchFromCdn(key) ?: fetchFromCdn(key) ?: return@withPermit null
            runCatching {
                cachedFile.parentFile?.mkdirs()
                val tmp = File(cachedFile.parentFile, "${cachedFile.name}.tmp")
                tmp.writeBytes(remote)
                if (!tmp.renameTo(cachedFile)) {
                    tmp.copyTo(cachedFile, overwrite = true)
                    tmp.delete()
                }
            }
            remote
        }
    }

    suspend fun loadBitmap(key: IconAssetKey, maxPx: Int = 160): Bitmap? {
        val memKey = "${key.cacheKey}@$maxPx"
        bitmapMemCache.get(memKey)?.takeIf { !it.isRecycled }?.let { return it }

        val bytes = loadBytes(key) ?: return null
        val bmp = withContext(Dispatchers.Default) {
            decodeSampled(bytes, maxPx)
        } ?: return null
        bitmapMemCache.put(memKey, bmp)
        return bmp
    }

    suspend fun prefetch(
        keys: List<IconAssetKey>,
        onProgress: (done: Int, total: Int) -> Unit = { _, _ -> },
    ): Map<IconAssetKey, ByteArray> = coroutineScope {
        val distinct = keys.distinct()
        val total = distinct.size
        if (total == 0) return@coroutineScope emptyMap()
        val doneCounter = java.util.concurrent.atomic.AtomicInteger(0)
        val pairs = distinct.map { k ->
            async(Dispatchers.IO) {
                val data = loadBytes(k)
                val done = doneCounter.incrementAndGet()
                if (done % 4 == 0 || done == total) {
                    onProgress(done, total)
                }
                if (data != null) k to data else null
            }
        }.awaitAll().filterNotNull()
        trimDiskCacheIfNeeded()
        pairs.toMap()
    }

    fun trimDiskCacheIfNeeded() {
        val total = diskCacheSizeBytes()
        if (total <= MAX_DISK_CACHE_BYTES) return
        val files = diskCacheDir.walkTopDown()
            .filter { it.isFile }
            .sortedBy { it.lastModified() }
            .toList()
        var current = total
        val target = (MAX_DISK_CACHE_BYTES * 0.80).toLong()
        for (f in files) {
            if (current <= target) break
            val len = f.length()
            if (f.delete()) {
                current -= len
            }
        }
    }

    private fun readFromInstalledApk(key: IconAssetKey): ByteArray? {
        if (key.kind == IconAssetKind.ORIGINAL) {
            val poolKey = OriginalsCatalogStore.originalsPoolKeyForStyle(key.normalizedStyle) ?: return null
            val candidatePkgs = when (poolKey) {
                "toast" -> listOf("com.alice.toast", "com.alice.toast.light")
                "crystal" -> listOf("com.alice.toast.ios6")
                else -> emptyList()
            }
            val origPaths = listOf(
                "assets/smartisan/${key.iconId}.webp",
                "assets/smartisan/${key.iconId}.png",
            )
            for (pkg in candidatePkgs) {
                val sourceDir = resolveInstalledApkPath(pkg) ?: continue
                val apkFile = File(sourceDir)
                if (!apkFile.isFile || !apkFile.canRead()) continue
                val found = runCatching {
                    ZipFile(apkFile).use { zip ->
                        for (path in origPaths) {
                            val entry = zip.getEntry(path) ?: continue
                            val bytes = zip.getInputStream(entry).use { it.readBytes() }
                            if (looksLikeImageBytes(bytes)) return@use bytes
                        }
                        null
                    }
                }.getOrNull()
                if (found != null) return found
            }
            return null
        }

        val pkg = officialPackageForStyle(key.normalizedStyle)
        val sourceDir = resolveInstalledApkPath(pkg) ?: return null
        val apkFile = File(sourceDir)
        if (!apkFile.isFile || !apkFile.canRead()) return null
        return runCatching {
            ZipFile(apkFile).use { zip ->
                val candidates = when (key.kind) {
                    IconAssetKind.SERIES -> listOf(
                        "assets/series/${key.iconId}.webp",
                        "assets/series/${key.iconId}.png",
                    )
                    IconAssetKind.MAIN -> if (key.iconId == "toast_self") {
                        listOf("res/mipmap-xxhdpi-v4/ic_launcher.png", "res/mipmap-xxhdpi/ic_launcher.png")
                    } else {
                        listOf(
                            "res/drawable-nodpi-v4/${key.iconId}.webp",
                            "res/drawable-nodpi-v4/${key.iconId}.png",
                        )
                    }
                    IconAssetKind.ORIGINAL -> emptyList()
                }
                for (path in candidates) {
                    val entry = zip.getEntry(path) ?: continue
                    val bytes = zip.getInputStream(entry).use { it.readBytes() }
                    if (looksLikeImageBytes(bytes)) return@use bytes
                }
                null
            }
        }.getOrNull()
    }

    private fun resolveInstalledApkPath(packageName: String): String? {
        apkPathCache[packageName]?.let { return it.ifEmpty { null } }
        val resolved = try {
            val info = appContext.packageManager.getApplicationInfo(packageName, PackageManager.GET_META_DATA)
            info.sourceDir.orEmpty()
        } catch (_: Exception) {
            ""
        }
        apkPathCache[packageName] = resolved
        return resolved.ifEmpty { null }
    }

    private fun fetchFromCdn(key: IconAssetKey): ByteArray? {
        if (key.kind == IconAssetKind.ORIGINAL) {
            val branch = OriginalsCatalogStore.originalsBranchForStyle(key.normalizedStyle) ?: return null
            val rawUrl = "https://raw.githubusercontent.com/Brhiza/tusi-icons/pack/$branch/assets/smartisan/${key.iconId}.png"
            val candidates = buildList {
                mirrorPrefixes.forEach { prefix ->
                    val clean = prefix.trim()
                    if (clean.startsWith("https://")) add("${clean.trimEnd('/')}/$rawUrl")
                }
                add(rawUrl)
            }.distinct()
            for (urlStr in candidates) {
                val bytes = fetchHttpsImage(urlStr)
                if (bytes != null) return bytes
            }
            return null
        }

        val base = imageBaseUrl.trimEnd('/')
        val urlStr = "$base/${key.normalizedStyle}/${key.kind.pathSegment}/${key.iconId}.png"
        return fetchHttpsImage(urlStr)
    }

    private fun fetchHttpsImage(urlStr: String): ByteArray? = runCatching {
        val url = URL(urlStr)
        if (url.protocol != "https") throw IOException("Non-HTTPS blocked")
        val conn = (url.openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = CONNECT_TIMEOUT_MS
            readTimeout = READ_TIMEOUT_MS
            setRequestProperty("User-Agent", "ToastIconAssistant/1.0")
        }
        try {
            if (conn.responseCode !in 200..299) return@runCatching null
            val bytes = conn.inputStream.use { it.readBytes() }
            if (looksLikeImageBytes(bytes)) bytes else null
        } finally {
            conn.disconnect()
        }
    }.getOrNull()

    private fun diskFileFor(key: IconAssetKey): File {
        val dirStyle = if (key.kind == IconAssetKind.ORIGINAL) {
            OriginalsCatalogStore.originalsPoolKeyForStyle(key.normalizedStyle) ?: key.normalizedStyle
        } else {
            key.normalizedStyle
        }
        return File(File(diskCacheDir, "$dirStyle/${key.kind.pathSegment}"), "${key.iconId}.png")
    }

    private fun decodeSampled(bytes: ByteArray, maxPx: Int): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var sample = 1
        while (bounds.outWidth / (sample * 2) >= maxPx && bounds.outHeight / (sample * 2) >= maxPx) {
            sample *= 2
        }
        val opts = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        return runCatching { BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts) }.getOrNull()
    }

    private fun computeDirSize(dir: File): Long {
        if (!dir.exists()) return 0L
        return dir.walkTopDown().filter { it.isFile }.sumOf { it.length() }
    }
}
