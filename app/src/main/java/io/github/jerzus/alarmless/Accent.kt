package io.github.jerzus.alarmless

import android.app.Activity
import android.content.Context
import android.provider.Settings
import com.google.android.material.color.DynamicColors
import com.google.android.material.color.DynamicColorsOptions
import org.json.JSONObject

/** The colour that tints the app (or the widgets): SYSTEM follows the phone's
 * theme, MONOCHROME is black and white, the others are mid-tones readable on a
 * light and on a dark surface. */
enum class Accent(val color: Int?) {
    SYSTEM(null),
    MONOCHROME(null),
    RED(0xFFE53935.toInt()),
    ORANGE(0xFFE65100.toInt()),
    GREEN(0xFF388E3C.toInt()),
    TEAL(0xFF00897B.toInt()),
    BLUE(0xFF1E88E5.toInt()),
    INDIGO(0xFF5C6BC0.toInt()),
    PURPLE(0xFFAB47BC.toInt()),
    PINK(0xFFD81B60.toInt()),
}

/** The phone's theme as Wallpaper & style (One UI: Color palette) writes it to
 * the secure setting [SETTING]. One UI 9 gives Samsung's apps the chosen
 * palette but every other app a palette overlay of its own, cyan-blue on a
 * monochrome phone, so SYSTEM reads the theme here. */
data class PhoneTheme(val palette: Int?, val monochrome: Boolean) {
    companion object {
        const val SETTING = "theme_customization_overlay_packages"

        /** Null when [json] is missing or not JSON. */
        fun parse(json: String?): PhoneTheme? = runCatching {
            val setting = JSONObject(json!!)
            PhoneTheme(
                setting.optString("android.theme.customization.system_palette").toLongOrNull(16)
                    ?.let { (it or 0xFF000000).toInt() },
                setting.optString("android.theme.customization.theme_style") == "MONOCHROMATIC",
            )
        }.getOrNull()

        fun read(context: Context): PhoneTheme? =
            parse(runCatching { Settings.Secure.getString(context.contentResolver, SETTING) }.getOrNull())
    }
}

/** First thing in every Activity's onCreate. MONOCHROME, and SYSTEM on a
 * monochrome phone, apply the black-and-white theme overlay. Otherwise the
 * whole palette is made from one colour: the chosen one, or the phone's for
 * SYSTEM; SYSTEM with no phone theme takes the platform's dynamic colours.
 * Light and dark follow the system either way. A failure leaves the stock
 * theme: AlarmActivity runs this while Ringing and must always show. */
fun Activity.applyAppAccent() {
    runCatching {
        val accent = AlarmStore(this).appAccent()
        val phone = if (accent == Accent.SYSTEM) PhoneTheme.read(this) else null
        if (accent == Accent.MONOCHROME || phone?.monochrome == true) {
            theme.applyStyle(R.style.ThemeOverlay_AlarmLess_Monochrome, true)
        } else {
            val options = DynamicColorsOptions.Builder()
            (accent.color ?: phone?.palette)?.let { options.setContentBasedSource(it) }
            DynamicColors.applyToActivityIfAvailable(this, options.build())
        }
    }
}
