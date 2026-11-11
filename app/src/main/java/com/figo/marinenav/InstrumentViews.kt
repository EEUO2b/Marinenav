package com.figo.marinenav

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.util.AttributeSet
import android.view.View
import kotlin.math.max
import kotlin.math.min

/**
 * Angle animé (déroulé pour tourner par le plus court chemin : 359° -> 0° ne refait pas un tour
 * complet). La première valeur reçue est prise telle quelle, sans animation depuis 0°.
 */
class AngleAnimator(private val view: View) {

    /** Angle affiché à l'instant (en degrés, non borné à 0-360). */
    var value = 0f
        private set

    private var unwrapped = 0f
    private var initialized = false
    private var animator: ValueAnimator? = null

    fun setTarget(target: Int?) {
        if (target == null) return
        if (!initialized) {
            initialized = true
            unwrapped = target.toFloat()
            value = unwrapped
            view.invalidate()
            return
        }
        val current = ((unwrapped % 360f) + 360f) % 360f
        var delta = target - current
        if (delta > 180f) delta -= 360f
        if (delta < -180f) delta += 360f
        if (delta == 0f) return
        unwrapped += delta
        animator?.cancel()
        animator = ValueAnimator.ofFloat(value, unwrapped).apply {
            duration = 400L
            addUpdateListener {
                value = it.animatedValue as Float
                view.invalidate()
            }
            start()
        }
    }

    fun cancel() {
        animator?.cancel()
    }
}

/**
 * Boussole à carte tournante : le cap du bateau est toujours en haut, sous le repère fixe, et la
 * rose (N, E, S, O) tourne derrière. Toutes les dimensions sont proportionnelles à la taille de la
 * vue (référence : 240 dp), pour que la boussole reste lisible à toute taille.
 */
class CompassView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : View(context, attrs) {

    private val angle = AngleAnimator(this)

    private var heading: Int? = null
    private var ringColor = 0xFF8FA3B3.toInt()
    private var inkColor = 0xFFE9EFF3.toInt()
    private var dimColor = 0xFF8FA3B3.toInt()
    private var discColor = 0xFF0D1B26.toInt()

    private val discPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val tickPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.BUTT
    }
    private val markerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val cardinalPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        typeface = Typeface.DEFAULT_BOLD
    }
    private val numberPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { textAlign = Paint.Align.CENTER }
    private val headingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create("sans-serif-light", Typeface.NORMAL)
    }
    private val markerPath = Path()

    fun setHeading(degrees: Int?) {
        if (degrees == heading) return
        heading = degrees
        angle.setTarget(degrees)
        invalidate()
    }

    fun setColors(ring: Int, ink: Int, dim: Int, disc: Int) {
        ringColor = ring
        inkColor = ink
        dimColor = dim
        discColor = disc
        invalidate()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
        val s = min(measuredWidth, measuredHeight)
        setMeasuredDimension(s, s)
    }

    override fun onDetachedFromWindow() {
        angle.cancel()
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        val density = resources.displayMetrics.density
        val size = min(width, height).toFloat()
        if (size <= 0f) return
        val scale = ((size / density) / 240f).coerceIn(0.5f, 1.2f)
        // Convertit une dimension de référence (dp à l'échelle 240 dp) en pixels.
        fun u(v: Float): Float = v * scale * density

        val cx = width / 2f
        val cy = height / 2f
        val r = size / 2f - u(14f)
        val cardR = r - u(4f)
        val a = angle.value

        discPaint.color = discColor
        canvas.drawCircle(cx, cy, r, discPaint)
        ringPaint.color = ringColor
        ringPaint.strokeWidth = u(4f)
        canvas.drawCircle(cx, cy, r, ringPaint)

        // Graduations tous les 10°, plus longues tous les 30°.
        for (deg in 0 until 360 step 10) {
            val major = deg % 30 == 0
            val len = if (major) u(14f) else u(7f)
            tickPaint.color = if (major) inkColor else dimColor
            tickPaint.strokeWidth = if (major) u(2.5f) else u(1.5f)
            canvas.save()
            canvas.rotate(deg - a, cx, cy)
            canvas.drawLine(cx, cy - cardR, cx, cy - cardR + len, tickPaint)
            canvas.restore()
        }

        // Lettres et repères numériques tous les 30° (le haut du texte pointe vers l'extérieur).
        cardinalPaint.color = inkColor
        cardinalPaint.textSize = u(20f)
        numberPaint.color = dimColor
        numberPaint.textSize = max(u(12f), 9f * density)
        for (deg in 0 until 360 step 30) {
            val label = when (deg) {
                0 -> "N"
                90 -> "E"
                180 -> "S"
                270 -> "O"
                else -> deg.toString()
            }
            val paint = if (deg % 90 == 0) cardinalPaint else numberPaint
            val top = cy - cardR + u(18f)
            val baseline = top - paint.fontMetrics.ascent
            canvas.save()
            canvas.rotate(deg - a, cx, cy)
            canvas.drawText(label, cx, baseline, paint)
            canvas.restore()
        }

        // Repère de cap fixe, en haut.
        markerPath.reset()
        markerPath.moveTo(cx - u(9f), cy - r - u(12f))
        markerPath.lineTo(cx + u(9f), cy - r - u(12f))
        markerPath.lineTo(cx, cy - r + u(6f))
        markerPath.close()
        markerPaint.color = ringColor
        canvas.drawPath(markerPath, markerPaint)

        // Cap écrit au centre.
        val h = heading
        headingPaint.color = if (h != null) inkColor else dimColor
        headingPaint.textSize = u(46f)
        val fm = headingPaint.fontMetrics
        canvas.drawText(if (h != null) "$h°" else "---°", cx, cy - (fm.ascent + fm.descent) / 2f, headingPaint)
    }
}

