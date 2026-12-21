package gg.neighbor.musedive.service

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RectF
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import gg.neighbor.musedive.device.TalkPhase
import gg.neighbor.musedive.device.TalkState
import gg.neighbor.musedive.session.SessionPhase
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/**
 * Draws MusePilot's on-screen overlays using AccessibilityService's TYPE_ACCESSIBILITY_OVERLAY
 * (no SYSTEM_ALERT_WINDOW permission required):
 * 1. Draggable floating Muse voice button (single tap to talk to Muse from any app)
 * 2. Top status / voice waveform pill banner
 * 3. Animated orange Muse pointer & tap ripple when Muse taps or swipes
 */
class MuseOverlayController(private val context: Context) {

    private val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val mainHandler = Handler(Looper.getMainLooper())
    private val density = context.resources.displayMetrics.density.coerceAtLeast(1f)

    private var pointerView: MusePointerOverlayView? = null
    private var bannerView: MuseStatusBannerView? = null
    private var bubbleView: MuseFloatingButtonView? = null
    private var bubbleParams: WindowManager.LayoutParams? = null

    private var attached = false
    private var hiddenForScreenshot = false
    private var onBubbleTap: (() -> Unit)? = null

    private var currentSessionPhase: SessionPhase = SessionPhase.IDLE
    private var currentConnected: Boolean = false
    private var currentTalkState: TalkState = TalkState()
    private var currentActionLabel: String = ""

    fun show(onTap: () -> Unit) {
        onBubbleTap = onTap
        mainHandler.post {
            if (attached) return@post
            attachViews()
        }
    }

    fun hide() {
        mainHandler.post {
            detachViews()
        }
    }

    fun updateState(
        sessionPhase: SessionPhase,
        connected: Boolean,
        talkState: TalkState,
        actionLabel: String = "",
    ) {
        currentSessionPhase = sessionPhase
        currentConnected = connected
        currentTalkState = talkState
        currentActionLabel = actionLabel
        mainHandler.post {
            bubbleView?.updateVisual(sessionPhase, connected, talkState)
            bannerView?.updateVisual(sessionPhase, talkState, actionLabel)
            applyVisibility()
        }
    }

    fun animateTap(xPx: Float, yPx: Float) {
        mainHandler.post {
            pointerView?.animateTap(xPx, yPx)
        }
    }

    fun animateSwipe(x1Px: Float, y1Px: Float, x2Px: Float, y2Px: Float, durationMs: Long) {
        mainHandler.post {
            pointerView?.animateSwipe(x1Px, y1Px, x2Px, y2Px, durationMs)
        }
    }

    fun setHiddenForScreenshot(hidden: Boolean) {
        hiddenForScreenshot = hidden
        if (Looper.myLooper() == Looper.getMainLooper()) {
            applyVisibility()
        } else {
            val latch = java.util.concurrent.CountDownLatch(1)
            mainHandler.post {
                applyVisibility()
                latch.countDown()
            }
            runCatching { latch.await(120, java.util.concurrent.TimeUnit.MILLISECONDS) }
        }
    }

