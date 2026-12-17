package com.haodaer.jitiao

import android.content.Context
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shadow

/**
 * 小极七套主题，与极播 Themes.kt 同槽位同色板（0 原色默认 / 1 天蓝 /
 * 2 金黄 / 3 正红 / 4 粉红 / 5 银白 / 6 纯黑）。壁纸与头像为窗边小极底图
 * （用户 2026-12-14 亲发，七套同姿势程序化换色），换色只动风衣+鞋子+
 * 发尾渐变，背景同色系。壁纸只跟随主题，没有自定义壁纸。
 *
 * 白天/夜晚是明暗两档，与主题正交：每套主题在两档下都带自己的色调。
 */
data class Pal(val ink: Color, val sub: Color, val glass: Color, val border: Color, val shadow: Shadow)

data class JitiaoThemeDef(
    val id: Int,
    val name: String,
    val wallpaperRes: Int,
    val avatarRes: Int,
    /** 通知小图标（扳手剪影预置本套主题色，七套各一份） */
    val statIconRes: Int,
    /** 白天档强调色（压深，保证白字按钮可读） */
    val deep: Color,
    /** 夜晚档强调色 = 极播同槽 primary */
    val bright: Color,
    val lightPal: Pal,
    val darkPal: Pal,
    /** 壁纸遮罩色（同色系深色，只压背景保可读） */
    val scrim: Color,
    val lightBg: Color,
    val lightVariant: Color,
    val darkScheme: ColorScheme
)

private fun lightPal(ink: Long, sub: Long, tint: Long, border: Color) = Pal(
    Color(ink), Color(sub), Color(tint).copy(alpha = 0.78f),
    border.copy(alpha = 0.65f),
    Shadow(Color.White.copy(alpha = 0.95f), Offset(0f, 1.5f), 5f)
)

private fun darkPal(ink: Long, sub: Long, glass: Long, border: Color) = Pal(
    Color(ink), Color(sub), Color(glass).copy(alpha = 0.80f),
    border.copy(alpha = 0.40f),
    Shadow(Color.Black.copy(alpha = 0.6f), Offset(0f, 1.5f), 5f)
)