/**
 * Rose du vent : carte FIXE (l'étrave est toujours en haut, contrairement à la boussole de cap qui
 * tourne avec le bateau). Aiguille fine = vent apparent ; aiguille pleine = vent réel (calculé à
 * partir du vent apparent et de la vitesse fond si la passerelle ne le fournit pas directement).
 */
class WindRoseView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : View(context, attrs) {

    private val apparentAnim = AngleAnimator(this)
    private val trueAnim = AngleAnimator(this)

    private var apparentAngle: Int? = null
    private var apparentSpeed: Double? = null
    private var trueAngle: Int? = null
    private var trueSpeed: Double? = null

    private var inkColor = 0xFFE9EFF3.toInt()
    private var dimColor = 0xFF8FA3B3.toInt()
    private var discColor = 0xFF0D1B26.toInt()
    private var apparentColor = 0xFF7FB2FF.toInt()
    private var trueColor = 0xFFF0A93B.toInt()

    private val discPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val tickPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val needleLinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.BUTT
    }
    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { typeface = Typeface.DEFAULT_BOLD }
    private val path = Path()

    fun setWind(apparentAngle: Int?, apparentSpeed: Double?, trueAngle: Int?, trueSpeed: Double?) {
        this.apparentAngle = apparentAngle
        this.apparentSpeed = apparentSpeed
        this.trueAngle = trueAngle
        this.trueSpeed = trueSpeed
        apparentAnim.setTarget(apparentAngle)
        trueAnim.setTarget(trueAngle)
        invalidate()
    }

    fun setColors(ink: Int, dim: Int, disc: Int, apparent: Int, trueWind: Int) {
        inkColor = ink
        dimColor = dim
        discColor = disc
        apparentColor = apparent
        trueColor = trueWind
        invalidate()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
        val s = min(measuredWidth, measuredHeight)
        setMeasuredDimension(s, s)
    }

    override fun onDetachedFromWindow() {
        apparentAnim.cancel()
        trueAnim.cancel()
        super.onDetachedFromWindow()
    }

    /** Longueur relative de l'aiguille selon la vitesse du vent : 35 % à l'arrêt, 100 % à partir de 25 nœuds. */
    private fun lengthFactor(speedKnots: Double?): Float =
        ((speedKnots ?: 0.0) / 25.0).toFloat().coerceIn(0.35f, 1f)

    /** Dessine une aiguille (triangle pointu vers l'extérieur) depuis le centre vers [angleDeg]. */
    private fun drawNeedle(
        canvas: Canvas,
        cx: Float,
        cy: Float,
        length: Float,
        angleDeg: Float,
        color: Int,
        width: Float,
        tipLen: Float,
    ) {
        canvas.save()
        canvas.rotate(angleDeg, cx, cy)
        path.reset()
        path.moveTo(cx - width / 2f, cy)
        path.lineTo(cx + width / 2f, cy)
        path.lineTo(cx, cy - length)
        path.close()
        fillPaint.color = color
        canvas.drawPath(path, fillPaint)
        needleLinePaint.color = color
        needleLinePaint.strokeWidth = width * 0.5f
        canvas.drawLine(cx, cy, cx, cy - length + tipLen, needleLinePaint)
        canvas.restore()
    }

    override fun onDraw(canvas: Canvas) {
        val density = resources.displayMetrics.density
        val size = min(width, height).toFloat()
        if (size <= 0f) return
        val scale = ((size / density) / 200f).coerceIn(0.45f, 1.1f)
        fun u(v: Float): Float = v * scale * density

        val cx = width / 2f
        val cy = height / 2f
        val r = size / 2f - u(12f)
        val cardR = r - u(2f)

        discPaint.color = discColor
        canvas.drawCircle(cx, cy, r, discPaint)
        ringPaint.color = dimColor
        ringPaint.strokeWidth = u(2f)
        canvas.drawCircle(cx, cy, r, ringPaint)

        // Graduations tous les 15°, plus longues tous les 45° (0° = étrave, 90° = tribord, 180° = arrière, 270° = bâbord).
        for (deg in 0 until 360 step 15) {
            val major = deg % 45 == 0
            val len = if (major) u(10f) else u(5f)
            tickPaint.color = if (major) inkColor else dimColor
            tickPaint.strokeWidth = if (major) u(2f) else u(1f)
            canvas.save()
            canvas.rotate(deg.toFloat(), cx, cy)
            canvas.drawLine(cx, cy - cardR, cx, cy - cardR + len, tickPaint)
            canvas.restore()
        }

        // Repère fixe de l'étrave, en haut.
        path.reset()
        path.moveTo(cx - u(7f), cy - r - u(9f))
        path.lineTo(cx + u(7f), cy - r - u(9f))
        path.lineTo(cx, cy - r + u(4f))
        path.close()
        fillPaint.color = inkColor
        canvas.drawPath(path, fillPaint)

        // Aiguille de vent apparent (fine) ; la longueur suit la force du vent (repère visuel rapide).
        if (apparentAngle != null) {
            drawNeedle(canvas, cx, cy, cardR * lengthFactor(apparentSpeed), apparentAnim.value, apparentColor, u(3.5f), u(10f))
        }
        // Aiguille de vent réel (pleine, légèrement raccourcie pour rester lisible si superposée).
        if (trueAngle != null) {
            drawNeedle(canvas, cx, cy, cardR * 0.86f * lengthFactor(trueSpeed), trueAnim.value, trueColor, u(5.5f), u(13f))
        }

        // Étiquettes Face / Trib. / Ar. / Bâb. sur les bords (texte non tourné, la carte est fixe).
        labelPaint.color = inkColor
        labelPaint.textSize = max(u(14f), 9f * density)
        val pad = 2f * density
        val fm = labelPaint.fontMetrics
        val bowLabel = "Face"
        val sternLabel = "Ar."
        val stbdLabel = "Trib."
        val portLabel = "Bâb."
        canvas.drawText(bowLabel, cx - labelPaint.measureText(bowLabel) / 2f, pad - fm.ascent, labelPaint)
        canvas.drawText(sternLabel, cx - labelPaint.measureText(sternLabel) / 2f, height - pad - fm.descent, labelPaint)
        val midBaseline = cy - (fm.ascent + fm.descent) / 2f
        canvas.drawText(stbdLabel, width - pad - labelPaint.measureText(stbdLabel), midBaseline, labelPaint)
        canvas.drawText(portLabel, pad, midBaseline, labelPaint)
    }
}

