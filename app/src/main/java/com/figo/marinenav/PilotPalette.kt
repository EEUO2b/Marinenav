package com.figo.marinenav

import android.content.Context
import android.content.res.Configuration
import androidx.appcompat.app.AppCompatDelegate

/** Choix du thème : Auto suit le réglage du téléphone, Clair et Sombre sont forcés (toute l'appli). */
enum class ThemeMode(val label: String, val nightMode: Int) {
    SYSTEM("Auto (suit le téléphone)", AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM),
    LIGHT("Clair", AppCompatDelegate.MODE_NIGHT_NO),
    DARK("Sombre", AppCompatDelegate.MODE_NIGHT_YES);

    companion object {
        fun fromName(name: String?): ThemeMode = values().firstOrNull { it.name == name } ?: SYSTEM
    }
}

/**
 * Couleurs du panneau pilote / NMEA. Rouge = bâbord, vert = tribord dans les deux thèmes.
 * Valeurs ARGB (Int), à utiliser directement avec setTextColor, Paint.color, etc.
 */
class PilotPalette(
    val bg: Int,
    val panel: Int,
    /** Fond de la jauge de barre / séparateurs. */
    val bar: Int,
    val ink: Int,
    val inkDim: Int,
    val port: Int,
    val starboard: Int,
    val auto: Int,
    val standby: Int,
    val track: Int,
    val wind: Int,
    /** Couleur du texte sur les boutons colorés. */
    val onButton: Int,
) {
    companion object {
        val DARK = PilotPalette(
            bg = 0xFF0D1B26.toInt(),
            panel = 0xFF15293A.toInt(),
            bar = 0xFF22384B.toInt(),
            ink = 0xFFE9EFF3.toInt(),
            inkDim = 0xFF8FA3B3.toInt(),
            port = 0xFFE5484D.toInt(),
            starboard = 0xFF3DB87A.toInt(),
            auto = 0xFF4DB8D4.toInt(),
            standby = 0xFFF0A93B.toInt(),
            track = 0xFFB394F0.toInt(),
            wind = 0xFF7FB2FF.toInt(),
            onButton = 0xFF07131C.toInt(),
        )

        /** Teintes plus foncées que le thème sombre, pour garder le contraste du texte blanc sur les boutons en plein soleil. */
        val LIGHT = PilotPalette(
            bg = 0xFFEEF2F5.toInt(),
            panel = 0xFFFFFFFF.toInt(),
            bar = 0xFFD5DEE5.toInt(),
            ink = 0xFF10202C.toInt(),
            inkDim = 0xFF566773.toInt(),
            port = 0xFFC62828.toInt(),
            starboard = 0xFF17804F.toInt(),
            auto = 0xFF0F7C99.toInt(),
            standby = 0xFFA65F00.toInt(),
            track = 0xFF6A4FC4.toInt(),
            wind = 0xFF2F6FDB.toInt(),
            onButton = 0xFFFFFFFF.toInt(),
        )

        /** Palette correspondant au thème actuellement affiché (clair ou sombre). */
        fun of(context: Context): PilotPalette {
            val night = context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK
            return if (night == Configuration.UI_MODE_NIGHT_YES) DARK else LIGHT
        }
    }
}