object JitiaoThemes {
    val all: List<JitiaoThemeDef> = listOf(
        JitiaoThemeDef(
            0, "小极·原色", R.drawable.bg_yuanse, R.drawable.avatar_yuanse, R.drawable.ic_stat_wrench_yuanse,
            Color(0xFF0E9B78), Color(0xFF2FBF8F),
            lightPal(0xFF10231B, 0xFF3D5A4C, 0xFFCDEEDD, Color(0xFF2FBF8F)),
            darkPal(0xFFEDF5F0, 0xFFA9C6B8, 0xFF0B2018, Color(0xFF2FBF8F)),
            Color(0xFF04241A), Color(0xFFEAF6F1), Color(0xFFD8EEE4),
            darkColorScheme(
                primary = Color(0xFF2FBF8F), onPrimary = Color(0xFF06231A),
                secondary = Color(0xFF6FD3AE), onSecondary = Color(0xFF0A241B),
                background = Color(0xFF07120D), onBackground = Color(0xFFEDF5F0),
                surface = Color(0xFF11231A), onSurface = Color(0xFFEDF5F0),
                surfaceVariant = Color(0xFF1B3327), onSurfaceVariant = Color(0xFF92B3A1),
                error = Color(0xFFE57373), onError = Color(0xFF2B0A0A)
            )
        ),
        JitiaoThemeDef(
            1, "小极·天蓝", R.drawable.bg_tianlan, R.drawable.avatar_tianlan, R.drawable.ic_stat_wrench_tianlan,
            Color(0xFF1668C4), Color(0xFF4C9AFF),
            lightPal(0xFF101B2B, 0xFF3E5069, 0xFFCFE4FF, Color(0xFF4C9AFF)),
            darkPal(0xFFF2F4F7, 0xFFA9BAD2, 0xFF0D1830, Color(0xFF4C9AFF)),
            Color(0xFF06162E), Color(0xFFEAF1FB), Color(0xFFD6E4F7),
            darkColorScheme(
                primary = Color(0xFF4C9AFF), onPrimary = Color(0xFFFFFFFF),
                secondary = Color(0xFF7FB2F0), onSecondary = Color(0xFF0A1626),
                background = Color(0xFF0A1120), onBackground = Color(0xFFF2F4F7),
                surface = Color(0xFF131E33), onSurface = Color(0xFFF2F4F7),
                surfaceVariant = Color(0xFF1E2C49), onSurfaceVariant = Color(0xFF96A7C6),
                error = Color(0xFFE57373), onError = Color(0xFF2B0A0A)
            )
        ),
        JitiaoThemeDef(
            2, "小极·金黄", R.drawable.bg_jinhuang, R.drawable.avatar_jinhuang, R.drawable.ic_stat_wrench_jinhuang,
            Color(0xFF9A6A0A), Color(0xFFF0B64C),
            lightPal(0xFF2B2110, 0xFF635434, 0xFFF9E3B8, Color(0xFFF0B64C)),
            darkPal(0xFFF7F1E3, 0xFFCDBE9C, 0xFF201606, Color(0xFFF0B64C)),
            Color(0xFF2A1D02), Color(0xFFFBF4E2), Color(0xFFF3E5C2),
            darkColorScheme(
                primary = Color(0xFFF0B64C), onPrimary = Color(0xFF2A1D02),
                secondary = Color(0xFFFFCE7A), onSecondary = Color(0xFF2A1D02),
                background = Color(0xFF150F05), onBackground = Color(0xFFF7F1E3),
                surface = Color(0xFF251A0B), onSurface = Color(0xFFF7F1E3),
                surfaceVariant = Color(0xFF372812), onSurfaceVariant = Color(0xFFB5A88B),
                error = Color(0xFFE57373), onError = Color(0xFF2B0A0A)
            )
        ),
        JitiaoThemeDef(
            3, "小极·正红", R.drawable.bg_zhenghong, R.drawable.avatar_zhenghong, R.drawable.ic_stat_wrench_zhenghong,
            Color(0xFFD63A40), Color(0xFFE5484D),
            lightPal(0xFF2B1114, 0xFF6B4249, 0xFFF8D2D2, Color(0xFFE5484D)),
            darkPal(0xFFF8EFEF, 0xFFD3ADB2, 0xFF22090D, Color(0xFFE5484D)),
            Color(0xFF2E0B0A), Color(0xFFFBEEEE), Color(0xFFF5D9DB),
            darkColorScheme(
                primary = Color(0xFFE5484D), onPrimary = Color(0xFFFFFFFF),
                secondary = Color(0xFFFF7A72), onSecondary = Color(0xFF2E0B0A),
                background = Color(0xFF160709), onBackground = Color(0xFFF8EFEF),
                surface = Color(0xFF271014), onSurface = Color(0xFFF8EFEF),
                surfaceVariant = Color(0xFF3A1A1F), onSurfaceVariant = Color(0xFFBE9AA0),
                error = Color(0xFFFF8A80), onError = Color(0xFF2B0A0A)
            )
        ),
        JitiaoThemeDef(
            4, "小极·粉红", R.drawable.bg_fenhong, R.drawable.avatar_fenhong, R.drawable.ic_stat_wrench_fenhong,
            Color(0xFFD94F82), Color(0xFFFF87B0),
            lightPal(0xFF2B1220, 0xFF6B4457, 0xFFF8D0E0, Color(0xFFFF87B0)),
            darkPal(0xFFFBEEF3, 0xFFD9B4C3, 0xFF240B18, Color(0xFFFF87B0)),
            Color(0xFF2E0A1B), Color(0xFFFBEFF4), Color(0xFFF6DCE7),
            darkColorScheme(
                primary = Color(0xFFFF87B0), onPrimary = Color(0xFF2E0A1B),
                secondary = Color(0xFFFFB3CC), onSecondary = Color(0xFF33101F),
                background = Color(0xFF170810), onBackground = Color(0xFFFBEEF3),
                surface = Color(0xFF291019), onSurface = Color(0xFFFBEEF3),
                surfaceVariant = Color(0xFF3D1C2A), onSurfaceVariant = Color(0xFFC7A3B2),
                error = Color(0xFFE57373), onError = Color(0xFF2B0A0A)
            )
        ),
        JitiaoThemeDef(
            5, "小极·银白", R.drawable.bg_yinbai, R.drawable.avatar_yinbai, R.drawable.ic_stat_wrench_yinbai,
            Color(0xFF1668C4), Color(0xFF4C9AFF),
            lightPal(0xFF14181D, 0xFF49525E, 0xFFDCE6F2, Color(0xFF8FA3B8)),
            darkPal(0xFFF2F4F7, 0xFFAEB8C2, 0xFF161C24, Color(0xFF8FA3B8)),
            Color(0xFF1A2531), Color(0xFFF6F7F9), Color(0xFFE3E7ED),
            darkColorScheme(
                primary = Color(0xFF4C9AFF), onPrimary = Color(0xFFFFFFFF),
                secondary = Color(0xFF7FB2F0), onSecondary = Color(0xFF0A1626),
                background = Color(0xFF10141A), onBackground = Color(0xFFF2F4F7),
                surface = Color(0xFF1A212B), onSurface = Color(0xFFF2F4F7),
                surfaceVariant = Color(0xFF28323F), onSurfaceVariant = Color(0xFF9AA7B5),
                error = Color(0xFFE57373), onError = Color(0xFF2B0A0A)
            )
        ),
        JitiaoThemeDef(
            6, "小极·纯黑", R.drawable.bg_chunhei, R.drawable.avatar_chunhei, R.drawable.ic_stat_wrench_chunhei,
            Color(0xFF4A4A4A), Color(0xFFBDBDBD),
            lightPal(0xFF161616, 0xFF4A4A4A, 0xFFE2E2E2, Color(0xFF8A8A8A)),
            darkPal(0xFFF2F2F2, 0xFFB5B5B5, 0xFF0A0A0A, Color(0xFF8A8A8A)),
            Color(0xFF000000), Color(0xFFF2F2F2), Color(0xFFE0E0E0),
            darkColorScheme(
                primary = Color(0xFF6E6E6E), onPrimary = Color(0xFFFFFFFF),
                secondary = Color(0xFFBDBDBD), onSecondary = Color(0xFF000000),
                background = Color(0xFF000000), onBackground = Color(0xFFF2F2F2),
                surface = Color(0xFF141414), onSurface = Color(0xFFF2F2F2),
                surfaceVariant = Color(0xFF232323), onSurfaceVariant = Color(0xFF9E9E9E),
                error = Color(0xFFE57373), onError = Color(0xFF2B0A0A)
            )
        )
    )

