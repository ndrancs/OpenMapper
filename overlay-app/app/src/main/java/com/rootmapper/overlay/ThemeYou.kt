package com.rootmapper.overlay

import android.content.Context
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Build

object AppPrefs {
    private const val PREF = "rm_prefs"
    fun getThemeMode(ctx: Context): String = ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE).getString("theme_mode", "system") ?: "system"
    fun setThemeMode(ctx: Context, mode: String) { ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit().putString("theme_mode", mode).apply() }
    fun isAmoled(ctx: Context): Boolean = ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE).getBoolean("amoled_black", false)
    fun setAmoled(ctx: Context, v: Boolean) { ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit().putBoolean("amoled_black", v).apply() }
    fun getInputMode(ctx: Context): String = ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE).getString("input_mode", "kbm") ?: "kbm"
    fun setInputMode(ctx: Context, mode: String) { ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit().putString("input_mode", mode).apply() }
    fun getLang(ctx: Context): String = ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE).getString("app_lang", "ru") ?: "ru"
    fun setLang(ctx: Context, lang: String) { ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit().putString("app_lang", lang).apply() }
}

class ThemeYou(private val ctx: Context) {
    val mode: String = AppPrefs.getThemeMode(ctx)
    val amoled: Boolean = AppPrefs.isAmoled(ctx)
    val isDark: Boolean = when (mode) {
        "dark" -> true
        "light" -> false
        else -> (ctx.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
    }

    private fun sys(resId: Int, fallback: Int): Int {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            runCatching { ctx.getColor(resId) }.getOrDefault(fallback)
        } else {
            fallback
        }
    }

    val bg: Int = when {
        isDark && amoled -> Color.BLACK
        isDark -> sys(android.R.color.system_neutral1_900, Color.rgb(18, 19, 24))
        else -> sys(android.R.color.system_neutral1_50, Color.rgb(248, 249, 253))
    }

    val surface: Int = when {
        isDark && amoled -> Color.rgb(13, 14, 18)
        isDark -> sys(android.R.color.system_neutral1_800, Color.rgb(30, 32, 40))
        else -> sys(android.R.color.system_neutral1_100, Color.rgb(238, 241, 248))
    }

    val surfaceHigh: Int = when {
        isDark && amoled -> Color.rgb(22, 24, 30)
        isDark -> sys(android.R.color.system_neutral2_800, Color.rgb(40, 42, 52))
        else -> sys(android.R.color.system_neutral2_100, Color.rgb(228, 232, 242))
    }

    val primary: Int = if (isDark) sys(android.R.color.system_accent1_200, Color.rgb(168, 200, 255))
                       else sys(android.R.color.system_accent1_600, Color.rgb(45, 95, 200))

    val onPrimary: Int = if (isDark) sys(android.R.color.system_accent1_900, Color.rgb(12, 32, 72))
                         else Color.WHITE

    val primaryContainer: Int = if (isDark) sys(android.R.color.system_accent1_700, Color.rgb(38, 68, 128))
                                else sys(android.R.color.system_accent1_100, Color.rgb(214, 226, 255))

    val onPrimaryContainer: Int = if (isDark) sys(android.R.color.system_accent1_100, Color.rgb(218, 230, 255))
                                  else sys(android.R.color.system_accent1_900, Color.rgb(15, 36, 76))

    val secondaryContainer: Int = if (isDark) sys(android.R.color.system_accent2_700, Color.rgb(58, 68, 92))
                                  else sys(android.R.color.system_accent2_100, Color.rgb(220, 226, 244))

    val onSecondaryContainer: Int = if (isDark) sys(android.R.color.system_accent2_100, Color.rgb(222, 230, 248))
                                    else sys(android.R.color.system_accent2_900, Color.rgb(24, 30, 46))

    val tertiaryContainer: Int = if (isDark) sys(android.R.color.system_accent3_700, Color.rgb(88, 56, 108))
                                 else sys(android.R.color.system_accent3_100, Color.rgb(244, 218, 252))

    val onTertiaryContainer: Int = if (isDark) sys(android.R.color.system_accent3_100, Color.rgb(248, 222, 255))
                                   else sys(android.R.color.system_accent3_900, Color.rgb(52, 22, 68))

    val onSurface: Int = if (isDark) sys(android.R.color.system_neutral1_50, Color.rgb(235, 238, 245))
                         else sys(android.R.color.system_neutral1_900, Color.rgb(22, 24, 30))

    val onSurfaceVariant: Int = if (isDark) sys(android.R.color.system_neutral2_200, Color.rgb(190, 196, 210))
                                else sys(android.R.color.system_neutral2_700, Color.rgb(72, 78, 92))

    val outline: Int = if (isDark) sys(android.R.color.system_neutral2_500, Color.rgb(115, 120, 136))
                       else sys(android.R.color.system_neutral2_400, Color.rgb(130, 136, 152))

    val errorBg: Int = if (isDark) Color.rgb(115, 38, 44) else Color.rgb(252, 218, 220)
    val errorFg: Int = if (isDark) Color.rgb(255, 214, 216) else Color.rgb(130, 24, 32)
    val okFg: Int = if (isDark) Color.rgb(140, 238, 175) else Color.rgb(22, 125, 62)

    fun dp(v: Int): Int = (v * ctx.resources.displayMetrics.density).toInt()

    fun shape(color: Int, radiusDp: Int = 20, strokeColor: Int = 0, strokeDp: Int = 0): GradientDrawable {
        return GradientDrawable().apply {
            setColor(color)
            cornerRadius = dp(radiusDp).toFloat()
            if (strokeDp > 0) setStroke(dp(strokeDp), strokeColor)
        }
    }

    fun ripple(color: Int, radiusDp: Int = 20, strokeColor: Int = 0, strokeDp: Int = 0): Drawable {
        val rip = if (isDark) Color.argb(45, 255, 255, 255) else Color.argb(35, 0, 0, 0)
        return RippleDrawable(ColorStateList.valueOf(rip), shape(color, radiusDp, strokeColor, strokeDp), null)
    }

    fun withAlpha(color: Int, alpha: Int): Int = Color.argb(alpha, Color.red(color), Color.green(color), Color.blue(color))
}
