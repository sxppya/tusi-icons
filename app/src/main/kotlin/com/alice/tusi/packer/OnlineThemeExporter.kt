package com.alice.tusi.packer

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.os.Build
import com.alice.tusi.catalog.CatalogData
import com.alice.tusi.catalog.HybridIconAssetStore
import com.alice.tusi.catalog.IconAssetKey
import com.alice.tusi.catalog.InstalledAppEntry
import com.alice.tusi.catalog.MappingBundle
import com.alice.tusi.studio.IconTransformEngine
import com.alice.tusi.studio.MixRecipe
import com.alice.tusi.studio.StudioRepository
import iconkit.ThemeArchive
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

enum class ThemeExportTarget(
    val label: String,
    val extension: String,
    val mimeType: String,
    val isVendorTheme: Boolean,
) {
    VIVO_ITZ("vivo / iQOO", "itz", "application/octet-stream", true),
    XIAOMI_MTZ("小米 / 澎湃", "mtz", "application/octet-stream", true),
    HUAWEI_HWT("华为", "hwt", "application/octet-stream", true),
    HONOR_HNT("荣耀", "hnt", "application/octet-stream", true),
    COLOR_THEME("OPPO / 一加 / 真我", "theme", "application/octet-stream", true),
    CUSTOM_APK("个性版 APK", "apk", "application/vnd.android.package-archive", false),
    MAGISK("Magisk / KernelSU", "zip", "application/zip", false),
    PNG_ZIP("透明 PNG 包", "zip", "application/zip", false);

    fun suggestedFileName(styleId: String): String = when (this) {
        CUSTOM_APK -> "tusi-custom-$styleId.apk"
        MAGISK -> "tusi-magisk-$styleId.zip"
        PNG_ZIP -> "tusi-png-$styleId.zip"
        else -> "tusi-$styleId.$extension"
    }
}

data class ThemeExportOptions(
    val vivoCompat192: Boolean = false,
    val miuiUiVersion: Int = 15,
    val colorEditorVersion: String = ThemeArchive.DEFAULT_COLOR_EDITOR_VERSION,
)

data class OnlineThemeResult(
    val outputFile: File,
    val iconCount: Int,
    val outputBytes: Long,
)

/**
 * Online multi-vendor theme & module exporter powered by shared iconkit.ThemeArchive.
 * Uses only public android.os.Build fields for brand detection (no SystemProperties reflection).
 */
object OnlineThemeExporter {
    fun detectDeviceTarget(): ThemeExportTarget {
        val brand = (Build.BRAND ?: "").lowercase(Locale.ROOT)
        val maker = (Build.MANUFACTURER ?: "").lowercase(Locale.ROOT)
        val combined = "$brand $maker"
        return when {
            "vivo" in combined || "iqoo" in combined -> ThemeExportTarget.VIVO_ITZ
            "xiaomi" in combined || "redmi" in combined || "poco" in combined -> ThemeExportTarget.XIAOMI_MTZ
            "honor" in combined || "hihonor" in combined -> ThemeExportTarget.HONOR_HNT
            "huawei" in combined -> ThemeExportTarget.HUAWEI_HWT
            "oppo" in combined || "oneplus" in combined || "realme" in combined || "oplus" in combined -> ThemeExportTarget.COLOR_THEME
            else -> ThemeExportTarget.VIVO_ITZ
        }
    }

    fun isVivoDevice(): Boolean = detectDeviceTarget() == ThemeExportTarget.VIVO_ITZ

    internal fun renderMaskedPackageBytes(
        context: Context,
        packageName: String,
        recipe: MixRecipe,
        outputSize: Int,
    ): ByteArray? = runCatching {
        val d = context.packageManager.getApplicationIcon(packageName)
        val raw = Bitmap.createBitmap(outputSize, outputSize, Bitmap.Config.ARGB_8888)
        val c = Canvas(raw)
        d.setBounds(0, 0, outputSize, outputSize)
        d.draw(c)
        val styled = IconTransformEngine.renderMaskedAppBitmap(
            src = raw,
            primaryStyleId = recipe.primaryStyleId,
            appearanceCode = recipe.appearanceCode,
            outputSize = outputSize,
        )
        try {
            val out = java.io.ByteArrayOutputStream(24 * 1024)
            styled.compress(Bitmap.CompressFormat.PNG, 100, out)
            out.toByteArray()
        } finally {
            if (styled !== raw && !styled.isRecycled) styled.recycle()
            if (!raw.isRecycled) raw.recycle()
        }
    }.getOrNull()

