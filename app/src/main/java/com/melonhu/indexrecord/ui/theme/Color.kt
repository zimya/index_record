package com.melonhu.indexrecord.ui.theme

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import com.melonhu.indexrecord.legacy.LegacyRecordCompat
import com.melonhu.indexrecord.plugin.DynamicPlatformRegistry

val IndexWhite = Color(0xFFFDFDFD)
val IndexBlue = Color(0xFF87CEEB)
val IndexGold = Color(0xFFD4AF37)
val IndexDarkBlue = Color(0xFF4682B4)
val IndexPink = Color(0xFFFFB6C1)

val Purple80 = Color(0xFFD0BCFF)
val PurpleGrey80 = Color(0xFFCCC2DC)
val Pink80 = Color(0xFFEFB8C8)

val Purple40 = Color(0xFF6650a4)
val PurpleGrey40 = Color(0xFF625b71)
val Pink40 = Color(0xFF7d5260)

// --- 平台品牌主色与延伸色 ---

// 豆瓣绿
val DoubanGreen = Color(0xFF2E963D)
val DoubanGreenLightContainer = Color(0xFFE8F5E9)
val DoubanGreenLightText = Color(0xFF1B5E20)
val DoubanGreenDarkContainer = Color(0xFF14301B)
val DoubanGreenDarkText = Color(0xFF74C682)

// 知乎蓝
val ZhihuBlue = Color(0xFF0084FF)
val ZhihuBlueLightContainer = Color(0xFFE8F3FF)
val ZhihuBlueLightText = Color(0xFF0066CC)
val ZhihuBlueDarkContainer = Color(0xFF102842)
val ZhihuBlueDarkText = Color(0xFF70B8FF)

// 贴吧蓝紫
val TiebaBlue = Color(0xFF4E6EF2)
val TiebaLightContainer = Color(0xFFEDF1FF)
val TiebaLightText = Color(0xFF3050D6)
val TiebaDarkContainer = Color(0xFF15224D)
val TiebaDarkText = Color(0xFF8AA3FF)

val WeiboOrange = Color(0xFFE96B10)

val RedditOrange = Color(0xFFFF4500)
val RedditLightContainer = Color(0xFFFFEDE5)
val RedditLightText = Color(0xFFA92E00)
val RedditDarkContainer = Color(0xFF3C1D12)
val RedditDarkText = Color(0xFFFFAB87)

// 𝕏 黑
val XBlack = Color(0xFF000000)
val XLightContainer = Color(0xFFF0F0F0)
val XLightText = Color(0xFF0F1419)
val XDarkContainer = Color(0xFF242628)
val XDarkText = Color(0xFFE7E9EA)

// 酷安绿
val CoolapkGreen = Color(0xFF0FB066)
val CoolapkLightContainer = Color(0xFFE8F8F0)
val CoolapkLightText = Color(0xFF0A6E3F)
val CoolapkDarkContainer = Color(0xFF143826)
val CoolapkDarkText = Color(0xFF7AE0AA)

// 虎扑红
val HupuRed = Color(0xFFC60100)
val HupuRedLightContainer = Color(0xFFFFEBEE)
val HupuRedLightText = Color(0xFFB71C1C)
val HupuRedDarkContainer = Color(0xFF3A1012)
val HupuRedDarkText = Color(0xFFFF8A85)

// 小黑盒深灰
val XiaoheiheDark = Color(0xFF383C3F)
val XiaoheiheLightContainer = Color(0xFFEBECEE)
val XiaoheiheLightText = Color(0xFF202326)
val XiaoheiheDarkContainer = Color(0xFF232628)
val XiaoheiheDarkText = Color(0xFFDCDFE2)

// NGA 琥珀棕
val NgaAmber = Color(0xFFB4691E)
val NgaLightContainer = Color(0xFFFFF3E0)
val NgaLightText = Color(0xFF7A440F)
val NgaDarkContainer = Color(0xFF3B2611)
val NgaDarkText = Color(0xFFFFCA8A)

// B 站粉
val BilibiliPink = Color(0xFFFB7299)
private val BilibiliLightContainer = Color(0xFFFFEDF3)
private val BilibiliLightText = Color(0xFF97284D)
private val BilibiliDarkContainer = Color(0xFF3B1D29)
private val BilibiliDarkText = Color(0xFFFF9FBB)

// 网易云音乐红
val NeteaseRed = Color(0xFFEC4141)
private val NeteaseLightContainer = Color(0xFFFFECEC)
private val NeteaseLightText = Color(0xFFA81D1D)
private val NeteaseDarkContainer = Color(0xFF3E1818)
private val NeteaseDarkText = Color(0xFFFF9B9B)

data class PlatformThemeColor(
    val brand: Color,
    val container: Color,
    val text: Color
)

private fun parseDynamicBrandColor(platform: String): Color? {
    val snap = DynamicPlatformRegistry.current
    val resolvedPlatform = snap.packageToPlatformId[platform] ?: platform
    val hex = snap.descriptor(resolvedPlatform)?.brandColor?.trim()?.removePrefix("#").orEmpty()
    if (hex.length != 6 && hex.length != 8) return null
    val parsed = hex.toLongOrNull(16) ?: return null
    val argb = if (hex.length == 6) (0xFF000000L or parsed) else parsed
    return Color(argb.toInt())
}

fun getPlatformBrandColor(platform: String): Color? {
    parseDynamicBrandColor(platform)?.let { return it }
    return LegacyRecordCompat.resolveLegacyThemeColors(platform)?.let { Color(it.brand.toInt()) }
}

/**
 * Resolves list-card badge container & text colors from plugin manifest (`badgeBgColor` / `badgeTextColor`)
 * or falls back to the platform's theme container/text pair.
 */
fun getPlatformBadgeColors(platform: String, isDark: Boolean): Pair<Color, Color> {
    DynamicPlatformRegistry.badgeColorsFor(platform)?.let { (bgArgb, fgArgb) ->
        return Color(bgArgb.toInt()) to Color(fgArgb.toInt())
    }
    val theme = getPlatformThemeColor(platform, isDark)
    return theme.container to theme.text
}

fun getPlatformThemeColor(platform: String, isDark: Boolean): PlatformThemeColor {
    val dynamicBrand = parseDynamicBrandColor(platform)
    if (dynamicBrand != null) {
        return if (isDark) {
            PlatformThemeColor(
                brand = dynamicBrand,
                container = lerp(dynamicBrand, Color(0xFF1A1C1E), 0.78f),
                text = lerp(dynamicBrand, Color.White, 0.55f)
            )
        } else {
            PlatformThemeColor(
                brand = dynamicBrand,
                container = lerp(dynamicBrand, Color.White, 0.86f),
                text = lerp(dynamicBrand, Color.Black, 0.35f)
            )
        }
    }
    val legacy = LegacyRecordCompat.resolveLegacyThemeColors(platform)
    if (legacy != null) {
        return if (isDark) {
            PlatformThemeColor(
                brand = Color(legacy.brand.toInt()),
                container = Color(legacy.darkContainer.toInt()),
                text = Color(legacy.darkText.toInt())
            )
        } else {
            PlatformThemeColor(
                brand = Color(legacy.brand.toInt()),
                container = Color(legacy.lightContainer.toInt()),
                text = Color(legacy.lightText.toInt())
            )
        }
    }
    return if (isDark) {
        PlatformThemeColor(IndexBlue, Color(0xFF2A2B30), Color(0xFFD0D0D5))
    } else {
        PlatformThemeColor(IndexDarkBlue, Color(0xFFF0F0F3), Color(0xFF4A4B50))
    }
}
