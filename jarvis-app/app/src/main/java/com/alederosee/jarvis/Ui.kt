package com.alederosee.jarvis

import android.animation.ValueAnimator
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Build
import android.os.SystemClock
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.animation.LinearInterpolator
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

/** Colores del tema "reactor". */
object Pal {
    const val BG = 0xFF050B16.toInt()
    const val SURFACE = 0xFF0B1D33.toInt()
    const val LINE = 0xFF18405A.toInt()
    const val CYAN = 0xFF45E0FF.toInt()
    const val GOLD = 0xFFFFC85A.toInt()
    const val INK = 0xFFDFF6FF.toInt()
    const val DIM = 0xFF8FB3C7.toInt()
    const val OK = 0xFF5BE49B.toInt()
    const val WARN = 0xFFFF9E6B.toInt()
}

const val MATCH = ViewGroup.LayoutParams.MATCH_PARENT
const val WRAP = ViewGroup.LayoutParams.WRAP_CONTENT

fun Context.dp(value: Number): Int =
    TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value.toFloat(), resources.displayMetrics).roundToInt()

fun lp(
    w: Int = MATCH,
    h: Int = WRAP,
    weight: Float = 0f,
    top: Int = 0,
    bottom: Int = 0,
    start: Int = 0,
    end: Int = 0,
): LinearLayout.LayoutParams = LinearLayout.LayoutParams(w, h, weight).apply {
    topMargin = top
    bottomMargin = bottom
    marginStart = start
    marginEnd = end
}

fun Context.label(
    text: CharSequence,
    size: Float = 15f,
    color: Int = Pal.INK,
    bold: Boolean = false,
): TextView = TextView(this).apply {
    this.text = text
    textSize = size
    setTextColor(color)
    if (bold) typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    setLineSpacing(0f, 1.15f)
}

fun Context.rounded(fill: Int, radiusDp: Int, stroke: Int? = null): GradientDrawable = GradientDrawable().apply {
    cornerRadius = dp(radiusDp).toFloat()
    setColor(fill)
    if (stroke != null) setStroke(dp(1), stroke)
}

/** Botón redondeado: relleno cian si es el principal, contorno si no. */
fun Context.pill(text: String, primary: Boolean = false, onClick: () -> Unit): TextView = TextView(this).apply {
    this.text = text
    gravity = Gravity.CENTER
    textSize = 15f
    typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    setTextColor(if (primary) Pal.BG else Pal.CYAN)
    minHeight = dp(48)
    setPadding(dp(16), dp(10), dp(16), dp(10))
    val shape = rounded(if (primary) Pal.CYAN else 0x00000000, 24, if (primary) null else Pal.CYAN)
    background = RippleDrawable(ColorStateList.valueOf(0x5545E0FF), shape, null)
    isClickable = true
    isFocusable = true
    setOnClickListener { onClick() }
}

/** Tarjeta con título pequeño en mayúsculas. */
fun Context.card(title: String? = null): LinearLayout = LinearLayout(this).apply {
    orientation = LinearLayout.VERTICAL
    setPadding(dp(18), dp(16), dp(18), dp(18))
    background = rounded(Pal.SURFACE, 20, Pal.LINE)
    if (title != null) {
        addView(
            label(title.uppercase(), 12f, Pal.CYAN, bold = true).apply { letterSpacing = 0.18f },
            lp(bottom = dp(10)),
        )
    }
}

fun Context.input(
    hint: String,
    value: String,
    type: Int = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_WORDS,
): EditText = EditText(this).apply {
    // Sin TYPE_TEXT_FLAG_MULTI_LINE el campo queda en una sola línea (y las claves siguen ocultas).
    inputType = type
    setText(value)
    this.hint = hint
    textSize = 16f
    setTextColor(Pal.INK)
    setHintTextColor(0x998FB3C7.toInt())
    background = rounded(Pal.BG, 12, Pal.LINE)
    setPadding(dp(14), dp(12), dp(14), dp(12))
}

fun EditText.onText(action: (String) -> Unit) {
    addTextChangedListener(object : TextWatcher {
        override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
        override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
        override fun afterTextChanged(s: Editable?) = action(s?.toString().orEmpty())
    })
}

/**
 * Deja espacio para las barras del sistema y el teclado. Desde Android 15 las apps se dibujan
 * detrás de las barras, así que el relleno se calcula con los márgenes que informa el sistema.
 */
fun applyInsets(target: View, padded: View, base: Int) {
    padded.setPadding(base, base, base, base)
    target.setOnApplyWindowInsetsListener { _, insets ->
        val (l, t, r, b) = barInsets(insets)
        padded.setPadding(base + l, base + t, base + r, base + b)
        insets
    }
}

