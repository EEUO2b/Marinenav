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
 * Dessine les autres utilisateurs du relais de partage sur la carte : un losange bleu (bien
 * distinct des triangles AIS verts) orienté selon leur cap/route, avec leur nom à côté.
 * [hitTest] détecte l'appui au doigt comme pour les cibles AIS.
 */
class PeersOverlay(density: Float) : Overlay() {

    @Volatile
    var peers: Map<String, PositionShare.Peer> = emptyMap()

    private val d = density
    private val size = 12f * d
    private val half = 9f * d

    private val outlinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFFFFFFF.toInt()
        style = Paint.Style.STROKE
        strokeWidth = 5f * d
        strokeJoin = Paint.Join.ROUND
    }
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFF1565C0.toInt() // bleu, distinct du vert AIS et de l'orange du bateau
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
        color = 0xFF0D47A1.toInt()
        style = Paint.Style.FILL
        textSize = 13f * d
        textAlign = Paint.Align.LEFT
        typeface = Typeface.DEFAULT_BOLD
    }
    private val path = Path()

    override fun draw(canvas: Canvas, mapView: MapView, shadow: Boolean) {
        if (shadow) return
        val projection = mapView.projection
        for (p in peers.values) {
            val pt = projection.toPixels(GeoPoint(p.lat, p.lon), null)
            val cx = pt.x.toFloat()
            val cy = pt.y.toFloat()
            val dir = p.heading ?: p.cog ?: 0.0
            val rad = Math.toRadians(dir)
            val dx = sin(rad).toFloat()
            val dy = -cos(rad).toFloat()
            val px = -dy
            val py = dx
            // Losange allongé dans la direction du déplacement
            path.reset()
            path.moveTo(cx + dx * size, cy + dy * size)
            path.lineTo(cx + px * half, cy + py * half)
            path.lineTo(cx - dx * size * 0.7f, cy - dy * size * 0.7f)
            path.lineTo(cx - px * half, cy - py * half)
            path.close()
            canvas.drawPath(path, outlinePaint)
            canvas.drawPath(path, fillPaint)
            val lx = cx + half + 4f * d
            val ly = cy + textFill.textSize / 3f
            canvas.drawText(p.id.take(20), lx, ly, textOutline)
            canvas.drawText(p.id.take(20), lx, ly, textFill)
        }
    }

    /** Peer dessiné à moins de [thresholdPx] du point touché, le plus proche ; null si aucun. */
    fun hitTest(touchPx: android.graphics.Point, mapView: MapView, thresholdPx: Float): PositionShare.Peer? {
        val projection = mapView.projection
        var best: PositionShare.Peer? = null
        var bestDistSq = thresholdPx * thresholdPx
        for (p in peers.values) {
            val pt = projection.toPixels(GeoPoint(p.lat, p.lon), null)
            val dx = touchPx.x - pt.x.toFloat()
            val dy = touchPx.y - pt.y.toFloat()
            val distSq = dx * dx + dy * dy
            if (distSq <= bestDistSq) {
                bestDistSq = distSq
                best = p
            }
        }
        return best
    }
}
