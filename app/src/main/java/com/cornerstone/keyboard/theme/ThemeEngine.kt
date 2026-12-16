package com.cornerstone.keyboard.theme

import android.app.WallpaperManager
import android.content.Context
import android.content.res.Configuration
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Window
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.toArgb
import androidx.core.view.WindowInsetsControllerCompat
import com.cornerstone.keyboard.data.ThemeMode
import kotlin.math.max
import kotlin.math.min

/**
 * Complete visual token set for Cornerstone Keyboard v2.
 *
 * Every surface—keycaps, top action bar, popup bubbles, swipe trail, Wispr mic pill,
 * Agent Hub, Emoji/Clipboard/GIF panels—derives from this palette so the entire
 * keyboard matches the phone's active theme seamlessly.
 */
data class KeyboardPalette(
    val keyboardBackground: Color,
    val actionBarBackground: Color,
    val keySurface: Color,
    val keyPressedSurface: Color,
    val keyShadow: Color,
    val keyBorder: Color,
    val keyText: Color,
    val keyHintText: Color,
    val functionalKeySurface: Color,
    val functionalKeyPressedSurface: Color,
    val functionalKeyText: Color,
    val actionKeySurface: Color,
    val actionKeyText: Color,
    val flowPillSurface: Color,
    val flowPillText: Color,
    val accentSurface: Color,
    val onAccent: Color,
    val popupSurface: Color,
    val popupText: Color,
    val chipSurface: Color,
    val chipText: Color,
    val divider: Color,
    val swipeTrail: Color,
    val isDark: Boolean,
    val sourceLabel: String,
    val materialColorScheme: ColorScheme,
)

object ThemeEngine {

    private const val TAG = "ThemeEngine"

    fun resolve(context: Context, mode: ThemeMode): KeyboardPalette {
        val systemDark = isSystemNightMode(context)
        return when (mode) {
            ThemeMode.AUTO_PHONE -> resolvePhoneDynamic(context, dark = systemDark, amoled = false)
            ThemeMode.PHONE_DARK -> resolvePhoneDynamic(context, dark = true, amoled = false)
            ThemeMode.PHONE_LIGHT -> resolvePhoneDynamic(context, dark = false, amoled = false)
            ThemeMode.PHONE_AMOLED -> resolvePhoneDynamic(context, dark = true, amoled = true)
            ThemeMode.CORNERSTONE_NIGHT -> cornerstoneNightPalette()
            ThemeMode.HIGH_CONTRAST -> highContrastPalette(dark = systemDark)
        }
    }

    fun isSystemNightMode(context: Context): Boolean {
        val uiMode = context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK
        return uiMode == Configuration.UI_MODE_NIGHT_YES
    }