    private fun applyVisibility() {
        val showBanner = !hiddenForScreenshot && (
            currentTalkState.phase != TalkPhase.IDLE ||
                currentSessionPhase == SessionPhase.RUNNING
            )
        pointerView?.visibility = if (hiddenForScreenshot) View.INVISIBLE else View.VISIBLE
        bubbleView?.visibility = if (hiddenForScreenshot) View.INVISIBLE else View.VISIBLE
        bannerView?.visibility = if (showBanner) View.VISIBLE else View.GONE
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun attachViews() {
        if (attached) return
        val dm = context.resources.displayMetrics

        // 1. Full-screen non-touchable pointer layer
        val pv = MusePointerOverlayView(context, density)
        val pvParams = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
        }

        // 2. Top status / voice pill banner (non-touchable)
        val bv = MuseStatusBannerView(context, density)
        val bannerWidth = (dm.widthPixels * 0.90f).toInt()
        val bvParams = WindowManager.LayoutParams(
            bannerWidth,
            (58 * density).toInt(),
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            y = (42 * density).toInt()
        }

        // 3. Draggable floating Muse voice button
        val sizePx = (58 * density).toInt()
        val fab = MuseFloatingButtonView(context, density)
        val fabParams = WindowManager.LayoutParams(
            sizePx,
            sizePx,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = dm.widthPixels - sizePx - (14 * density).toInt()
            y = (dm.heightPixels * 0.62f).toInt()
        }

        var downRawX = 0f
        var downRawY = 0f
        var startX = 0
        var startY = 0
        var dragging = false
        val slop = 10f * density

        fab.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downRawX = event.rawX
                    downRawY = event.rawY
                    startX = fabParams.x
                    startY = fabParams.y
                    dragging = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - downRawX
                    val dy = event.rawY - downRawY
                    if (!dragging && hypot(dx.toDouble(), dy.toDouble()) > slop) {
                        dragging = true
                    }
                    if (dragging) {
                        fabParams.x = (startX + dx.toInt()).coerceIn(0, dm.widthPixels - sizePx)
                        fabParams.y = (startY + dy.toInt()).coerceIn((36 * density).toInt(), dm.heightPixels - sizePx - (40 * density).toInt())
                        runCatching { wm.updateViewLayout(fab, fabParams) }
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (!dragging) {
                        onBubbleTap?.invoke()
                    } else {
                        // Snap gently to nearest horizontal edge
                        val margin = (12 * density).toInt()
                        val targetX = if (fabParams.x + sizePx / 2 < dm.widthPixels / 2) {
                            margin
                        } else {
                            dm.widthPixels - sizePx - margin
                        }
                        fabParams.x = targetX
                        runCatching { wm.updateViewLayout(fab, fabParams) }
                    }
                    true
                }
                else -> false
            }
        }

        runCatching {
            wm.addView(pv, pvParams)
            wm.addView(bv, bvParams)
            wm.addView(fab, fabParams)
            pointerView = pv
            bannerView = bv
            bubbleView = fab
            bubbleParams = fabParams
            attached = true
            fab.updateVisual(currentSessionPhase, currentConnected, currentTalkState)
            bv.updateVisual(currentSessionPhase, currentTalkState, currentActionLabel)
            applyVisibility()
        }.onFailure {
            detachViews()
        }
    }

    private fun detachViews() {
        pointerView?.let { runCatching { wm.removeView(it) } }
        bannerView?.let { runCatching { wm.removeView(it) } }
        bubbleView?.let { runCatching { wm.removeView(it) } }
        pointerView = null
        bannerView = null
        bubbleView = null
        bubbleParams = null
        attached = false
    }
}

/**
 * Shared miniature Muse pixel face drawer for overlay canvas views.
 */
private fun drawMiniMuseFace(
    canvas: Canvas,
    cx: Float,
    cy: Float,
    radius: Float,
    eyeColor: Int,
) {
    val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#111114")
        style = Paint.Style.FILL
    }
    canvas.drawCircle(cx, cy, radius, bgPaint)

    // 7x5 pixel head silhouette + eyes
    val cell = radius * 0.22f
    val headPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.FILL
    }
    val headRect = RectF(
        cx - cell * 3.0f,
        cy - cell * 2.1f,
        cx + cell * 3.0f,
        cy + cell * 2.1f,
    )
    canvas.drawRoundRect(headRect, cell * 1.1f, cell * 1.1f, headPaint)

    val eyePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = eyeColor
        style = Paint.Style.FILL
    }
    val eyeR = cell * 0.65f
    canvas.drawCircle(cx - cell * 1.2f, cy - cell * 0.1f, eyeR, eyePaint)
    canvas.drawCircle(cx + cell * 1.2f, cy - cell * 0.1f, eyeR, eyePaint)
}

/**
 * Floating draggable circular Muse button.
 */
