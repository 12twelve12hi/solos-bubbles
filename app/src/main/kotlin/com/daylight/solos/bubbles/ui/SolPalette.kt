package com.daylight.solos.bubbles.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.DashPathEffect
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.drawable.Drawable
import android.util.TypedValue
import android.view.View
import android.view.ViewOutlineProvider
import android.view.animation.Interpolator
import android.view.animation.PathInterpolator
import android.widget.LinearLayout
import androidx.annotation.ColorInt
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import com.daylight.solos.bubbles.core.model.BubbleKind
import com.daylight.solos.bubbles.core.model.StatusGlyph
import kotlin.math.min

/**
 * Official Daylight Sol:OS 8-bit grayscale palette & monochrome drawing primitives
 * for the DC-1 LivePaper reflective/transflective LCD (60-120Hz, 256 discrete gray levels).
 *
 * CRITICAL HARDWARE INVARIANT:
 * - Zero color reliance, zero Gaussian blurs, zero muddy drop shadows.
 * - Zero EPD/E-Ink workarounds: crisp 140ms-240ms fluid motion on standard Android HWUI pipeline.
 * - WCAG AA+ grayscale allocation: all readable secondary/meta text uses `--os-400` (#535353, 7.69:1 on #FFFFFF)
 *   rather than `--os-300` (#858585, 3.69:1), reserving `--os-300` for large decorative glyphs only.
 */
object SolPalette {
    // Official Sol:OS Day Mode tokens (Compose Color)
    val Os0: Color = Color(0xFFFFFFFF)      // Base paper / ground
    val Os50: Color = Color(0xFFF7F7F7)     // Surface panels / cards
    val Os100: Color = Color(0xFFDCD5C9)    // Solid hairline border (1-2dp)
    val Os150: Color = Color(0xFFF5F5F5)    // Recessed canvas / tracks
    val Os200: Color = Color(0xFFCCCCCC)    // Disabled borders / inactive states
    val Os300: Color = Color(0xFF858585)    // Decorative glyphs / low-emphasis non-text only
    val Os400: Color = Color(0xFF535353)    // Secondary text ink (7.69:1 AAA on Os0, 7.16:1 on Os50)
    val Os800: Color = Color(0xFF343434)    // Dark fields / pressed states
    val Os900: Color = Color(0xFF1A1A1A)    // Primary text ink / active pills / 1.5-2px borders (17.4:1 AAA)
    val Os1000: Color = Color(0xFF000000)   // Max black ink / focus rings (21:1 AAA)

    // Calibrated brand grays for grayscale differentiability
    val BrandYellowGray: Color = Color(0xFFCECECE)
    val BrandAmberGray: Color = Color(0xFF9D9D9E)
    val BrandOrangeGray: Color = Color(0xFF6C6C6D)

    // LivePaper fluid 60-120Hz motion timing (never E-Ink paused)
    const val MOTION_FAST_MS: Long = 140L
    const val MOTION_MEDIUM_MS: Long = 190L
    const val MOTION_SETTLE_MS: Long = 240L

    /** Android AOSP MotionEvent.TOOL_TYPE_PALM (= 5, @hide in SDK). */
    const val MOTION_EVENT_TOOL_TYPE_PALM: Int = 5

    /** Cubic-bezier(0.22, 0.61, 0.36, 1) ease-out for crisp 60-120Hz LivePaper transitions. */
    fun easeOutInterpolator(): Interpolator = PathInterpolator(0.22f, 0.61f, 0.36f, 1f)