    private fun resolvePhoneDynamic(
        context: Context,
        dark: Boolean,
        amoled: Boolean,
    ): KeyboardPalette {
        // API 31+ (Android 12–16): true Material You / Monet dynamic scheme from the phone's theme.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            try {
                val dynamicScheme = if (dark) {
                    dynamicDarkColorScheme(context)
                } else {
                    dynamicLightColorScheme(context)
                }
                val label = when {
                    amoled -> "Phone Accent (AMOLED)"
                    dark -> "Phone Theme (Dark)"
                    else -> "Phone Theme (Light)"
                }
                return fromMaterialScheme(
                    scheme = dynamicScheme,
                    dark = dark,
                    amoled = amoled,
                    sourceLabel = label,
                )
            } catch (e: Throwable) {
                Log.w(TAG, "Dynamic Material You scheme unavailable, falling back to wallpaper", e)
            }
        }

        // API 27–30 fallback: derive a tonal palette from the current system wallpaper.
        val wallpaperSeed = readWallpaperPrimaryColor(context)
        return if (wallpaperSeed != null) {
            deriveFromSeedColor(
                seed = wallpaperSeed,
                dark = dark,
                amoled = amoled,
                sourceLabel = if (dark) "Wallpaper Theme (Dark)" else "Wallpaper Theme (Light)",
            )
        } else {
            deriveFromSeedColor(
                seed = Color(0xFF6750A4),
                dark = dark,
                amoled = amoled,
                sourceLabel = if (dark) "System Default (Dark)" else "System Default (Light)",
            )
        }
    }

    private fun readWallpaperPrimaryColor(context: Context): Color? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O_MR1) return null
        return try {
            val wm = context.getSystemService(Context.WALLPAPER_SERVICE) as? WallpaperManager
            val colors = wm?.getWallpaperColors(WallpaperManager.FLAG_SYSTEM)
            colors?.primaryColor?.toArgb()?.let { Color(it) }
        } catch (_: Throwable) {
            null
        }
    }

    /**
     * Pure conversion from a Material 3 ColorScheme (Monet or fallback) into tactile
     * keyboard keycap tokens with verified contrast in both dark and light modes.
     */
    fun fromMaterialScheme(
        scheme: ColorScheme,
        dark: Boolean,
        amoled: Boolean = false,
        sourceLabel: String = if (dark) "Phone Theme (Dark)" else "Phone Theme (Light)",
    ): KeyboardPalette {
        val boardBg = when {
            amoled -> Color(0xFF000000)
            dark -> scheme.surfaceContainerLowest
            else -> lerp(scheme.surfaceContainerHigh, scheme.surfaceContainerHighest, 0.35f)
        }
        val barBg = when {
            amoled -> Color(0xFF060709)
            dark -> scheme.surfaceContainerLowest
            else -> lerp(scheme.surfaceContainer, scheme.surfaceContainerHigh, 0.30f)
        }
        val keyBg = when {
            amoled -> Color(0xFF17191F)
            dark -> scheme.surfaceContainerHigh
            else -> scheme.surfaceContainerLowest
        }
        val keyPressed = when {
            amoled -> lerp(keyBg, scheme.primary, 0.28f)
            dark -> scheme.surfaceContainerHighest
            else -> scheme.surfaceContainerHighest
        }
        val keyShadow = when {
            amoled -> Color.Black.copy(alpha = 0.70f)
            dark -> Color.Black.copy(alpha = 0.48f)
            else -> Color.Black.copy(alpha = 0.20f)
        }
        // Calm neutral-tonal modifier keys (Gboard/iOS discipline: never muddy or loud pastel)
        val funcBg = when {
            amoled -> Color(0xFF1E2028)
            dark -> scheme.surfaceContainer
            else -> lerp(scheme.surfaceContainerHighest, scheme.surfaceVariant, 0.35f)
        }
        val funcPressed = lerp(funcBg, scheme.primary, 0.24f)
        val funcText = scheme.onSurface
        val keyText = scheme.onSurface
        val hintText = scheme.onSurfaceVariant.copy(alpha = if (dark) 0.64f else 0.60f)
        val border = if (dark) {
            scheme.outlineVariant.copy(alpha = if (amoled) 0.42f else 0.28f)
        } else {
            scheme.outlineVariant.copy(alpha = 0.36f)
        }
        val flowBg = if (amoled) Color(0xFF1F222C) else scheme.secondaryContainer
        val flowFg = if (amoled) scheme.primary else scheme.onSecondaryContainer

        val effectiveMaterial = if (amoled) {
            scheme.copy(
                background = Color(0xFF000000),
                surface = Color(0xFF090A0D),
                surfaceContainerLowest = Color(0xFF000000),
                surfaceContainerLow = Color(0xFF0C0D10),
                surfaceContainer = Color(0xFF14151A),
                surfaceContainerHigh = Color(0xFF1C1E25),
            )
        } else {
            scheme
        }

        return KeyboardPalette(
            keyboardBackground = boardBg,
            actionBarBackground = barBg,
            keySurface = keyBg,
            keyPressedSurface = keyPressed,
            keyShadow = keyShadow,
            keyBorder = border,
            keyText = keyText,
            keyHintText = hintText,
            functionalKeySurface = funcBg,
            functionalKeyPressedSurface = funcPressed,
            functionalKeyText = funcText,
            actionKeySurface = scheme.primary,
            actionKeyText = scheme.onPrimary,
            flowPillSurface = flowBg,
            flowPillText = flowFg,
            accentSurface = scheme.primaryContainer,
            onAccent = scheme.onPrimaryContainer,
            popupSurface = scheme.inverseSurface,
            popupText = scheme.inverseOnSurface,
            chipSurface = if (amoled) Color(0xFF191B22) else scheme.surfaceContainerHigh,
            chipText = scheme.onSurface,
            divider = scheme.outlineVariant.copy(alpha = if (dark) 0.38f else 0.52f),
            swipeTrail = scheme.primary,
            isDark = dark,
            sourceLabel = sourceLabel,
            materialColorScheme = effectiveMaterial,
        )
    }

    private fun pickReadableOnColor(background: Color): Color {
        val darkInk = Color(0xFF0B0D12)
        val lightInk = Color.White
        return if (contrastRatio(background, darkInk) >= contrastRatio(background, lightInk)) {
            darkInk
        } else {
            lightInk
        }
    }

    /**
     * Pure seed-to-palette derivation for API 27–30 devices and unit tests.
     */
    fun deriveFromSeedColor(
        seed: Color,
        dark: Boolean,
        amoled: Boolean = false,
        sourceLabel: String = "Wallpaper Theme",
    ): KeyboardPalette {
        val scheme = if (dark) {
            val primary = lerp(seed, Color.White, 0.35f)
            val onPrimary = pickReadableOnColor(primary)
            val primaryContainer = lerp(seed, Color(0xFF121216), 0.62f)
            val secondaryContainer = lerp(seed, Color(0xFF1D1F24), 0.80f)
            darkColorScheme(
                primary = primary,
                onPrimary = onPrimary,
                primaryContainer = primaryContainer,
                onPrimaryContainer = Color(0xFFF3F4F8),
                secondary = lerp(seed, Color(0xFFD0D5E0), 0.55f),
                onSecondary = Color(0xFF101216),
                secondaryContainer = secondaryContainer,
                onSecondaryContainer = Color(0xFFEAECEF),
                background = Color(0xFF101114),
                onBackground = Color(0xFFF2F4F8),
                surface = Color(0xFF14161A),
                onSurface = Color(0xFFF2F4F8),
                surfaceVariant = Color(0xFF23262E),
                onSurfaceVariant = Color(0xFFB8C0CC),
                surfaceContainerLowest = Color(0xFF0E1014),
                surfaceContainerLow = Color(0xFF14161C),
                surfaceContainer = Color(0xFF1A1D24),
                surfaceContainerHigh = Color(0xFF242832),
                surfaceContainerHighest = Color(0xFF2F3440),
                outline = Color(0xFF474E5D),
                outlineVariant = Color(0xFF343A46),
                inverseSurface = Color(0xFFF2F4F8),
                inverseOnSurface = Color(0xFF121418),
            )
        } else {
            val primary = lerp(seed, Color(0xFF111111), 0.18f)
            val onPrimary = pickReadableOnColor(primary)
            val primaryContainer = lerp(seed, Color.White, 0.78f)
            val secondaryContainer = lerp(seed, Color(0xFFE7EAF0), 0.82f)
            lightColorScheme(
                primary = primary,
                onPrimary = onPrimary,
                primaryContainer = primaryContainer,
                onPrimaryContainer = Color(0xFF14171F),
                secondary = lerp(seed, Color(0xFF4B5563), 0.50f),
                onSecondary = Color.White,
                secondaryContainer = secondaryContainer,
                onSecondaryContainer = Color(0xFF181C24),
                background = Color(0xFFF4F6FA),
                onBackground = Color(0xFF12151C),
                surface = Color(0xFFFFFFFF),
                onSurface = Color(0xFF12151C),
                surfaceVariant = Color(0xFFE0E5EE),
                onSurfaceVariant = Color(0xFF475061),
                surfaceContainerLowest = Color(0xFFFFFFFF),
                surfaceContainerLow = Color(0xFFF6F8FC),
                surfaceContainer = Color(0xFFEDF0F6),
                surfaceContainerHigh = Color(0xFFE5E9F1),
                surfaceContainerHighest = Color(0xFFDCE1EC),
                outline = Color(0xFF8A93A5),
                outlineVariant = Color(0xFFC2C9D6),
                inverseSurface = Color(0xFF1A1D24),
                inverseOnSurface = Color(0xFFF6F8FC),
            )
        }
        return fromMaterialScheme(scheme, dark = dark, amoled = amoled, sourceLabel = sourceLabel)
    }

    /**
     * Cornerstone signature night-city palette: pure black, pure yellow #FFFF00, pure white.
     */
    fun cornerstoneNightPalette(): KeyboardPalette {
        val yellow = Color(0xFFFFFF00)
        val black = Color(0xFF000000)
        val surface = Color(0xFF0B0C0E)
        val keyBg = Color(0xFF15171B)
        val funcBg = Color(0xFF1E2128)
        val scheme = darkColorScheme(
            primary = yellow,
            onPrimary = black,
            primaryContainer = Color(0xFF2B2B00),
            onPrimaryContainer = yellow,
            secondary = Color.White,
            onSecondary = black,
            secondaryContainer = funcBg,
            onSecondaryContainer = Color.White,
            background = black,
            onBackground = Color.White,
            surface = surface,
            onSurface = Color.White,
            surfaceVariant = funcBg,
            onSurfaceVariant = Color(0xFFC5CBD4),
            surfaceContainerLowest = black,
            surfaceContainerLow = surface,
            surfaceContainer = Color(0xFF121418),
            surfaceContainerHigh = keyBg,
            surfaceContainerHighest = Color(0xFF242830),
            outline = Color(0xFF484E5A),
            outlineVariant = Color(0xFF2D323B),
            inverseSurface = yellow,
            inverseOnSurface = black,
        )
        return KeyboardPalette(
            keyboardBackground = black,
            actionBarBackground = surface,
            keySurface = keyBg,
            keyPressedSurface = Color(0xFF2A2A08),
            keyShadow = Color.Black.copy(alpha = 0.78f),
            keyBorder = Color(0xFF333842),
            keyText = Color.White,
            keyHintText = yellow.copy(alpha = 0.65f),
            functionalKeySurface = funcBg,
            functionalKeyPressedSurface = Color(0xFF33330A),
            functionalKeyText = Color.White,
            actionKeySurface = yellow,
            actionKeyText = black,
            flowPillSurface = Color(0xFF242400),
            flowPillText = yellow,
            accentSurface = Color(0xFF2B2B00),
            onAccent = yellow,
            popupSurface = yellow,
            popupText = black,
            chipSurface = Color(0xFF171A20),
            chipText = Color.White,
            divider = Color(0xFF2A2F38),
            swipeTrail = yellow,
            isDark = true,
            sourceLabel = "Cornerstone Night",
            materialColorScheme = scheme,
        )
    }

    fun highContrastPalette(dark: Boolean): KeyboardPalette {
        return if (dark) {
            val scheme = darkColorScheme(
                primary = Color(0xFFFFFF00),
                onPrimary = Color.Black,
                primaryContainer = Color(0xFF333300),
                onPrimaryContainer = Color(0xFFFFFF00),
                background = Color.Black,
                onBackground = Color.White,
                surface = Color.Black,
                onSurface = Color.White,
                surfaceVariant = Color(0xFF1A1A1A),
                onSurfaceVariant = Color(0xFFE0E0E0),
                outline = Color.White,
                outlineVariant = Color(0xFF8A8A8A),
            )
            KeyboardPalette(
                keyboardBackground = Color.Black,
                actionBarBackground = Color.Black,
                keySurface = Color(0xFF0E0E0E),
                keyPressedSurface = Color(0xFF333333),
                keyShadow = Color.Black,
                keyBorder = Color(0xFFB5B5B5),
                keyText = Color.White,
                keyHintText = Color(0xFFFFFF00),
                functionalKeySurface = Color(0xFF1C1C1C),
                functionalKeyPressedSurface = Color(0xFF3D3D3D),
                functionalKeyText = Color.White,
                actionKeySurface = Color(0xFFFFFF00),
                actionKeyText = Color.Black,
                flowPillSurface = Color(0xFF222200),
                flowPillText = Color(0xFFFFFF00),
                accentSurface = Color(0xFFFFFF00),
                onAccent = Color.Black,
                popupSurface = Color.White,
                popupText = Color.Black,
                chipSurface = Color(0xFF181818),
                chipText = Color.White,
                divider = Color(0xFF707070),
                swipeTrail = Color(0xFFFFFF00),
                isDark = true,
                sourceLabel = "High Contrast (Dark)",
                materialColorScheme = scheme,
            )
        } else {
            val scheme = lightColorScheme(
                primary = Color(0xFF000000),
                onPrimary = Color.White,
                primaryContainer = Color(0xFFE0E0E0),
                onPrimaryContainer = Color.Black,
                background = Color(0xFFF2F2F2),
                onBackground = Color.Black,
                surface = Color.White,
                onSurface = Color.Black,
                surfaceVariant = Color(0xFFDCDCDC),
                onSurfaceVariant = Color(0xFF222222),
                outline = Color.Black,
                outlineVariant = Color(0xFF555555),
            )
            KeyboardPalette(
                keyboardBackground = Color(0xFFEAEAEA),
                actionBarBackground = Color(0xFFF5F5F5),
                keySurface = Color.White,
                keyPressedSurface = Color(0xFFCCCCCC),
                keyShadow = Color.Black.copy(alpha = 0.30f),
                keyBorder = Color(0xFF333333),
                keyText = Color.Black,
                keyHintText = Color(0xFF222222),
                functionalKeySurface = Color(0xFFD6D6D6),
                functionalKeyPressedSurface = Color(0xFFB8B8B8),
                functionalKeyText = Color.Black,
                actionKeySurface = Color.Black,
                actionKeyText = Color.White,
                flowPillSurface = Color(0xFFD6D6D6),
                flowPillText = Color.Black,
                accentSurface = Color.Black,
                onAccent = Color.White,
                popupSurface = Color.Black,
                popupText = Color.White,
                chipSurface = Color.White,
                chipText = Color.Black,
                divider = Color(0xFF555555),
                swipeTrail = Color.Black,
                isDark = false,
                sourceLabel = "High Contrast (Light)",
                materialColorScheme = scheme,
            )
        }
    }

    /** WCAG 2.1 contrast ratio between two opaque colors (range 1.0..21.0). */
    fun contrastRatio(a: Color, b: Color): Double {
        val l1 = a.luminance().toDouble()
        val l2 = b.luminance().toDouble()
        val hi = max(l1, l2)
        val lo = min(l1, l2)
        return (hi + 0.05) / (lo + 0.05)
    }

    /** Matches the Android system navigation bar (and optionally status bar) to the live theme. */
    @Suppress("DEPRECATION")
    fun syncNavigationBar(window: Window?, palette: KeyboardPalette, syncStatusBar: Boolean = false) {
        if (window == null) return
        try {
            window.navigationBarColor = palette.keyboardBackground.toArgb()
            if (syncStatusBar) {
                window.statusBarColor = palette.keyboardBackground.toArgb()
            }
            val controller = WindowInsetsControllerCompat(window, window.decorView)
            controller.isAppearanceLightNavigationBars = !palette.isDark
            if (syncStatusBar) {
                controller.isAppearanceLightStatusBars = !palette.isDark
            }
        } catch (e: Throwable) {
            Log.w(TAG, "syncNavigationBar skipped", e)
        }
    }
}

