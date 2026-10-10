package com.figo.marinenav

import android.graphics.Canvas
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Typeface
import org.osmdroid.util.GeoPoint
import org.osmdroid.views.MapView
import org.osmdroid.views.overlay.Overlay
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Affichée pendant la navigation, dessinée en pixels écran (longueur constante quel que soit le zoom) :
 *  - une flèche épaisse orange qui part du bateau dans la direction de son cap, avec le cap en degrés
 *    au bout ;
 *  - une ligne fine pointillée violette du bateau vers le prochain waypoint (la direction à suivre).
 * Quand la flèche est dans le prolongement de la ligne pointillée, le cap est bon.
 */
class HeadingArrowOverlay(density: Float) : Overlay() {

    /** Position du bateau ; null = rien n'est dessiné. */
    var position: GeoPoint? = null

    /** Cap du bateau en degrés (0 = nord) ; null = pas de flèche (cap inconnu). */
    var headingDeg: Float? = null

    /** Prochain waypoint à atteindre ; null = pas de ligne de route. */
    var targetPosition: GeoPoint? = null

    private val d = density
    private val arrowLength = 110f * d
    private val arrowStart = 26f * d
    private val headSize = 20f * d

    private val outlinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFFFFFFF.toInt()
        style = Paint.Style.STROKE
        strokeWidth = 9f * d
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val arrowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFFF6D00.toInt()
        style = Paint.Style.STROKE
        strokeWidth = 5f * d
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val headFill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFFF6D00.toInt()
        style = Paint.Style.FILL
    }
    private val targetPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFF8E24AA.toInt()
        style = Paint.Style.STROKE
        strokeWidth = 2.5f * d
        pathEffect = DashPathEffect(floatArrayOf(14f * d, 10f * d), 0f)
    }
    private val textOutline = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFFFFFFF.toInt()
        style = Paint.Style.STROKE
        strokeWidth = 4f * d
        textSize = 16f * d
        textAlign = Paint.Align.CENTER
        typeface = Typeface.DEFAULT_BOLD
    }
    private val textFill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFBF360C.toInt()
        style = Paint.Style.FILL
        textSize = 16f * d
        textAlign = Paint.Align.CENTER
        typeface = Typeface.DEFAULT_BOLD
    }
    private val headPath = Path()

    override fun draw(canvas: Canvas, mapView: MapView, shadow: Boolean) {
        if (shadow) return
        val pos = position ?: return
        val projection = mapView.projection
        val origin = projection.toPixels(pos, null)
        val ox = origin.x.toFloat()
        val oy = origin.y.toFloat()

        // Ligne vers le prochain waypoint : la route à suivre.
        targetPosition?.let { target ->
            val tp = projection.toPixels(target, null)
            canvas.drawLine(ox, oy, tp.x.toFloat(), tp.y.toFloat(), targetPaint)
        }

        val heading = headingDeg ?: return
        val rad = Math.toRadians(heading.toDouble())
        val dx = sin(rad).toFloat()
        val dy = -cos(rad).toFloat()

        val startX = ox + dx * arrowStart
        val startY = oy + dy * arrowStart
        val tipX = ox + dx * arrowLength
        val tipY = oy + dy * arrowLength
        // Base de la pointe (un peu en retrait) : la tige s'arrête là pour ne pas déborder de la pointe.
        val baseX = tipX - dx * headSize
        val baseY = tipY - dy * headSize

        canvas.drawLine(startX, startY, baseX, baseY, outlinePaint)
        canvas.drawLine(startX, startY, baseX, baseY, arrowPaint)

        // Pointe : triangle plein, de largeur 0,6 × sa longueur de chaque côté de l'axe.
        val px = -dy
        val py = dx
        val half = headSize * 0.6f
        headPath.reset()
        headPath.moveTo(tipX, tipY)
        headPath.lineTo(baseX + px * half, baseY + py * half)
        headPath.lineTo(baseX - px * half, baseY - py * half)
        headPath.close()
        canvas.drawPath(headPath, outlinePaint)
        canvas.drawPath(headPath, headFill)

        // Cap en degrés, juste au-delà de la pointe.
        val label = "${heading.roundToInt().mod(360)}°"
        val lx = tipX + dx * 22f * d
        val ly = tipY + dy * 22f * d + textFill.textSize / 3f
        canvas.drawText(label, lx, ly, textOutline)
        canvas.drawText(label, lx, ly, textFill)
    }
}