    /** Android ColorInt tokens for native WindowManager overlay Views. */
    object IntColors {
        @ColorInt const val OS_0: Int = 0xFFFFFFFF.toInt()
        @ColorInt const val OS_50: Int = 0xFFF7F7F7.toInt()
        @ColorInt const val OS_100: Int = 0xFFDCD5C9.toInt()
        @ColorInt const val OS_100_ALPHA: Int = 0x14000000
        @ColorInt const val OS_150: Int = 0xFFF5F5F5.toInt()
        @ColorInt const val OS_200: Int = 0xFFCCCCCC.toInt()
        @ColorInt const val OS_300: Int = 0xFF858585.toInt()
        @ColorInt const val OS_400: Int = 0xFF535353.toInt()
        @ColorInt const val OS_800: Int = 0xFF343434.toInt()
        @ColorInt const val OS_900: Int = 0xFF1A1A1A.toInt()
        @ColorInt const val OS_1000: Int = 0xFF000000.toInt()
        @ColorInt const val BRAND_YELLOW_GRAY: Int = 0xFFCECECE.toInt()
        @ColorInt const val BRAND_AMBER_GRAY: Int = 0xFF9D9D9E.toInt()
        @ColorInt const val BRAND_ORANGE_GRAY: Int = 0xFF6C6C6D.toInt()
        @ColorInt const val HC_DISABLED: Int = 0xFF595959.toInt()
    }

    /** Mode-aware monochrome token set (Day Mode vs. High Contrast Mode). */
    data class MonochromeTokens(
        val highContrast: Boolean,
        val ground: Color,
        val surface: Color,
        val recessed: Color,
        val hairline: Color,
        val strongBorder: Color,
        val disabled: Color,
        val tertiaryInk: Color,
        val secondaryInk: Color,
        val pressedFill: Color,
        val primaryInk: Color,
        val maxInk: Color,
        val borderWidthDp: Float,
    )

    val DayTokens = MonochromeTokens(
        highContrast = false,
        ground = Os0,
        surface = Os50,
        recessed = Os150,
        hairline = Os100,
        strongBorder = Os900,
        disabled = Os200,
        // WCAG AA+ fix: use --os-400 (7.69:1 on Os0, 7.16:1 on Os50) for readable placeholders/meta text
        tertiaryInk = Os400,
        secondaryInk = Os400,
        pressedFill = Os800,
        primaryInk = Os900,
        maxInk = Os1000,
        borderWidthDp = 1.5f,
    )

    val HighContrastTokens = MonochromeTokens(
        highContrast = true,
        ground = Os0,
        surface = Os0,
        recessed = Os50,
        hairline = Os1000,
        strongBorder = Os1000,
        disabled = Color(0xFF595959),
        tertiaryInk = Os900,
        secondaryInk = Os900,
        pressedFill = Os1000,
        primaryInk = Os1000,
        maxInk = Os1000,
        borderWidthDp = 2f,
    )