private class MuseFloatingButtonView(
    context: Context,
    private val density: Float,
) : View(context) {
    private var ringColor: Int = Color.parseColor("#22C55E")
    private var pulseLevel: Float = 0f

    private val shadowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(95, 0, 0, 0)
        style = Paint.Style.FILL
    }
    private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 3.2f * density
    }

    fun updateVisual(sessionPhase: SessionPhase, connected: Boolean, talk: TalkState) {
        ringColor = when {
            talk.phase == TalkPhase.LISTENING -> Color.parseColor("#00D4FF")
            talk.phase == TalkPhase.SENDING || talk.phase == TalkPhase.THINKING -> Color.parseColor("#FF4D00")
            talk.phase == TalkPhase.SPEAKING -> Color.parseColor("#A855F7")
            talk.phase == TalkPhase.ERROR -> Color.parseColor("#EF4444")
            sessionPhase == SessionPhase.RUNNING -> Color.parseColor("#FF4D00")
            connected -> Color.parseColor("#22C55E")
            else -> Color.parseColor("#F59E0B")
        }
        pulseLevel = talk.level
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        val cx = width / 2f
        val cy = height / 2f
        val r = min(width, height) / 2f - 4f * density

        canvas.drawCircle(cx, cy + 2f * density, r, shadowPaint)
        drawMiniMuseFace(canvas, cx, cy, r - 1.5f * density, ringColor)

        ringPaint.color = ringColor
        ringPaint.strokeWidth = (2.8f + pulseLevel * 2.4f) * density
        canvas.drawCircle(cx, cy, r - 1.5f * density, ringPaint)
    }
}

/**
 * Top dark pill banner showing live voice waveform, Muse status, or Muse reply.
 */