    fun defaultMiuiUiVersion(): Int = if (Build.VERSION.SDK_INT >= 35) 17 else 15

    fun defaultColorEditorVersion(): String = when {
        Build.VERSION.SDK_INT >= 36 -> "16000"
        Build.VERSION.SDK_INT == 35 -> "15000"
        Build.VERSION.SDK_INT == 34 -> "14000"
        else -> ThemeArchive.DEFAULT_COLOR_EDITOR_VERSION
    }

    fun resolveArchiveFormat(
        target: ThemeExportTarget,
        options: ThemeExportOptions = ThemeExportOptions(),
    ): ThemeArchive.Format = when (target) {
        ThemeExportTarget.VIVO_ITZ -> if (options.vivoCompat192) ThemeArchive.Format.ITZ_COMPAT else ThemeArchive.Format.ITZ
        ThemeExportTarget.XIAOMI_MTZ -> ThemeArchive.Format.MTZ
        ThemeExportTarget.HUAWEI_HWT -> ThemeArchive.Format.HWT
        ThemeExportTarget.HONOR_HNT -> ThemeArchive.Format.HNT
        ThemeExportTarget.COLOR_THEME -> ThemeArchive.Format.COLOR
        ThemeExportTarget.MAGISK -> if (isVivoDevice()) ThemeArchive.Format.MAGISK_VIVO else ThemeArchive.Format.MAGISK
        ThemeExportTarget.PNG_ZIP, ThemeExportTarget.CUSTOM_APK -> ThemeArchive.Format.ZIP
    }