    fun dpToPx(context: Context, dp: Float): Float =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, dp, context.resources.displayMetrics)

    fun dpToPxInt(context: Context, dp: Float): Int =
        dpToPx(context, dp).toInt().coerceAtLeast(1)

    fun spToPx(context: Context, sp: Float): Float =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, sp, context.resources.displayMetrics)

    // Reusable per-thread drawing scratch objects so 60-120Hz canvas passes allocate zero GC churn.
    private class DrawScratch {
        val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
        val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            textAlign = Paint.Align.CENTER
            isFakeBoldText = true
        }
        val path = Path()
        val rect1 = RectF()
        val rect2 = RectF()
    }

    private val drawScratch = ThreadLocal.withInitial { DrawScratch() }

    /**
     * Crisp 1-2px bordered pill/card Drawable with optional dashed stroke and optional 2dp `--os-1000`
     * keyboard focus ring separated by a 2dp white gap (zero blur, zero shadow).
     */
    fun createBorderedCardDrawable(
        @ColorInt fillColor: Int = IntColors.OS_0,
        @ColorInt borderColor: Int = IntColors.OS_900,
        borderWidthPx: Float = 3f,
        cornerRadiusPx: Float = 24f,
        dashed: Boolean = false,
        focusRingWidthPx: Float = 0f,
    ): Drawable = BorderedCardDrawable(
        fillColor = fillColor,
        borderColor = borderColor,
        borderWidthPx = borderWidthPx,
        cornerRadiusPx = cornerRadiusPx,
        dashed = dashed,
        focusRingWidthPx = focusRingWidthPx,
    )

    /**
     * Creates a focus-aware monochrome button Drawable that renders a crisp 2dp `--os-1000` focus ring
     * separated by a 2dp `--os-0` gap when focused via hardware keyboard / TalkBack.
     */
    fun createFocusableButtonDrawable(
        context: Context,
        @ColorInt fillColor: Int = IntColors.OS_0,
        @ColorInt borderColor: Int = IntColors.OS_900,
        borderWidthDp: Float = 1.25f,
        cornerRadiusDp: Float = 8f,
        dashed: Boolean = false,
    ): Drawable = BorderedCardDrawable(
        fillColor = fillColor,
        borderColor = borderColor,
        borderWidthPx = dpToPx(context, borderWidthDp),
        cornerRadiusPx = dpToPx(context, cornerRadiusDp),
        dashed = dashed,
        focusRingWidthPx = dpToPx(context, 2f),
        focusGapPx = dpToPx(context, 2f),
    )

    /**
     * Subtle 45-degree diagonal hatch pattern Drawable for loading / ai-staged / needs_human states.
     */
    fun createDiagonalHatchDrawable(
        @ColorInt backgroundColor: Int = IntColors.OS_50,
        @ColorInt stripeColor: Int = IntColors.OS_200,
        stripeWidthPx: Float = 2f,
        stripeSpacingPx: Float = 10f,
        cornerRadiusPx: Float = 24f,
        @ColorInt borderColor: Int = IntColors.OS_900,
        borderWidthPx: Float = 3f,
    ): Drawable = DiagonalHatchDrawable(
        backgroundColor = backgroundColor,
        stripeColor = stripeColor,
        stripeWidthPx = stripeWidthPx,
        stripeSpacingPx = stripeSpacingPx,
        cornerRadiusPx = cornerRadiusPx,
        borderColor = borderColor,
        borderWidthPx = borderWidthPx,
    )

    /**
     * Draws a crisp 4-point AI origin diamond/spark glyph in monochrome ink (zero per-frame allocations).
     */
    fun drawAiOriginDiamond(
        canvas: Canvas,
        cx: Float,
        cy: Float,
        radius: Float,
        @ColorInt fillColor: Int = IntColors.OS_900,
        @ColorInt strokeColor: Int = IntColors.OS_0,
    ) {
        val scratch = drawScratch.get()!!
        val inner = radius * 0.34f
        val path = scratch.path
        path.reset()
        path.moveTo(cx, cy - radius)
        path.lineTo(cx + inner, cy - inner)
        path.lineTo(cx + radius, cy)
        path.lineTo(cx + inner, cy + inner)
        path.lineTo(cx, cy + radius)
        path.lineTo(cx - inner, cy + inner)
        path.lineTo(cx - radius, cy)
        path.lineTo(cx - inner, cy - inner)
        path.close()

        val strokePaint = scratch.strokePaint
        strokePaint.color = strokeColor
        strokePaint.strokeWidth = (radius * 0.45f).coerceAtLeast(1.5f)
        strokePaint.pathEffect = null

        val fillPaint = scratch.fillPaint
        fillPaint.color = fillColor

        canvas.drawPath(path, strokePaint)
        canvas.drawPath(path, fillPaint)
    }

    /**
     * Draws distinct geometric monochrome glyphs for the 4 first-class bubble kinds (zero allocations).
     */
    fun drawBubbleKindGlyph(
        canvas: Canvas,
        kind: BubbleKind,
        cx: Float,
        cy: Float,
        radius: Float,
        @ColorInt inkColor: Int,
        strokeWidthPx: Float,
    ) {
        val scratch = drawScratch.get()!!
        val paint = scratch.strokePaint
        paint.color = inkColor
        paint.strokeWidth = strokeWidthPx
        paint.pathEffect = null

        val r1 = scratch.rect1
        val r2 = scratch.rect2

        when (kind) {
            BubbleKind.APP -> {
                // Crisp 2x2 rounded window grid
                val cell = radius * 0.62f
                val gap = radius * 0.16f
                val cr = radius * 0.18f
                r1.set(cx - gap - cell, cy - gap - cell, cx - gap, cy - gap)
                canvas.drawRoundRect(r1, cr, cr, paint)
                r1.set(cx + gap, cy - gap - cell, cx + gap + cell, cy - gap)
                canvas.drawRoundRect(r1, cr, cr, paint)
                r1.set(cx - gap - cell, cy + gap, cx - gap, cy + gap + cell)
                canvas.drawRoundRect(r1, cr, cr, paint)
                r1.set(cx + gap, cy + gap, cx + gap + cell, cy + gap + cell)
                canvas.drawRoundRect(r1, cr, cr, paint)
            }
            BubbleKind.CONVERSATION -> {
                // Geometric speech bubble with tail
                r1.set(cx - radius * 0.85f, cy - radius * 0.72f, cx + radius * 0.85f, cy + radius * 0.45f)
                canvas.drawRoundRect(r1, radius * 0.35f, radius * 0.35f, paint)
                val tail = scratch.path
                tail.reset()
                tail.moveTo(cx - radius * 0.28f, cy + radius * 0.45f)
                tail.lineTo(cx - radius * 0.56f, cy + radius * 0.86f)
                tail.lineTo(cx + radius * 0.10f, cy + radius * 0.45f)
                canvas.drawPath(tail, paint)
            }
            BubbleKind.LINK -> {
                // Interlocking monochrome link chain
                canvas.save()
                canvas.rotate(-45f, cx, cy)
                r1.set(cx - radius * 0.92f, cy - radius * 0.36f, cx + radius * 0.12f, cy + radius * 0.36f)
                r2.set(cx - radius * 0.12f, cy - radius * 0.36f, cx + radius * 0.92f, cy + radius * 0.36f)
                canvas.drawRoundRect(r1, radius * 0.36f, radius * 0.36f, paint)
                canvas.drawRoundRect(r2, radius * 0.36f, radius * 0.36f, paint)
                canvas.restore()
            }
            BubbleKind.MICRO_TOOL -> {
                // Crisp 3-slider micro-tool glyph
                val halfW = radius * 0.8f
                val fillPaint = scratch.fillPaint
                fillPaint.color = inkColor
                val y0 = cy - radius * 0.5f
                val y1 = cy
                val y2 = cy + radius * 0.5f
                canvas.drawLine(cx - halfW, y0, cx + halfW, y0, paint)
                canvas.drawCircle(cx - radius * 0.28f, y0, strokeWidthPx * 1.15f, fillPaint)
                canvas.drawLine(cx - halfW, y1, cx + halfW, y1, paint)
                canvas.drawCircle(cx + radius * 0.32f, y1, strokeWidthPx * 1.15f, fillPaint)
                canvas.drawLine(cx - halfW, y2, cx + halfW, y2, paint)
                canvas.drawCircle(cx - radius * 0.10f, y2, strokeWidthPx * 1.15f, fillPaint)
            }
        }
    }

    /**
     * Draws a monochrome geometric status badge at (cx, cy) without relying on color (zero allocations).
     */
    fun drawStatusGlyphBadge(
        canvas: Canvas,
        statusGlyph: StatusGlyph,
        unreadCount: Int,
        progressFraction: Float?,
        animationPhaseDeg: Float,
        cx: Float,
        cy: Float,
        radius: Float,
    ) {
        val scratch = drawScratch.get()!!
        val bgPaint = scratch.fillPaint
        val strokePaint = scratch.strokePaint
        strokePaint.pathEffect = null

        when {
            unreadCount > 0 || statusGlyph == StatusGlyph.UNREAD_COUNT -> {
                val label = if (unreadCount > 99) "99+" else unreadCount.coerceAtLeast(1).toString()
                val textPaint = scratch.textPaint
                textPaint.color = IntColors.OS_0
                textPaint.textSize = radius * 1.15f
                val textWidth = textPaint.measureText(label)
                val halfW = (textWidth * 0.5f + radius * 0.45f).coerceAtLeast(radius)
                val pill = scratch.rect1
                pill.set(cx - halfW, cy - radius, cx + halfW, cy + radius)
                bgPaint.color = IntColors.OS_900
                canvas.drawRoundRect(pill, radius, radius, bgPaint)
                strokePaint.color = IntColors.OS_0
                strokePaint.strokeWidth = (radius * 0.22f).coerceAtLeast(1.5f)
                canvas.drawRoundRect(pill, radius, radius, strokePaint)
                val fm = textPaint.fontMetrics
                val baseline = cy - (fm.ascent + fm.descent) * 0.5f
                canvas.drawText(label, cx, baseline, textPaint)
            }
            statusGlyph == StatusGlyph.NEEDS_HUMAN -> {
                bgPaint.color = IntColors.OS_1000
                canvas.drawCircle(cx, cy, radius, bgPaint)
                strokePaint.color = IntColors.OS_0
                strokePaint.strokeWidth = (radius * 0.22f).coerceAtLeast(1.5f)
                canvas.drawCircle(cx, cy, radius, strokePaint)
                strokePaint.strokeWidth = (radius * 0.28f).coerceAtLeast(2f)
                canvas.drawLine(cx, cy - radius * 0.45f, cx, cy + radius * 0.10f, strokePaint)
                bgPaint.color = IntColors.OS_0
                canvas.drawCircle(cx, cy + radius * 0.42f, (radius * 0.15f).coerceAtLeast(1.5f), bgPaint)
            }
            statusGlyph == StatusGlyph.LOADING || statusGlyph == StatusGlyph.RUNNING -> {
                bgPaint.color = IntColors.OS_0
                canvas.drawCircle(cx, cy, radius, bgPaint)
                strokePaint.color = IntColors.OS_200
                strokePaint.strokeWidth = (radius * 0.24f).coerceAtLeast(2f)
                canvas.drawCircle(cx, cy, radius * 0.78f, strokePaint)

                strokePaint.color = IntColors.OS_900
                val arcRect = scratch.rect1
                arcRect.set(cx - radius * 0.78f, cy - radius * 0.78f, cx + radius * 0.78f, cy + radius * 0.78f)
                val sweep = if (statusGlyph == StatusGlyph.LOADING && progressFraction != null) {
                    (progressFraction.coerceIn(0.08f, 1f) * 360f)
                } else {
                    135f
                }
                val startAngle = if (statusGlyph == StatusGlyph.LOADING && progressFraction != null) {
                    -90f
                } else {
                    animationPhaseDeg
                }
                canvas.drawArc(arcRect, startAngle, sweep, false, strokePaint)
            }
            statusGlyph == StatusGlyph.DONE -> {
                bgPaint.color = IntColors.OS_900
                canvas.drawCircle(cx, cy, radius, bgPaint)
                strokePaint.color = IntColors.OS_0
                strokePaint.strokeWidth = (radius * 0.24f).coerceAtLeast(1.8f)
                val check = scratch.path
                check.reset()
                check.moveTo(cx - radius * 0.42f, cy + radius * 0.02f)
                check.lineTo(cx - radius * 0.10f, cy + radius * 0.34f)
                check.lineTo(cx + radius * 0.45f, cy - radius * 0.30f)
                canvas.drawPath(check, strokePaint)
            }
            statusGlyph == StatusGlyph.ERROR -> {
                bgPaint.color = IntColors.OS_0
                canvas.drawCircle(cx, cy, radius, bgPaint)
                strokePaint.color = IntColors.OS_1000
                strokePaint.strokeWidth = (radius * 0.24f).coerceAtLeast(2f)
                canvas.drawCircle(cx, cy, radius * 0.90f, strokePaint)
                val d = radius * 0.36f
                canvas.drawLine(cx - d, cy - d, cx + d, cy + d, strokePaint)
                canvas.drawLine(cx + d, cy - d, cx - d, cy + d, strokePaint)
            }
            statusGlyph == StatusGlyph.IDLE -> {
                // Intentionally calm: no noisy badge when idle
            }
        }
    }
}