private class MuseStatusBannerView(
    context: Context,
    private val density: Float,
) : View(context) {
    private var talk: TalkState = TalkState()
    private var sessionPhase: SessionPhase = SessionPhase.IDLE
    private var actionLabel: String = ""
    private var animTick: Int = 0

    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#EA121216")
        style = Paint.Style.FILL
    }
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#33FFFFFF")
        style = Paint.Style.STROKE
        strokeWidth = 1f * density
    }
    private val titlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 14f * density
        isFakeBoldText = true
    }
    private val subPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#FFB4B4B8")
        textSize = 11.5f * density
    }
    private val barPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#FF4D00")
        style = Paint.Style.FILL
    }

    private val tickRunnable = object : Runnable {
        override fun run() {
            if (visibility == VISIBLE && (talk.phase == TalkPhase.LISTENING || talk.phase == TalkPhase.THINKING || sessionPhase == SessionPhase.RUNNING)) {
                animTick++
                invalidate()
                postDelayed(this, 70L)
            }
        }
    }

    fun updateVisual(phase: SessionPhase, talkState: TalkState, action: String) {
        sessionPhase = phase
        talk = talkState
        actionLabel = action
        removeCallbacks(tickRunnable)
        if (talk.phase == TalkPhase.LISTENING || talk.phase == TalkPhase.THINKING || phase == SessionPhase.RUNNING) {
            post(tickRunnable)
        }
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        val rect = RectF(2f * density, 2f * density, w - 2f * density, h - 2f * density)
        val corner = h / 2f

        canvas.drawRoundRect(rect, corner, corner, bgPaint)
        canvas.drawRoundRect(rect, corner, corner, borderPaint)

        // Left Muse icon
        val iconR = 16f * density
        val iconCx = 28f * density
        val iconCy = h / 2f
        val accent = when {
            talk.phase == TalkPhase.LISTENING -> Color.parseColor("#00D4FF")
            talk.phase == TalkPhase.SPEAKING -> Color.parseColor("#A855F7")
            talk.phase == TalkPhase.ERROR -> Color.parseColor("#EF4444")
            else -> Color.parseColor("#FF4D00")
        }
        drawMiniMuseFace(canvas, iconCx, iconCy, iconR, accent)

        // Title + subtitle
        val primaryText = when (talk.phase) {
            TalkPhase.LISTENING -> "話してください…"
            TalkPhase.SENDING -> "送信中…"
            TalkPhase.THINKING -> "考えています…"
            TalkPhase.SPEAKING -> talk.reply.ifEmpty { "Muse" }
            TalkPhase.ERROR -> talk.status
            TalkPhase.IDLE -> if (actionLabel.isNotEmpty()) "操作中: $actionLabel" else "Muse が操作中…"
        }
        val secondaryText = when {
            talk.phase == TalkPhase.SPEAKING && talk.heard.isNotEmpty() -> talk.heard
            talk.phase == TalkPhase.THINKING && talk.heard.isNotEmpty() -> talk.heard
            else -> ""
        }

        val textLeft = 54f * density
        val textMaxW = w - textLeft - 58f * density
        val clippedTitle = ellipsize(primaryText, titlePaint, textMaxW)
        if (secondaryText.isNotEmpty()) {
            canvas.drawText(clippedTitle, textLeft, h / 2f - 2f * density, titlePaint)
            val clippedSub = ellipsize(secondaryText, subPaint, textMaxW)
            canvas.drawText(clippedSub, textLeft, h / 2f + 13f * density, subPaint)
        } else {
            val fm = titlePaint.fontMetrics
            val baseline = h / 2f - (fm.ascent + fm.descent) / 2f
            canvas.drawText(clippedTitle, textLeft, baseline, titlePaint)
        }

        // Right animated orange waveform bars (like the video's Dynamic Island bars)
        barPaint.color = accent
        val barCount = 5
        val barW = 3.2f * density
        val gap = 3.2f * density
        val rightStart = w - 18f * density - (barCount * barW + (barCount - 1) * gap)
        val maxBarH = 22f * density
        val minBarH = 5f * density
        for (i in 0 until barCount) {
            val wave = when (talk.phase) {
                TalkPhase.LISTENING -> {
                    val base = max(0.18f, talk.level)
                    val s = abs(sin((animTick * 0.45 + i * 0.9))).toFloat()
                    min(1f, base * (0.45f + 0.75f * s))
                }
                TalkPhase.SENDING, TalkPhase.THINKING, TalkPhase.IDLE -> {
                    abs(sin((animTick * 0.35 + i * 0.7))).toFloat() * 0.65f + 0.15f
                }
                else -> 0.25f
            }
            val bh = minBarH + (maxBarH - minBarH) * wave
            val bx = rightStart + i * (barW + gap)
            val by = (h - bh) / 2f
            canvas.drawRoundRect(RectF(bx, by, bx + barW, by + bh), barW / 2f, barW / 2f, barPaint)
        }
    }

    private fun ellipsize(text: String, paint: Paint, maxWidth: Float): String {
        val singleLine = text.replace('\n', ' ').trim()
        if (paint.measureText(singleLine) <= maxWidth) return singleLine
        val ellipsis = "…"
        var end = singleLine.length
        while (end > 1 && paint.measureText(singleLine.substring(0, end) + ellipsis) > maxWidth) {
            end--
        }
        return singleLine.substring(0, max(1, end)) + ellipsis
    }
}

/**
 * Full-screen transparent overlay that smoothly glides an orange pointer + mini Muse badge
 * to tap/swipe targets and shows a tap ripple, matching the MusePilot demo video.
 */
