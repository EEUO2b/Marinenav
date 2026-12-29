package com.figo.marinenav

import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Typeface
import org.osmdroid.util.GeoPoint
import org.osmdroid.views.MapView
import org.osmdroid.views.overlay.Overlay
import kotlin.math.cos
import kotlin.math.sin

/**
 * Dessine les cibles AIS sur la carte, en pixels écran (taille constante quel que soit le zoom) :
 * un triangle plein dont la pointe montre la direction du navire (cap vrai si connu, sinon route
 * fond), avec le nom à côté quand il est reçu. Un appui sur un triangle est détecté par
 * [hitTest] (même zone de tolérance que pour les waypoints, voir MainActivity).
 */
class AisTargetsOverlay(density: Float) : Overlay() {

    /** Cibles à dessiner : clé = MMSI. La liste est lue à chaque dessin. */
    @Volatile
    var targets: Map<Int, AisTarget> = emptyMap()

    /** Callback appelé quand l'utilisateur appuie sur une cible ; null = aucun traitement. */
    var onTargetTapped: ((AisTarget) -> Unit)? = null

    /** Échelle des icônes (Réglages > Affichage) : 1.0 = taille d'origine. */
    @Volatile
    var iconScale: Float = 1f

    private val d = density

    private val outlinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFFFFFFF.toInt()
        style = Paint.Style.STROKE
        strokeWidth = 5f * d
        strokeJoin = Paint.Join.ROUND
    }
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFF2E7D32.toInt() // vert foncé, bien visible sur les cartes marines
        style = Paint.Style.FILL
    }
    private val mooredPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFF9E9E9E.toInt() // gris quand le navire est à l'ancre ou amarré
        style = Paint.Style.FILL
    }
    private val textOutline = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFFFFFFF.toInt()
        style = Paint.Style.STROKE
        strokeWidth = 3.5f * d
        textSize = 13f * d
        textAlign = Paint.Align.LEFT
        typeface = Typeface.DEFAULT_BOLD
    }
    private val textFill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFF1B5E20.toInt()
        style = Paint.Style.FILL
        textSize = 13f * d
        textAlign = Paint.Align.LEFT
        typeface = Typeface.DEFAULT_BOLD
    }
    private val triPath = Path()

    override fun draw(canvas: Canvas, mapView: MapView, shadow: Boolean) {
        if (shadow) return
        val s = iconScale
        val size = 13f * d * s // demi-hauteur du triangle
        val halfBase = 9f * d * s
        outlinePaint.strokeWidth = 5f * d * s
        textOutline.strokeWidth = 3.5f * d * s
        textOutline.textSize = 13f * d * s
        textFill.textSize = 13f * d * s
        val projection = mapView.projection
        for (t in targets.values) {
            val lat = t.lat ?: continue
            val lon = t.lon ?: continue
            val p = projection.toPixels(GeoPoint(lat, lon), null)
            val cx = p.x.toFloat()
            val cy = p.y.toFloat()
            // Direction de la pointe : cap vrai, sinon route fond, sinon le haut de l'écran (nord).
            val dir = t.heading ?: t.cog ?: 0.0
            val rad = Math.toRadians(dir)
            val dx = sin(rad).toFloat()
            val dy = -cos(rad).toFloat()
            val px = -dy
            val py = dx
            triPath.reset()
            triPath.moveTo(cx + dx * size, cy + dy * size)
            triPath.lineTo(cx - dx * size * 0.55f + px * halfBase, cy - dy * size * 0.55f + py * halfBase)
            triPath.lineTo(cx - dx * size * 0.55f - px * halfBase, cy - dy * size * 0.55f - py * halfBase)
            triPath.close()
            canvas.drawPath(triPath, outlinePaint)
            canvas.drawPath(triPath, if (t.status == 1 || t.status == 5) mooredPaint else fillPaint)
            // Nom à droite du triangle quand il est connu.
            val label = t.name?.take(20)
            if (label != null) {
                val lx = cx + halfBase + 4f * d * s
                val ly = cy + textFill.textSize / 3f
                canvas.drawText(label, lx, ly, textOutline)
                canvas.drawText(label, lx, ly, textFill)
            }
        }
    }

    /**
     * Renvoie la cible dessinée à moins de [thresholdPx] pixels du point touché (en pixels écran),
     * la plus proche en cas de chevauchement ; null si aucune.
     */
    fun hitTest(touchPx: android.graphics.Point, mapView: MapView, thresholdPx: Float): AisTarget? {
        val projection = mapView.projection
        var best: AisTarget? = null
        var bestDistSq = thresholdPx * thresholdPx
        for (t in targets.values) {
            val lat = t.lat ?: continue
            val lon = t.lon ?: continue
            val p = projection.toPixels(GeoPoint(lat, lon), null)
            val dx = touchPx.x - p.x.toFloat()
            val dy = touchPx.y - p.y.toFloat()
            val distSq = dx * dx + dy * dy
            if (distSq <= bestDistSq) {
                bestDistSq = distSq
                best = t
            }
        }
        return best
    }
}