val LocalSolTokens = staticCompositionLocalOf { SolPalette.DayTokens }

private val SolDayColorScheme = lightColorScheme(
    primary = SolPalette.Os900,
    onPrimary = SolPalette.Os0,
    primaryContainer = SolPalette.Os150,
    onPrimaryContainer = SolPalette.Os1000,
    secondary = SolPalette.Os400,
    onSecondary = SolPalette.Os0,
    secondaryContainer = SolPalette.Os50,
    onSecondaryContainer = SolPalette.Os900,
    tertiary = SolPalette.Os800,
    onTertiary = SolPalette.Os0,
    background = SolPalette.Os0,
    onBackground = SolPalette.Os900,
    surface = SolPalette.Os0,
    onSurface = SolPalette.Os900,
    surfaceVariant = SolPalette.Os50,
    onSurfaceVariant = SolPalette.Os400,
    outline = SolPalette.Os100,
    outlineVariant = SolPalette.Os200,
    error = SolPalette.Os1000,
    onError = SolPalette.Os0,
)

private val SolHighContrastColorScheme = lightColorScheme(
    primary = SolPalette.Os1000,
    onPrimary = SolPalette.Os0,
    primaryContainer = SolPalette.Os50,
    onPrimaryContainer = SolPalette.Os1000,
    secondary = SolPalette.Os900,
    onSecondary = SolPalette.Os0,
    secondaryContainer = SolPalette.Os0,
    onSecondaryContainer = SolPalette.Os1000,
    tertiary = SolPalette.Os1000,
    onTertiary = SolPalette.Os0,
    background = SolPalette.Os0,
    onBackground = SolPalette.Os1000,
    surface = SolPalette.Os0,
    onSurface = SolPalette.Os1000,
    surfaceVariant = SolPalette.Os0,
    onSurfaceVariant = SolPalette.Os900,
    outline = SolPalette.Os1000,
    outlineVariant = SolPalette.Os900,
    error = SolPalette.Os1000,
    onError = SolPalette.Os0,
)

