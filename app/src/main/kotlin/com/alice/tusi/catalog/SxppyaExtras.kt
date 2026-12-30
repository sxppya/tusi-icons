package com.alice.tusi.catalog

/** sxppya 自用补充：方糖风格 14 枚本地内置图标（assets/sxppya/<id>.png）。 */
object SxppyaExtras {
    data class Extra(val id: String, val name: String, val category: String, val pkg: String)

    val extras: List<Extra> = listOf(
        Extra("app_kaye_lianmeng", "卡业联盟", "金融", "come.kayelianmeng"),
        Extra("app_skin_editor", "皮肤编辑器", "个性化", ""),
        Extra("app_pure_reader", "轻享阅", "新闻阅读", "com.highcapable.purereader"),
        Extra("app_keyvault", "私人钥库", "工具", "top.xppya.keyvault"),
        Extra("app_signal_detector", "信号检测仪", "工具", "com.lefan.signal"),
        Extra("app_ruler", "掌上尺子", "工具", "com.exeysoft.ruler"),
        Extra("app_zhangshang_fugui", "掌上富贵", "金融", "net.fglt.app"),
        Extra("app_anywhere", "Anywhere-", "玩机工具", "com.absinthe.anywhere_"),
        Extra("app_chenaxic", "ChenAxic", "玩机工具", "com.ChenXluk.org"),
        Extra("app_fonttool", "FontTool", "个性化", "xyz.llqt.fonttool"),
        Extra("app_opusetta", "Opusetta", "玩机工具", "io.github.shintokosei.opusetta"),
        Extra("app_sim_air", "SIM Air", "工具", "com.simair.app"),
        Extra("app_play_integrity_checker", "Simple Play Integrity Checker", "玩机工具", "com.henrikherzig.playintegritychecker"),
        Extra("app_wxhelper", "WxHelper", "玩机工具", "com.mfxiao.wxhelper"),
    )

    val ids: Set<String> = extras.map { it.id }.toSet()

    fun mergeCatalog(data: CatalogData): CatalogData {
        val sugarBit = data.packById["sugar"]?.bitIndex ?: return data
        val existing = data.items.map { it.id }.toSet()
        val added = extras.filter { it.id !in existing }.map {
            CatalogItem(
                id = it.id,
                name = it.name,
                category = it.category,
                packages = if (it.pkg.isEmpty()) emptyList() else listOf(it.pkg),
                tier = "",
                aliases = emptyList(),
                mainMask = 1 shl sugarBit,
                series = null,
                updatedAtSec = 0L,
            )
        }
        if (added.isEmpty()) return data
        return data.copy(items = data.items + added)
    }

    fun mergeMapping(bundle: MappingBundle): MappingBundle {
        val pkgMap = LinkedHashMap(bundle.packageToDrawable)
        extras.forEach { if (it.pkg.isNotEmpty()) pkgMap[it.pkg] = it.id }
        return bundle.copy(packageToDrawable = pkgMap)
    }
}