/**
 * Visualisation « autoroute » de l'écart de route (XTE) : une voie verticale au centre de la vue
 * (la ligne de route), avec un curseur (le bateau) décalé à gauche ou à droite selon le signe du
 * XTE, proportionnellement à sa valeur — pleine échelle = [NavSender.XTE_HIGHWAY_MAX_NM] milles.
 * Une marge est gardée des bords de la voie : le curseur reste lisible même à fond d'échelle.
 * Sans guidage actif ([setXte] avec null), le curseur reste au centre, estompé.
 */
class XteHighwayView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : View(context, attrs) {

    private var xteNm: Double? = null
    private var roadColor = Color.DKGRAY
    private var lineColor = Color.GRAY
    private var cursorColor = Color.BLUE
    private var dimColor = Color.GRAY

    fun setColors(road: Int, line: Int, cursor: Int, dim: Int) {
        roadColor = road
        lineColor = line
        cursorColor = cursor
        dimColor = dim
        invalidate()
    }

    /** XTE en milles (positif = bateau à droite de la ligne de route), ou null = pas de route. */
    fun setXte(xteNm: Double?) {
        this.xteNm = xteNm
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val density = resources.displayMetrics.density
        val w = width.toFloat()
        val h = height.toFloat()
        val pad = 6f * density
        // La voie (la route) : bande verticale centrée, de largeur raisonnable.
        val laneW = min(w * 0.34f, 96f * density)
        val laneLeft = (w - laneW) / 2f
        val lane = RectF(laneLeft, pad, laneLeft + laneW, h - pad)
        val roadPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = roadColor
        }
        val roadStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 1.5f * density
            color = lineColor
        }
        val radius = 10f * density
        canvas.drawRoundRect(lane, radius, radius, roadPaint)
        canvas.drawRoundRect(lane, radius, radius, roadStroke)
        // Ligne médiane de la voie, en pointillés.
        val dash = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 2f * density
            color = lineColor
            pathEffect = DashPathEffect(floatArrayOf(8f * density, 8f * density), 0f)
        }
        canvas.drawLine(w / 2f, pad + 4f * density, w / 2f, h - pad - 4f * density, dash)
        // Curseur (le bateau) : décalé selon le XTE, avec une marge des bords de la voie.
        val cursorR = 7f * density
        val margin = 5f * density
        val maxOffset = max(laneW / 2f - cursorR - margin, 0f)
        val fraction = xteNm?.let { NavSender.xteFraction(it) } ?: 0.0
        val cx = w / 2f + (fraction * maxOffset).toFloat()
        val cy = h / 2f
        val cursorPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = if (xteNm == null) dimColor else cursorColor
        }
        val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 2f * density
            color = lineColor
        }
        canvas.drawCircle(cx, cy, cursorR, cursorPaint)
        canvas.drawCircle(cx, cy, cursorR, ringPaint)
    }
}