private val SolTypography = Typography(
    headlineLarge = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.SemiBold,
        fontSize = 26.sp,
        lineHeight = 32.sp,
        letterSpacing = (-0.3).sp,
    ),
    titleLarge = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.SemiBold,
        fontSize = 18.sp,
        lineHeight = 24.sp,
    ),
    titleMedium = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Medium,
        fontSize = 15.sp,
        lineHeight = 20.sp,
    ),
    bodyLarge = TextStyle(
        fontFamily = FontFamily.Serif,
        fontWeight = FontWeight.Normal,
        fontSize = 17.sp,
        lineHeight = 26.sp,
    ),
    bodyMedium = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Normal,
        fontSize = 14.sp,
        lineHeight = 20.sp,
    ),
    labelMedium = TextStyle(
        fontFamily = FontFamily.Monospace,
        fontWeight = FontWeight.Medium,
        fontSize = 12.sp,
        lineHeight = 16.sp,
        letterSpacing = 0.4.sp,
    ),
)

@Composable
fun SolMonochromeTheme(
    highContrast: Boolean = false,
    content: @Composable () -> Unit,
) {
    val tokens = if (highContrast) SolPalette.HighContrastTokens else SolPalette.DayTokens
    val scheme = if (highContrast) SolHighContrastColorScheme else SolDayColorScheme
    CompositionLocalProvider(LocalSolTokens provides tokens) {
        MaterialTheme(
            colorScheme = scheme,
            typography = SolTypography,
            content = content,
        )
    }
}