private class MusePointerOverlayView(
    context: Context,
    private val density: Float,
) : View(context) {
    private var cursorX = -1f
    private var cursorY = -1f
    private var cursorAlpha = 0f

    private var rippleX = -1f
    private var rippleY = -1f
    private var rippleProgress = 1f // 0..1

    private var moveAnim: ValueAnimator? = null
    private var rippleAnim: ValueAnimator? = null
    private var fadeAnim: ValueAnimator? = null

    private val fadeRunnable = Runnable {
        fadeAnim?.cancel()
        fadeAnim = ValueAnimator.ofFloat(cursorAlpha, 0f).apply {
            duration = 350L
            addUpdateListener {
                cursorAlpha = it.animatedValue as Float
                invalidate()
            }
            start()
        }
    }

    private val pointerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#FF4D00")
        style = Paint.Style.FILL
    }
    private val pointerStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.STROKE
        strokeWidth = 2f * density
        strokeJoin = Paint.Join.ROUND
    }
    private val ripplePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#FF4D00")
        style = Paint.Style.STROKE
        strokeWidth = 3f * density
    }

    fun animateTap(targetX: Float, targetY: Float) {
        removeCallbacks(fadeRunnable)
        fadeAnim?.cancel()
        val startX = if (cursorX < 0f) targetX else cursorX
        val startY = if (cursorY < 0f) targetY else cursorY
        cursorAlpha = 1f

        moveAnim?.cancel()
        moveAnim = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 170L
            interpolator = DecelerateInterpolator()
            addUpdateListener { anim ->
                val f = anim.animatedValue as Float
                cursorX = startX + (targetX - startX) * f
                cursorY = startY + (targetY - startY) * f
                invalidate()
            }
            start()
        }

        rippleX = targetX
        rippleY = targetY
        rippleAnim?.cancel()
        rippleAnim = ValueAnimator.ofFloat(0f, 1f).apply {
            startDelay = 120L
            duration = 360L
            interpolator = DecelerateInterpolator()
            addUpdateListener { anim ->
                rippleProgress = anim.animatedValue as Float
                invalidate()
            }
            start()
        }

        postDelayed(fadeRunnable, 2_000L)
    }

    fun animateSwipe(x1: Float, y1: Float, x2: Float, y2: Float, durationMs: Long) {
        removeCallbacks(fadeRunnable)
        fadeAnim?.cancel()
        cursorX = x1
        cursorY = y1
        cursorAlpha = 1f

        moveAnim?.cancel()
        moveAnim = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = durationMs.coerceIn(180L, 900L)
            interpolator = DecelerateInterpolator()
            addUpdateListener { anim ->
                val f = anim.animatedValue as Float
                cursorX = x1 + (x2 - x1) * f
                cursorY = y1 + (y2 - y1) * f
                invalidate()
            }
            start()
        }

        postDelayed(fadeRunnable, 2_000L)
    }

    override fun onDraw(canvas: Canvas) {
        if (rippleProgress < 1f && rippleX >= 0f) {
            val r = (10f + 26f * rippleProgress) * density
            ripplePaint.alpha = ((1f - rippleProgress) * 230).toInt().coerceIn(0, 255)
            canvas.drawCircle(rippleX, rippleY, r, ripplePaint)
        }

        if (cursorAlpha <= 0.01f || cursorX < 0f) return
        val alphaInt = (cursorAlpha * 255).toInt().coerceIn(0, 255)
        pointerPaint.alpha = alphaInt
        pointerStrokePaint.alpha = alphaInt

        // Orange pointer arrow pointing at (cursorX, cursorY)
        val path = Path().apply {
            moveTo(cursorX, cursorY)
            lineTo(cursorX + 4f * density, cursorY + 22f * density)
            lineTo(cursorX + 10f * density, cursorY + 16f * density)
            lineTo(cursorX + 20f * density, cursorY + 15f * density)
            close()
        }
        canvas.drawPath(path, pointerPaint)
        canvas.drawPath(path, pointerStrokePaint)

        // Little Muse avatar badge next to the pointer (just like the video!)
        val badgeR = 13f * density
        val badgeCx = cursorX + 26f * density
        val badgeCy = cursorY + 26f * density
        canvas.saveLayerAlpha(
            badgeCx - badgeR - 4f,
            badgeCy - badgeR - 4f,
            badgeCx + badgeR + 4f,
            badgeCy + badgeR + 4f,
            alphaInt,
        )
        drawMiniMuseFace(canvas, badgeCx, badgeCy, badgeR, Color.parseColor("#FF4D00"))
        canvas.restore()
    }
}
