package com.nic.roam

import android.content.SharedPreferences
import android.graphics.Color

/** The colours of the app's own UI, picked by the user. The digit colour is a separate setting. */
class Palette private constructor(
    val id: String,
    val name: String,
    val accent: Int,
    val accentInk: Int,
    val panel: Int,
    val card: Int,
    lineBase: Int,
    val ink: Int,
    val ink2: Int
) {
    val accentDim = accent and 0x00FFFFFF or (46 shl 24)
    val line = lineBase and 0x00FFFFFF or (31 shl 24)

    companion object {
        const val KEY = "appcolour"

        private fun of(
            id: String, name: String, accent: String, accentInk: String, panel: String,
            card: String, line: String, ink: String, ink2: String
        ) = Palette(
            id, name, Color.parseColor(accent), Color.parseColor(accentInk),
            Color.parseColor(panel), Color.parseColor(card), Color.parseColor(line),
            Color.parseColor(ink), Color.parseColor(ink2)
        )

        val ALL = listOf(
            of("white", "White", "#F1F0EC", "#0D0D0C", "#0E0E0E", "#1D1D1C", "#FFFFFF", "#F1F0EC", "#9D9C98"),
            of("orange", "Orange", "#FF8A3D", "#1A0D04", "#0C0C0C", "#1A1A1A", "#FFFFFF", "#F4F4F4", "#A3A3A3"),
            of("blue", "Blue", "#6EA8FF", "#04122B", "#0A0D13", "#171C26", "#C8DAFF", "#EEF2F9", "#98A3B6"),
            of("sea", "Sea", "#4CC2B0", "#02201B", "#090F0E", "#152120", "#C4F0E8", "#EBF4F2", "#90A5A1"),
            of("moss", "Moss", "#A3C76D", "#141D05", "#0C0E09", "#1B1F16", "#E2F0CC", "#F1F4EA", "#A1A894"),
            of("straw", "Straw", "#EBD37A", "#211A03", "#0F0E0A", "#201E17", "#FAF0D0", "#F6F3E9", "#ABA592"),
            of("red", "Red", "#F25C54", "#1F0303", "#110A0A", "#241717", "#FFD6D2", "#F7EFEE", "#B39E9C"),
            of("violet", "Violet", "#B49CF2", "#150B33", "#0D0B13", "#1D1A28", "#DED4FF", "#F2EFF9", "#A49EB6"),
        )

        fun stored(prefs: SharedPreferences): Palette {
            val id = prefs.getString(KEY, null)
            return ALL.firstOrNull { it.id == id } ?: ALL.first()
        }
    }
}