/**
 * Crisp 1-2px bordered card/pill Drawable (no drop shadow, no blur) with optional keyboard focus ring
 * (`2dp` `--os-1000` outer ring separated by a `2dp` `--os-0` gap when focused).
 */
class BorderedCardDrawable(
    @ColorInt private val fillColor: Int,
    @ColorInt private val borderColor: Int,
    private val borderWidthPx: Float,
    private val cornerRadiusPx: Float,
    private val dashed: Boolean = false,
    private val focusRingWidthPx: Float = 0f,
    private val focusGapPx: Float = 0f,
) : Drawable() {

    private var isFocusedState: Boolean = false
    private var isPressedState: Boolean = false

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = fillColor
    }

    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = borderColor
        strokeWidth = borderWidthPx
        if (dashed) {
            pathEffect = DashPathEffect(floatArrayOf(borderWidthPx * 3f, borderWidthPx * 2f), 0f)
        }
    }

    private val focusGapPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = SolPalette.IntColors.OS_0
        strokeWidth = focusGapPx
    }

    private val focusRingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = SolPalette.IntColors.OS_1000
        strokeWidth = focusRingWidthPx
    }

    private val rectF = RectF()
    private val focusRectF = RectF()

    override fun isStateful(): Boolean = focusRingWidthPx > 0f

    override fun onStateChange(state: IntArray): Boolean {
        val focused = state.contains(android.R.attr.state_focused)
        val pressed = state.contains(android.R.attr.state_pressed)
        if (focused != isFocusedState || pressed != isPressedState) {
            isFocusedState = focused
            isPressedState = pressed
            invalidateSelf()
            return true
        }
        return false
    }

    override fun draw(canvas: Canvas) {
        val b = bounds
        val extraInset = if (focusRingWidthPx > 0f && isFocusedState) focusRingWidthPx + focusGapPx else 0f
        val inset = borderWidthPx * 0.5f + extraInset
        rectF.set(b.left + inset, b.top + inset, b.right - inset, b.bottom - inset)
        if (rectF.width() <= 0f || rectF.height() <= 0f) return
        val clampedRadius = min(cornerRadiusPx, min(rectF.width(), rectF.height()) * 0.5f)
        fillPaint.color = if (isPressedState && fillColor == SolPalette.IntColors.OS_0) {
            SolPalette.IntColors.OS_150
        } else {
            fillColor
        }
        canvas.drawRoundRect(rectF, clampedRadius, clampedRadius, fillPaint)
        if (borderWidthPx > 0f) {
            canvas.drawRoundRect(rectF, clampedRadius, clampedRadius, borderPaint)
        }
        if (focusRingWidthPx > 0f && isFocusedState) {
            if (focusGapPx > 0f) {
                val gapInset = focusRingWidthPx + focusGapPx * 0.5f
                focusRectF.set(b.left + gapInset, b.top + gapInset, b.right - gapInset, b.bottom - gapInset)
                val gapR = min(cornerRadiusPx + focusGapPx * 0.5f, min(focusRectF.width(), focusRectF.height()) * 0.5f)
                canvas.drawRoundRect(focusRectF, gapR, gapR, focusGapPaint)
            }
            val ringInset = focusRingWidthPx * 0.5f
            focusRectF.set(b.left + ringInset, b.top + ringInset, b.right - ringInset, b.bottom - ringInset)
            val ringR = min(cornerRadiusPx + focusGapPx, min(focusRectF.width(), focusRectF.height()) * 0.5f)
            canvas.drawRoundRect(focusRectF, ringR, ringR, focusRingPaint)
        }
    }

    override fun setAlpha(alpha: Int) {
        fillPaint.alpha = alpha
        borderPaint.alpha = alpha
        invalidateSelf()
    }

    override fun setColorFilter(colorFilter: ColorFilter?) {
        fillPaint.colorFilter = colorFilter
        borderPaint.colorFilter = colorFilter
        invalidateSelf()
    }

    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
}

