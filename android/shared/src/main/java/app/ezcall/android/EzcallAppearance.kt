package app.ezcall.android

import android.content.Context
import androidx.annotation.ArrayRes
import androidx.annotation.StringRes
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDelegate
import com.google.android.material.dialog.MaterialAlertDialogBuilder

private enum class Appearance(val nightMode: Int) {
    SYSTEM(AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM),
    LIGHT(AppCompatDelegate.MODE_NIGHT_NO),
    DARK(AppCompatDelegate.MODE_NIGHT_YES)
}

private fun Context.appearancePreferences() = getSharedPreferences("appearance", Context.MODE_PRIVATE)

private fun Context.appearance() =
    Appearance.entries.getOrElse(appearancePreferences().getInt("mode", 0)) { Appearance.SYSTEM }

internal fun Context.applyEzcallAppearance() = AppCompatDelegate.setDefaultNightMode(appearance().nightMode)

internal fun Context.appearanceName(@ArrayRes options: Int) = resources.getStringArray(options)[appearance().ordinal]

internal fun AppCompatActivity.showEzcallAppearance(
    @StringRes title: Int, @ArrayRes options: Int, onChanged: () -> Unit
) {
    val current = appearance()
    val labels = resources.getStringArray(options)
    MaterialAlertDialogBuilder(this).setTitle(title)
        .setSingleChoiceItems(labels, current.ordinal) { dialog, index ->
            dialog.dismiss()
            if (index != current.ordinal) {
                appearancePreferences().edit().putInt("mode", index).apply()
                applyEzcallAppearance()
                onChanged()
            }
        }
        .setNegativeButton(android.R.string.cancel, null)
        .show()
}