    suspend fun exportThemeToFile(
        context: Context,
        target: ThemeExportTarget,
        options: ThemeExportOptions,
        outputFile: File,
        recipe: MixRecipe,
        installedApps: List<InstalledAppEntry>,
        catalog: CatalogData,
        mapping: MappingBundle,
        assetStore: HybridIconAssetStore,
        studioRepo: StudioRepository,
        includeCoreApps: Boolean = false,
        cancelled: AtomicBoolean = AtomicBoolean(false),
        onProgress: (String, Int) -> Unit = { _, _ -> },
    ): Result<OnlineThemeResult> = withContext(Dispatchers.IO) {
        runCatching {
            val format = resolveArchiveFormat(target, options)
            val canvasSize = format.canvas()
            val inset = format.inset()

            val remoteNeeded = LinkedHashSet<IconAssetKey>()
            val resolvedMap = LinkedHashMap<String, ResolvedIconSource>()
            val resolvedByComponent = LinkedHashMap<String, ResolvedIconSource>()
            val installedPkgSet = HashSet<String>(installedApps.size)
            for (app in installedApps) {
                if (cancelled.get()) error("已取消导出")
                installedPkgSet.add(app.packageName)
                val src = CustomApkPacker.resolveSourceForApp(app, recipe, catalog, mapping)
                // Same package may expose several launcher entries (e.g. 电话/联系人
                // both com.android.contacts); MTZ keeps one icon per package, so an
                // adapted source must never be overwritten by a masked/unadapted one.
                fun rank(v: ResolvedIconSource): Int = when (v) {
                    is ResolvedIconSource.RemoteAsset, is ResolvedIconSource.LocalFile -> 3
                    is ResolvedIconSource.MaskedOriginal -> 2
                    ResolvedIconSource.Unadapted -> 1
                    ResolvedIconSource.KeepOriginal -> 0
                }
                if (src !is ResolvedIconSource.KeepOriginal &&
                    (src !is ResolvedIconSource.Unadapted || recipe.unadaptedMask)
                ) {
                    resolvedByComponent[app.flatComponent] = src
                    if (src is ResolvedIconSource.RemoteAsset) remoteNeeded.add(src.key)
                }
                val existing = resolvedMap[app.packageName]
                if (existing == null || rank(src) > rank(existing)) {
                    when (src) {
                        is ResolvedIconSource.RemoteAsset -> {
                            remoteNeeded.add(src.key)
                            resolvedMap[app.packageName] = src
                        }
                        is ResolvedIconSource.LocalFile,
                        is ResolvedIconSource.MaskedOriginal,
                        -> resolvedMap[app.packageName] = src
                        ResolvedIconSource.Unadapted -> if (recipe.unadaptedMask) {
                            resolvedMap[app.packageName] = src
                        }
                        ResolvedIconSource.KeepOriginal -> Unit
                    }
                } else if (src is ResolvedIconSource.RemoteAsset) {
                    remoteNeeded.add(src.key)
                }
            }
            val coreExtras = if (includeCoreApps) {
                CustomApkPacker.resolveCoreExtras(
                    recipe = recipe,
                    catalog = catalog,
                    mapping = mapping,
                    excludedComponents = emptySet(),
                    excludedPackages = installedPkgSet,
                ).also { extras ->
                    for (entry in extras) {
                        if (entry.packages.isNotEmpty() || entry.components.isNotEmpty()) {
                            remoteNeeded.add(entry.key)
                        }
                    }
                }
            } else {
                emptyList()
            }
            if (resolvedMap.isEmpty() && coreExtras.isEmpty()) {
                throw IllegalStateException("未匹配到可导出的图标，请检查网络或切换主风格")
            }

            onProgress("拉取图标 0 / ${remoteNeeded.size}", 12)
            var fetched = assetStore.prefetch(remoteNeeded.toList()) { done, total ->
                val pct = 12 + ((done * 58f) / total.coerceAtLeast(1)).toInt()
                onProgress("拉取图标 $done / $total", pct)
            }
            // One retry pass for transient CDN failures; missing icons were
            // previously dropped silently, leaving those apps unthemed.
            val missingKeys = remoteNeeded.filter { it !in fetched }
            if (missingKeys.isNotEmpty()) {
                onProgress("重试拉取 ${missingKeys.size} 枚图标", 70)
                fetched = fetched + assetStore.prefetch(missingKeys)
            }
            if (cancelled.get()) error("已取消导出")

            val iconBytesByPkg = LinkedHashMap<String, ByteArray>()
            val iconKeys = LinkedHashMap<String, String>()
            for ((pkg, src) in resolvedMap) {
                val finalBytes = when (src) {
                    is ResolvedIconSource.RemoteAsset -> fetched[src.key]?.let { raw ->
                        if (IconTransformEngine.needsTransform(recipe.appearanceCode, src.regionBadge)) {
                            IconTransformEngine.transformPngBytes(
                                raw,
                                recipe.appearanceCode,
                                src.key.styleId,
                                src.key.iconId,
                                src.brandHex,
                                src.regionBadge,
                                canvasSize,
                            )
                        } else {
                            raw
                        }
                    }
                    is ResolvedIconSource.LocalFile -> studioRepo.localIconBytes(src.fileName)?.let { raw ->
                        if (IconTransformEngine.needsTransform(recipe.appearanceCode, src.regionBadge)) {
                            IconTransformEngine.transformPngBytes(
                                raw,
                                recipe.appearanceCode,
                                recipe.primaryStyleId,
                                null,
                                src.brandHex,
                                src.regionBadge,
                                canvasSize,
                            )
                        } else {
                            raw
                        }
                    }
                    is ResolvedIconSource.MaskedOriginal,
                    ResolvedIconSource.Unadapted,
                    -> renderMaskedPackageBytes(context, pkg, recipe, canvasSize)
                    ResolvedIconSource.KeepOriginal -> null
                } ?: continue
                iconBytesByPkg[pkg] = finalBytes
                iconKeys[pkg] = pkg
            }

            // MIUI themes also match activity-named icons; multi-entry packages
            // (电话/联系人) need one file per launcher activity, otherwise only
            // one entry gets themed.
            for ((component, src) in resolvedByComponent) {
                val pkg = component.substringBefore('/')
                val activity = component.substringAfter('/', "")
                if (activity.isEmpty()) continue
                val bytes = when (src) {
                    is ResolvedIconSource.RemoteAsset -> fetched[src.key]?.let { raw ->
                        if (IconTransformEngine.needsTransform(recipe.appearanceCode, src.regionBadge)) {
                            IconTransformEngine.transformPngBytes(
                                raw, recipe.appearanceCode, src.key.styleId, src.key.iconId,
                                src.brandHex, src.regionBadge, canvasSize,
                            )
                        } else raw
                    }
                    is ResolvedIconSource.LocalFile -> studioRepo.localIconBytes(src.fileName)
                    is ResolvedIconSource.MaskedOriginal,
                    ResolvedIconSource.Unadapted,
                    -> renderMaskedPackageBytes(context, pkg, recipe, canvasSize)
                    ResolvedIconSource.KeepOriginal -> null
                } ?: continue
                val compKey = "comp_$component"
                iconBytesByPkg[compKey] = bytes
                iconKeys["$pkg.$activity"] = compKey
            }

            // Core extras are apps not installed yet. HyperOS launcher matches
            // activity-named icon files, so a package-named file alone leaves a
            // newly installed app unthemed until the theme is re-exported with
            // the app installed. Write activity-named files for core extras
            // too, mirroring the installed-app path above. The old 1950 cap
            // assumed one file per extra; formats with a higher vendor limit
            // (MTZ allows 18000 icons / 240 MB, enforced in ThemeArchive) get
            // room for the activity duplicates.
            val coreCap = if (format.maxIcons() <= 2000) 1950 else 8000
            for (entry in coreExtras) {
                if (cancelled.get()) error("已取消导出")
                if (iconKeys.size >= coreCap) break
                val remainingPkgs = entry.packages.filter { it !in iconKeys }
                val remainingComps = entry.components.filter { component ->
                    val pkg = component.substringBefore('/')
                    val activity = component.substringAfter('/', "")
                    activity.isNotEmpty() && pkg !in installedPkgSet &&
                        "$pkg.${if (activity.startsWith(".")) pkg + activity else activity}" !in iconKeys
                }
                if (remainingPkgs.isEmpty() && remainingComps.isEmpty()) continue
                val raw = fetched[entry.key] ?: continue
                val finalBytes = if (IconTransformEngine.needsTransform(recipe.appearanceCode, null)) {
                    IconTransformEngine.transformPngBytes(
                        raw,
                        recipe.appearanceCode,
                        entry.key.styleId,
                        entry.key.iconId,
                        entry.brandHex,
                        null,
                        canvasSize,
                    )
                } else {
                    raw
                }
                val sharedKey = "core_${entry.itemId}"
                iconBytesByPkg[sharedKey] = finalBytes
                // Activity-named first: that is the file the launcher matches,
                // so it must survive if a cap truncates the tail.
                for (component in remainingComps) {
                    if (iconKeys.size >= coreCap) break
                    val pkg = component.substringBefore('/')
                    val activity = component.substringAfter('/', "")
                    val activityName = if (activity.startsWith(".")) pkg + activity else activity
                    iconKeys["$pkg.$activityName"] = sharedKey
                }
                for (pkg in remainingPkgs) {
                    if (iconKeys.size >= coreCap) break
                    iconKeys[pkg] = sharedKey
                }
            }

            if (iconKeys.isEmpty()) {
                throw IllegalStateException("未获取到可用图标，请稍后重试")
            }

            val packMeta = catalog.packById[recipe.primaryStyleId]
            val packName = (packMeta?.name ?: "吐司图标").removeSuffix("图标包")
            val stamp = java.text.SimpleDateFormat("MMdd-HHmm", java.util.Locale.US).format(java.util.Date())
            val title = "$packName · ${recipe.name} · $stamp"
            val orderedKeys = iconKeys.keys.toList()
            val renderer = object : ThemeArchive.Renderer {
                override fun icon(key: String, out: OutputStream) {
                    val bytes = iconBytesByPkg[key] ?: return
                    val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return
                    val canvasBmp = Bitmap.createBitmap(canvasSize, canvasSize, Bitmap.Config.ARGB_8888)
                    try {
                        val canvas = Canvas(canvasBmp)
                        val inner = (canvasSize - inset * 2).coerceAtLeast(16).toFloat()
                        val ratio = minOf(inner / bmp.width.coerceAtLeast(1), inner / bmp.height.coerceAtLeast(1))
                        val w = bmp.width * ratio
                        val h = bmp.height * ratio
                        val left = (canvasSize - w) / 2f
                        val top = (canvasSize - h) / 2f
                        canvas.drawBitmap(
                            bmp,
                            null,
                            RectF(left, top, left + w, top + h),
                            Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG),
                        )
                        canvasBmp.compress(Bitmap.CompressFormat.PNG, 100, out)
                    } finally {
                        canvasBmp.recycle()
                        bmp.recycle()
                    }
                }

                override fun preview(offset: Int, cols: Int, rows: Int, w: Int, h: Int, png: Boolean, out: OutputStream) {
                    val previewBmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                    try {
                        val canvas = Canvas(previewBmp)
                        canvas.drawColor(0xFFF6F2EC.toInt())
                        val padX = w * 0.08f
                        val padY = h * 0.14f
                        val cellW = (w - padX * 2) / cols.coerceAtLeast(1)
                        val cellH = (h - padY * 2) / rows.coerceAtLeast(1)
                        val iconSize = minOf(cellW, cellH) * 0.68f
                        val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
                        val maxCount = cols * rows
                        for (i in 0 until maxCount) {
                            val keyIdx = offset + i
                            if (keyIdx >= orderedKeys.size) break
                            val assetKey = iconKeys[orderedKeys[keyIdx]] ?: continue
                            val raw = iconBytesByPkg[assetKey] ?: continue
                            val bmp = BitmapFactory.decodeByteArray(raw, 0, raw.size) ?: continue
                            val c = i % cols
                            val r = i / cols
                            val cx = padX + c * cellW + cellW / 2f
                            val cy = padY + r * cellH + cellH / 2f
                            canvas.drawBitmap(
                                bmp,
                                null,
                                RectF(cx - iconSize / 2f, cy - iconSize / 2f, cx + iconSize / 2f, cy + iconSize / 2f),
                                paint,
                            )
                            bmp.recycle()
                        }
                        val fmt = if (png) Bitmap.CompressFormat.PNG else Bitmap.CompressFormat.JPEG
                        val quality = if (png) 100 else 88
                        previewBmp.compress(fmt, quality, out)
                    } finally {
                        previewBmp.recycle()
                    }
                }
            }

            onProgress("封装 .${target.extension} 文件…", 82)
            outputFile.parentFile?.mkdirs()
            val tmp = File(outputFile.parentFile, "${outputFile.name}.tmp")
            val archiveDir = File(context.cacheDir, "theme-export-tmp").apply { mkdirs() }
            try {
                val res = FileOutputStream(tmp).use { fos ->
                    ThemeArchive.write(
                        fos,
                        format,
                        title,
                        "tusi-${recipe.primaryStyleId}",
                        "Tusi Icons",
                        packMeta?.version ?: "1.0.0",
                        options.colorEditorVersion,
                        iconKeys,
                        renderer,
                        archiveDir,
                        { cancelled.get() },
                        false,
                        false,
                        false,
                        options.miuiUiVersion < 15,
                        true,
                        options.miuiUiVersion,
                    )
                }
                if (!tmp.renameTo(outputFile)) {
                    tmp.copyTo(outputFile, overwrite = true)
                    tmp.delete()
                }
                onProgress("导出完成", 100)
                OnlineThemeResult(
                    outputFile = outputFile,
                    iconCount = res.written,
                    outputBytes = outputFile.length(),
                )
            } finally {
                if (tmp.exists()) tmp.delete()
                archiveDir.deleteRecursively()
            }
        }
    }
}