/**
 * Subtle 45-degree monochrome diagonal hatch Drawable for loading / ai-staged / needs_human states.
 */
class DiagonalHatchDrawable(
    @ColorInt private val backgroundColor: Int,
    @ColorInt private val stripeColor: Int,
    private val stripeWidthPx: Float,
    private val stripeSpacingPx: Float,
    private val cornerRadiusPx: Float,
    @ColorInt private val borderColor: Int,
    private val borderWidthPx: Float,
) : Drawable() {

    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = backgroundColor
    }

    private val stripePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = stripeColor
        strokeWidth = stripeWidthPx
    }

    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = borderColor
        strokeWidth = borderWidthPx
    }

    private val clipPath = Path()
    private val rectF = RectF()

    override fun onBoundsChange(bounds: Rect) {
        super.onBoundsChange(bounds)
        val inset = borderWidthPx * 0.5f
        rectF.set(bounds.left + inset, bounds.top + inset, bounds.right - inset, bounds.bottom - inset)
        val radius = min(cornerRadiusPx, min(rectF.width(), rectF.height()) * 0.5f)
        clipPath.reset()
        clipPath.addRoundRect(rectF, radius, radius, Path.Direction.CW)
    }

    override fun draw(canvas: Canvas) {
        if (rectF.isEmpty) {
            onBoundsChange(bounds)
        }
        val radius = min(cornerRadiusPx, min(rectF.width(), rectF.height()) * 0.5f)
        canvas.drawRoundRect(rectF, radius, radius, bgPaint)

        canvas.save()
        canvas.clipPath(clipPath)
        val step = stripeSpacingPx.coerceAtLeast(4f)
        val h = rectF.height()
        val w = rectF.width()
        var x = rectF.left - h
        val endX = rectF.right + h
        while (x <= endX) {
            canvas.drawLine(x, rectF.bottom, x + h, rectF.top, stripePaint)
            x += step
        }
        canvas.restore()

        if (borderWidthPx > 0f && w > 0f) {
            canvas.drawRoundRect(rectF, radius, radius, borderPaint)
        }
    }

    override fun setAlpha(alpha: Int) {
        bgPaint.alpha = alpha
        stripePaint.alpha = alpha
        borderPaint.alpha = alpha
        invalidateSelf()
    }

    override fun setColorFilter(colorFilter: ColorFilter?) {
        bgPaint.colorFilter = colorFilter
        stripePaint.colorFilter = colorFilter
        borderPaint.colorFilter = colorFilter
        invalidateSelf()
    }

    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
}