    fun byId(id: Int): JitiaoThemeDef = all.firstOrNull { it.id == id } ?: all[0]

    fun loadId(ctx: Context): Int =
        ctx.getSharedPreferences("jitiao_ui", 0).getInt("theme_id", 0)

    fun saveId(ctx: Context, id: Int) {
        ctx.getSharedPreferences("jitiao_ui", 0).edit().putInt("theme_id", id).apply()
    }

    /** 监测悬浮窗（View 侧）读当前主题强调色用，返回 ARGB。
     *  alphaPercent=悬浮窗不透明度百分比，描边随底色同比例变淡（默认 80 时与旧版 0x66 一致）。 */
    fun accentArgb(ctx: Context, alphaPercent: Int = 80): Int {
        val c = byId(loadId(ctx)).bright
        val a = (0x66 * alphaPercent.coerceIn(20, 100) / 80).coerceIn(0, 255)
        return (a shl 24) or
            ((c.red * 255).toInt() shl 16) or
            ((c.green * 255).toInt() shl 8) or
            (c.blue * 255).toInt()
    }

    /** 通知强调色（不透明 ARGB）：小图标剪影与通知配色按当前主题染色。 */
    fun accentColorArgb(ctx: Context): Int {
        val t = byId(loadId(ctx))
        // 银白/纯黑通知扳手专用灰（bright 是蓝/亮灰，不适合状态栏剪影）
        if (t.id == 5) return 0xFFB8C4D0.toInt()
        if (t.id == 6) return 0xFF9E9E9E.toInt()
        val c = t.bright
        return (0xFF shl 24) or
            ((c.red * 255).toInt() shl 16) or
            ((c.green * 255).toInt() shl 8) or
            (c.blue * 255).toInt()
    }

    /** 悬浮窗底色：alphaPercent=不透明度百分比，默认 80 即旧版 0xCC。 */
    fun glassArgb(ctx: Context, alphaPercent: Int = 80): Int {
        val c = byId(loadId(ctx)).darkPal.glass
        val a = (alphaPercent.coerceIn(20, 100) * 255 + 50) / 100
        return (a shl 24) or
            ((c.red * 255).toInt() shl 16) or
            ((c.green * 255).toInt() shl 8) or
            (c.blue * 255).toInt()
    }
}

/** 当前主题 + 明暗档的全局状态，Compose 读它自动重组。 */
object UiTheme {
    var id by mutableStateOf(0)
    var dark by mutableStateOf(false)
    val def: JitiaoThemeDef get() = JitiaoThemes.byId(id)
    val accent: Color get() = if (dark) def.bright else def.deep
    val pal: Pal get() = if (dark) def.darkPal else def.lightPal

    fun lightScheme(): ColorScheme {
        val d = def
        return lightColorScheme(
            primary = d.deep, onPrimary = Color.White,
            secondary = d.bright, onSecondary = Color(0xFF10231B),
            background = d.lightBg, onBackground = d.lightPal.ink,
            surface = d.lightVariant, onSurface = d.lightPal.ink,
            surfaceVariant = d.lightVariant, onSurfaceVariant = d.lightPal.sub,
            error = Color(0xFFC62828), onError = Color.White
        )
    }
}

/**
 * GPU 六档 Q 版小极联动状态：档位来源是 GpuControl 现行钉档
 * （不管/最低/低/中/高/拉满），无 GPU 调度/放手=null 显示睡姿。
 * 通知大图、监测悬浮窗、主页主角块三处共用同一份图。
 * 最低=坐椅晃腿看手机（用户选 di-cand-3），低=趴桌半睁眼（di-cand-1）。
 */
/**
 * GPU 避让提示状态：巡检发现节点被外部调度反复改动时极调让开，
 * 识别卡显示这句；手动重新识别/GPU 开关重开/外部停手一段时间后清掉接回。
 */
object GpuYieldState {
    var hint by mutableStateOf<String?>(null)
}

object GpuChibi {
    var mode by mutableStateOf<String?>(null)

    fun res(m: String?): Int = when (m) {
        "floor" -> R.drawable.gpu_zuidi
        "low", "a40" -> R.drawable.gpu_di
        "mid", "a60" -> R.drawable.gpu_zhong
        "high", "a75" -> R.drawable.gpu_gao
        "top", "a90" -> R.drawable.gpu_laman
        else -> R.drawable.gpu_buguan
    }

    val currentRes: Int get() = res(mode)
}