/**
 * Watches live wallpaper color changes (API 27+) so the keyboard repaints immediately
 * when the user changes wallpapers or Material You palettes—even without closing the IME.
 * Pairs with [CornerstoneImeService.onConfigurationChanged] for instant night-mode flips.
 */
class SystemThemeWatcher(
    private val context: Context,
    private val onSystemThemeChanged: () -> Unit,
) {
    private var registered = false
    private val mainHandler = Handler(Looper.getMainLooper())
    private val wallpaperManager: WallpaperManager? =
        context.getSystemService(Context.WALLPAPER_SERVICE) as? WallpaperManager

    private val colorsListener: WallpaperManager.OnColorsChangedListener? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            WallpaperManager.OnColorsChangedListener { _, which ->
                if ((which and WallpaperManager.FLAG_SYSTEM) != 0) {
                    onSystemThemeChanged()
                }
            }
        } else {
            null
        }

    fun start() {
        if (registered) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1 && colorsListener != null) {
            try {
                wallpaperManager?.addOnColorsChangedListener(colorsListener, mainHandler)
                registered = true
            } catch (e: Throwable) {
                Log.w("SystemThemeWatcher", "Wallpaper color listener unavailable", e)
            }
        }
    }

    fun stop() {
        if (!registered) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1 && colorsListener != null) {
            try {
                wallpaperManager?.removeOnColorsChangedListener(colorsListener)
            } catch (_: Throwable) {
            }
        }
        registered = false
    }
}