private fun barInsets(insets: WindowInsets): List<Int> {
    if (Build.VERSION.SDK_INT >= 30) {
        val i = insets.getInsets(
            WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout() or WindowInsets.Type.ime(),
        )
        return listOf(i.left, i.top, i.right, i.bottom)
    }
    return legacyInsets(insets)
}

@Suppress("DEPRECATION")
private fun legacyInsets(insets: WindowInsets): List<Int> = listOf(
    insets.systemWindowInsetLeft,
    insets.systemWindowInsetTop,
    insets.systemWindowInsetRight,
    insets.systemWindowInsetBottom,
)

/** El "reactor" animado de Jarvis: anillos que giran y un núcleo que late más fuerte cuando habla. */
class ReactorView(context: Context) : View(context) {

    var speaking = false
        set(value) {
            field = value
            if (animator == null) invalidate()
        }

    private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val oval = RectF()
    private var animator: ValueAnimator? = null
    private var glow = 0f
    private var radius = 0f

    init {
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        // Respeta la opción del sistema de quitar animaciones.
        if (!ValueAnimator.areAnimatorsEnabled()) return
        animator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 1_000L
            repeatCount = ValueAnimator.INFINITE
            interpolator = LinearInterpolator()
            addUpdateListener { invalidate() }
            start()
        }
    }

    override fun onDetachedFromWindow() {
        animator?.cancel()
        animator = null
        super.onDetachedFromWindow()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        radius = min(w, h) / 2f - context.dp(4)
        // Degradado del núcleo, calculado una vez y escalado al dibujar.
        glowPaint.shader = RadialGradient(
            0f,
            0f,
            1f,
            intArrayOf(0xCC45E0FF.toInt(), 0x4045E0FF, 0x0045E0FF),
            floatArrayOf(0f, 0.55f, 1f),
            Shader.TileMode.CLAMP,
        )
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val r = radius
        if (r <= 0f) return
        val cx = width / 2f
        val cy = height / 2f
        val animated = animator != null
        val time = if (animated) (SystemClock.uptimeMillis() % 3_600_000L) / 1000f else 0f
        val target = if (speaking) 1f else 0f
        glow = if (animated) glow + (target - glow) * 0.08f else target
        val pulse = if (animated) sin(time * (2.2f + 6f * glow)) * 0.5f + 0.5f else 0.5f

        // Anillo exterior tenue
        ring.color = Pal.LINE
        ring.alpha = 255
        ring.strokeWidth = context.dp(1).toFloat()
        canvas.drawCircle(cx, cy, r, ring)

        // Tres arcos que giran
        ring.color = Pal.CYAN
        ring.alpha = 210
        ring.strokeWidth = context.dp(3).toFloat()
        val r1 = r * 0.92f
        oval.set(cx - r1, cy - r1, cx + r1, cy + r1)
        for (i in 0 until 3) canvas.drawArc(oval, time * 24f + i * 120f, 70f, false, ring)

        // Marcas alrededor, girando despacio al revés
        ring.alpha = 120
        ring.strokeWidth = context.dp(2).toFloat()
        for (i in 0 until 48) {
            val a = ((i * 7.5f - time * 8f) * PI / 180.0).toFloat()
            val outer = r * 0.80f
            val inner = r * if (i % 4 == 0) 0.70f else 0.75f
            canvas.drawLine(cx + cos(a) * outer, cy + sin(a) * outer, cx + cos(a) * inner, cy + sin(a) * inner, ring)
        }

        // Arcos interiores
        ring.alpha = 170
        val r2 = r * 0.60f
        oval.set(cx - r2, cy - r2, cx + r2, cy + r2)
        for (i in 0 until 4) canvas.drawArc(oval, -time * 40f + i * 90f, 50f, false, ring)

        // Núcleo luminoso
        val core = r * (0.34f + 0.05f * pulse * (0.4f + glow))
        val halo = core * 1.6f
        canvas.save()
        canvas.translate(cx, cy)
        canvas.scale(halo, halo)
        canvas.drawCircle(0f, 0f, 1f, glowPaint)
        canvas.restore()
        fill.color = Pal.INK
        fill.alpha = (170 + 85 * glow).toInt().coerceIn(0, 255)
        canvas.drawCircle(cx, cy, core * 0.42f, fill)
        ring.color = Pal.CYAN
        ring.alpha = 230
        ring.strokeWidth = context.dp(2).toFloat()
        canvas.drawCircle(cx, cy, core * 0.62f, ring)
    }
}