/**
 * Monochrome card container that clips all children (including opaque headers, ScrollViews,
 * WebViews, and ink canvases) to crisp `12dp` rounded corners and draws a sharp `1.5-2.5dp` `#1A1A1A`
 * (`--os-900` / `--os-1000` in High Contrast) border on top in `dispatchDraw` so it is never
 * obscured by child backgrounds on Daylight DC-1 LivePaper.
 */
class MonochromeBorderedCardLayout(
    context: Context,
    @ColorInt fillColor: Int = SolPalette.IntColors.OS_0,
    @ColorInt borderColor: Int = SolPalette.IntColors.OS_900,
    private var borderWidthPx: Float = SolPalette.dpToPx(context, 1.5f),
    private val cornerRadiusPx: Float = SolPalette.dpToPx(context, 12f),
) : LinearLayout(context) {

    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = borderColor
        strokeWidth = borderWidthPx
    }
    private val borderRect = RectF()

    init {
        orientation = VERTICAL
        setBackgroundColor(fillColor)
        elevation = 0f
        val insetPad = borderWidthPx.toInt().coerceAtLeast(1)
        setPadding(insetPad, insetPad, insetPad, insetPad)
        outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(view: View, outline: Outline) {
                outline.setRoundRect(0, 0, view.width, view.height, cornerRadiusPx)
            }
        }
        clipToOutline = true
    }

    fun updateStyle(
        @ColorInt fillColor: Int = SolPalette.IntColors.OS_0,
        @ColorInt borderColor: Int,
        newBorderWidthPx: Float,
    ) {
        setBackgroundColor(fillColor)
        borderWidthPx = newBorderWidthPx
        borderPaint.color = borderColor
        borderPaint.strokeWidth = newBorderWidthPx
        val insetPad = newBorderWidthPx.toInt().coerceAtLeast(1)
        setPadding(insetPad, insetPad, insetPad, insetPad)
        invalidate()
    }

    override fun dispatchDraw(canvas: Canvas) {
        super.dispatchDraw(canvas)
        val half = borderWidthPx * 0.5f
        borderRect.set(half, half, width - half, height - half)
        val r = min(cornerRadiusPx, min(borderRect.width(), borderRect.height()) * 0.5f)
        canvas.drawRoundRect(borderRect, r, r, borderPaint)
    }
}
