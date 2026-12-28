package com.blueble

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.os.Build
import android.os.SystemClock
import android.provider.Settings
import android.util.AttributeSet
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import androidx.core.content.ContextCompat
import kotlin.math.PI
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.sin

/**
 * Interactive floating bubble field for nearby BlueBLE peers.
 * - Closer peers render as larger bubbles closer to center.
 * - Long-press grabs a bubble with haptic feedback and drags/pushes sibling bubbles.
 * - Quick tap plays a snappy pop animation (ring + droplets) and fires [onBubblePopped].
 * - Respects system "Remove animations" setting and stays idle when hidden.
 */
class BubbleFieldView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    data class BubbleItem(
        val id: String,
        val title: String,
        val subtitle: String,
        val initial: String,
        val signalStrength: Float,
        val isHighlighted: Boolean = false,
        val isSaved: Boolean = false,
        val isSos: Boolean = false,
        val isDemo: Boolean = false,
        val peer: DiscoveredPeer? = null
    )

    private class Node(
        var item: BubbleItem,
        val body: BubblePhysics.Body,
        var phase: Float,
        var scale: Float = 0.05f,
        var targetScale: Float = 1f,
        var alpha: Float = 1f
    )

    private class PopEffect(
        val x: Float,
        val y: Float,
        val radius: Float,
        val color: Int,
        val item: BubbleItem,
        val startMs: Long,
        val durationMs: Long,
        var fired: Boolean = false
    )

    var onBubblePopped: ((BubbleItem) -> Unit)? = null

    private val density = resources.displayMetrics.density
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop.toFloat()
    private val minRadiusPx = 38f * density
    private val maxRadiusPx = 54f * density
    private val collisionPaddingPx = 10f * density
    private val labelAllowancePx = 28f * density
    private val longPressTimeoutMs = 200L
    private val popDurationMs = 210L

    private val nodes = mutableListOf<Node>()
    private val popEffects = mutableListOf<PopEffect>()
    private var pendingItems: List<BubbleItem> = emptyList()
    private var isScanning = false
    private var lastFrameMs = 0L
    private var lastHapticMs = 0L
    private var animRunning = false

    // Pointer / drag state
    private var activeNode: Node? = null
    private var isDragging = false
    private var downX = 0f
    private var downY = 0f
    private var lastMoveX = 0f
    private var lastMoveY = 0f
    private var lastMoveMs = 0L
    private var dragOffsetX = 0f
    private var dragOffsetY = 0f
    private var estVx = 0f
    private var estVy = 0f

    private val longPressRunnable = Runnable {
        val node = activeNode ?: return@Runnable
        if (!isDragging) {
            isDragging = true
            node.body.isDragged = true
            node.targetScale = 1.14f
            parent?.requestDisallowInterceptTouchEvent(true)
            performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
            ensureAnimating()
        }
    }

    // Theme-aware colors
    private val primaryColor = ContextCompat.getColor(context, R.color.blueble_primary)
    private val successColor = ContextCompat.getColor(context, R.color.blueble_success)
    private val accentColor = ContextCompat.getColor(context, R.color.blueble_accent)
    private val dangerColor = ContextCompat.getColor(context, R.color.blueble_danger)
    private val goldColor = ContextCompat.getColor(context, R.color.blueble_gold)
    private val surfaceSubtleColor = ContextCompat.getColor(context, R.color.blueble_surface_subtle)

    // Reusable paints
    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = surfaceSubtleColor
    }
    private val radarPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.5f * density
        color = primaryColor
    }
    private val shadowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(38, 12, 34, 68)
    }
    private val haloPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 3f * density
    }
    private val bubbleFillPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.75f * density
        color = Color.argb(175, 255, 255, 255)
    }
    private val highlightPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeWidth = 4f * density
        color = Color.argb(165, 255, 255, 255)
    }
    private val initialPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        color = Color.WHITE
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
    }
    private val titlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        color = Color.WHITE
        textSize = 12.5f * density
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
    }
    private val subtitleBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(180, 12, 24, 44)
    }
    private val subtitlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        color = Color.WHITE
        textSize = 11f * density
    }
    private val popRingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 3f * density
    }
    private val dropletPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val bgRect = RectF()
    private val arcRect = RectF()
    private val pillRect = RectF()

    init {
        isClickable = true
        isFocusable = true
    }

    fun setScanning(scanning: Boolean) {
        if (isScanning == scanning) return
        isScanning = scanning
        if (isScanning) ensureAnimating() else invalidate()
    }

    fun submitItems(items: List<BubbleItem>) {
        pendingItems = items
        if (width > 0 && height > 0) {
            syncNodesWithItems(items)
            ensureAnimating()
        }
        contentDescription = when {
            items.isEmpty() -> "No people nearby yet"
            items.size == 1 -> "1 person nearby: ${items.first().title}. Tap to call, hold to move."
            else -> "${items.size} people nearby: ${items.joinToString { it.title }}. Tap a bubble to call, hold to move."
        }
        invalidate()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w > 0 && h > 0) {
            syncNodesWithItems(pendingItems, forceReLayout = true)
            ensureAnimating()
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (nodes.isNotEmpty() || popEffects.isNotEmpty() || isScanning) {
            ensureAnimating()
        }
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        removeCallbacks(longPressRunnable)
        animRunning = false
    }

    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        if (visibility == VISIBLE) {
            if (nodes.isNotEmpty() || popEffects.isNotEmpty() || isScanning) {
                ensureAnimating()
            }
        } else {
            removeCallbacks(longPressRunnable)
            animRunning = false
        }
    }

    private fun animationsEnabled(): Boolean {
        val scale = runCatching {
            Settings.Global.getFloat(
                context.contentResolver,
                Settings.Global.ANIMATOR_DURATION_SCALE,
                1f
            )
        }.getOrDefault(1f)
        return scale > 0f
    }

    private fun syncNodesWithItems(items: List<BubbleItem>, forceReLayout: Boolean = false) {
        val existingById = nodes.associateBy { it.item.id }
        val next = mutableListOf<Node>()
        val cx = width * 0.5f
        val cy = (height - labelAllowancePx) * 0.5f
        val pad = 18f * density
        val maxOrbitX = (width * 0.5f - minRadiusPx - pad).coerceAtLeast(24f * density)
        val maxOrbitY = ((height - labelAllowancePx) * 0.5f - minRadiusPx - pad).coerceAtLeast(24f * density)

        val reduceMotion = !animationsEnabled()

        items.forEachIndexed { index, item ->
            val radius = BubblePhysics.computeRadius(
                signalStrength = item.signalStrength,
                minRadius = minRadiusPx,
                maxRadius = maxRadiusPx,
                peerCount = items.size
            )
            val (rx, ry) = BubblePhysics.computeRestPosition(
                index = index,
                total = items.size,
                signalStrength = item.signalStrength,
                centerX = cx,
                centerY = cy,
                maxOrbitX = maxOrbitX,
                maxOrbitY = maxOrbitY
            )
            val prev = existingById[item.id]
            if (prev != null) {
                prev.item = item
                prev.body.radius = radius
                prev.body.restX = rx
                prev.body.restY = ry
                if (forceReLayout && !prev.body.isDragged) {
                    prev.body.x = rx
                    prev.body.y = ry
                }
                next.add(prev)
            } else {
                val body = BubblePhysics.Body(
                    id = item.id,
                    x = rx,
                    y = ry,
                    radius = radius,
                    restX = rx,
                    restY = ry
                )
                val node = Node(
                    item = item,
                    body = body,
                    phase = (index * 1.37f) % (2f * PI.toFloat()),
                    scale = if (reduceMotion) 1f else 0.15f,
                    targetScale = 1f
                )
                next.add(node)
            }
        }
        nodes.clear()
        nodes.addAll(next)

        // Ensure no immediate overlap after layout.
        repeat(4) {
            BubblePhysics.resolveCollisions(nodes.map { it.body }, collisionPaddingPx, restitution = 0.2f)
            nodes.forEach { constrainNode(it) }
        }
    }

    private fun constrainNode(node: Node) {
        val edge = 10f * density
        BubblePhysics.constrainToBounds(
            body = node.body,
            minX = edge,
            maxX = width - edge,
            minY = edge,
            maxY = (height - labelAllowancePx).coerceAtLeast(minRadiusPx * 2f),
            bounce = 0.48f
        )
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        val now = SystemClock.uptimeMillis()
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                val hit = findBubbleAt(event.x, event.y) ?: return false
                activeNode = hit
                isDragging = false
                downX = event.x
                downY = event.y
                lastMoveX = event.x
                lastMoveY = event.y
                lastMoveMs = now
                dragOffsetX = hit.body.x - event.x
                dragOffsetY = hit.body.y - event.y
                estVx = 0f
                estVy = 0f
                hit.targetScale = 0.94f
                postDelayed(longPressRunnable, longPressTimeoutMs)
                ensureAnimating()
                return true
            }

            MotionEvent.ACTION_MOVE -> {
                val node = activeNode ?: return false
                val distFromDown = hypot(event.x - downX, event.y - downY)
                if (!isDragging) {
                    if (distFromDown > touchSlop) {
                        // Let the parent ScrollView handle normal vertical scroll swipes.
                        removeCallbacks(longPressRunnable)
                        node.targetScale = 1f
                        activeNode = null
                        return false
                    }
                    return true
                }

                val dt = ((now - lastMoveMs).coerceAtLeast(1L)) / 1000f
                val targetX = event.x + dragOffsetX
                val targetY = event.y + dragOffsetY
                val rawVx = (event.x - lastMoveX) / dt
                val rawVy = (event.y - lastMoveY) / dt
                estVx = estVx * 0.45f + rawVx * 0.55f
                estVy = estVy * 0.45f + rawVy * 0.55f

                node.body.x = targetX
                node.body.y = targetY
                node.body.vx = estVx.coerceIn(-1100f, 1100f)
                node.body.vy = estVy.coerceIn(-1100f, 1100f)
                constrainNode(node)

                // Immediately bump neighboring bubbles so dragging feels physical and responsive.
                val impacted = BubblePhysics.resolveCollisions(
                    nodes.map { it.body },
                    collisionPaddingPx,
                    restitution = 0.78f,
                    hapticSpeedThreshold = 35f
                )
                if (impacted) triggerBumpHaptic(now)
                nodes.forEach { if (!it.body.isDragged) constrainNode(it) }

                lastMoveX = event.x
                lastMoveY = event.y
                lastMoveMs = now
                invalidate()
                return true
            }

            MotionEvent.ACTION_UP -> {
                removeCallbacks(longPressRunnable)
                val node = activeNode ?: return false
                activeNode = null
                parent?.requestDisallowInterceptTouchEvent(false)

                if (isDragging) {
                    isDragging = false
                    node.body.isDragged = false
                    node.body.vx = estVx.coerceIn(-750f, 750f)
                    node.body.vy = estVy.coerceIn(-750f, 750f)
                    node.targetScale = 1f
                    ensureAnimating()
                    return true
                }

                // Short tap -> pop animation & navigate!
                node.targetScale = 1f
                performClick()
                triggerPop(node)
                return true
            }

            MotionEvent.ACTION_CANCEL -> {
                removeCallbacks(longPressRunnable)
                activeNode?.let {
                    it.body.isDragged = false
                    it.targetScale = 1f
                }
                activeNode = null
                isDragging = false
                parent?.requestDisallowInterceptTouchEvent(false)
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }

    private fun findBubbleAt(x: Float, y: Float): Node? {
        val hitPad = 10f * density
        for (i in nodes.size - 1 downTo 0) {
            val node = nodes[i]
            val r = node.body.radius * node.scale + hitPad
            if (hypot(x - node.body.x, y - node.body.y) <= r) {
                return node
            }
        }
        return null
    }

    private fun triggerBumpHaptic(now: Long) {
        if (now - lastHapticMs < 115L) return
        lastHapticMs = now
        val constant = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            HapticFeedbackConstants.KEYBOARD_TAP
        } else {
            HapticFeedbackConstants.CLOCK_TICK
        }
        performHapticFeedback(constant)
    }

    private fun triggerPop(node: Node) {
        val hapticConst = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            HapticFeedbackConstants.CONFIRM
        } else {
            HapticFeedbackConstants.VIRTUAL_KEY
        }
        performHapticFeedback(hapticConst)

        if (!animationsEnabled()) {
            onBubblePopped?.invoke(node.item)
            return
        }

        val effect = PopEffect(
            x = node.body.x,
            y = node.body.y,
            radius = node.body.radius,
            color = bubbleTint(node.item),
            item = node.item,
            startMs = SystemClock.uptimeMillis(),
            durationMs = popDurationMs
        )
        popEffects.add(effect)
        // Briefly hide popped bubble while burst plays (re-appears gracefully if peer stays in list).
        node.scale = 0.01f
        node.targetScale = 1f
        ensureAnimating()
    }

    private fun ensureAnimating() {
        if (!animRunning && isAttachedToWindow) {
            animRunning = true
            lastFrameMs = SystemClock.uptimeMillis()
            postOnAnimation(frameRunnable)
        }
    }

    private val frameRunnable = object : Runnable {
        override fun run() {
            if (!isAttachedToWindow) {
                animRunning = false
                return
            }
            val now = SystemClock.uptimeMillis()
            val dt = ((now - lastFrameMs).coerceIn(1L, 32L)) / 1000f
            lastFrameMs = now

            stepSimulation(dt, now)
            invalidate()

            val needsMoreFrames = nodes.isNotEmpty() || popEffects.isNotEmpty() || isScanning
            if (needsMoreFrames) {
                postOnAnimation(this)
            } else {
                animRunning = false
            }
        }
    }

    private fun stepSimulation(dt: Float, now: Long) {
        val reduceMotion = !animationsEnabled()
        val timeSec = now / 1000f

        for (node in nodes) {
            // Smooth scale spring (entry pop-in, drag swell, tap press).
            node.scale += (node.targetScale - node.scale) * min(1f, dt * 11f)

            if (node.body.isDragged) continue

            val bobX = if (reduceMotion) 0f else sin(timeSec * 0.9f + node.phase) * 7f * density
            val bobY = if (reduceMotion) 0f else sin(timeSec * 1.15f + node.phase * 1.7f) * 6f * density
            val tx = node.body.restX + bobX
            val ty = node.body.restY + bobY

            // Soft spring back toward home orbit + calm damping so bubbles float gently.
            val springK = 3.2f
            val damping = 0.90f
            node.body.vx = (node.body.vx + (tx - node.body.x) * springK * dt) * damping
            node.body.vy = (node.body.vy + (ty - node.body.y) * springK * dt) * damping

            node.body.x += node.body.vx * dt
            node.body.y += node.body.vy * dt
            constrainNode(node)
        }

        val impacted = BubblePhysics.resolveCollisions(
            nodes.map { it.body },
            collisionPaddingPx,
            restitution = 0.7f,
            hapticSpeedThreshold = 55f
        )
        if (impacted && isDragging) triggerBumpHaptic(now)
        nodes.forEach { if (!it.body.isDragged) constrainNode(it) }

        // Advance pop bursts and fire callback once burst completes.
        val iter = popEffects.iterator()
        while (iter.hasNext()) {
            val effect = iter.next()
            val progress = ((now - effect.startMs).toFloat() / effect.durationMs).coerceIn(0f, 1f)
            if (progress >= 1f) {
                if (!effect.fired) {
                    effect.fired = true
                    onBubblePopped?.invoke(effect.item)
                }
                iter.remove()
            }
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        // Soft rounded backdrop
        val corner = 24f * density
        bgRect.set(0f, 0f, w, h)
        canvas.drawRoundRect(bgRect, corner, corner, bgPaint)

        // Subtle calm concentric rings
        val cx = w * 0.5f
        val cy = (h - labelAllowancePx * 0.5f) * 0.5f
        val maxR = min(w, h) * 0.44f
        val now = SystemClock.uptimeMillis()
        if (isScanning && animationsEnabled()) {
            val wave = (now % 2400L) / 2400f
            val r = maxR * (0.28f + wave * 0.85f)
            radarPaint.alpha = ((1f - wave) * 58).toInt().coerceIn(0, 58)
            canvas.drawCircle(cx, cy, r, radarPaint)
        }
        radarPaint.alpha = 20
        canvas.drawCircle(cx, cy, maxR * 0.55f, radarPaint)
        radarPaint.alpha = 14
        canvas.drawCircle(cx, cy, maxR * 0.92f, radarPaint)

        // Draw non-dragged bubbles first so the held bubble always floats on top.
        for (node in nodes) {
            if (!node.body.isDragged) drawBubble(canvas, node)
        }
        nodes.firstOrNull { it.body.isDragged }?.let { drawBubble(canvas, it) }

        // Draw active pop rings & radial droplets.
        for (effect in popEffects) {
            drawPopEffect(canvas, effect, now)
        }
    }

    private fun drawBubble(canvas: Canvas, node: Node) {
        val x = node.body.x
        val y = node.body.y
        val r = (node.body.radius * node.scale).coerceAtLeast(1f)
        if (r < 6f) return

        val tint = bubbleTint(node.item)

        // Soft shadow
        shadowPaint.alpha = if (node.body.isDragged) 62 else 34
        canvas.drawCircle(x, y + (if (node.body.isDragged) 9f else 5f) * density, r * 0.98f, shadowPaint)

        // Pulsing red halo for active SOS sender (never interactive controls inside moving bubbles)
        if (node.item.isSos) {
            val pulse = if (animationsEnabled()) (SystemClock.uptimeMillis() % 1100L) / 1100f else 0.35f
            haloPaint.color = dangerColor
            haloPaint.alpha = ((1f - pulse) * 210).toInt().coerceIn(40, 210)
            canvas.drawCircle(x, y, r + (4f + pulse * 14f) * density, haloPaint)
        } else if (node.item.isSaved && !node.body.isDragged) {
            // Warm gold halo for saved family/contacts
            haloPaint.color = goldColor
            haloPaint.alpha = 185
            canvas.drawCircle(x, y, r + 4f * density, haloPaint)
        }

        // Halo while held/dragging
        if (node.body.isDragged) {
            haloPaint.color = tint
            haloPaint.alpha = 105
            canvas.drawCircle(x, y, r + 6f * density, haloPaint)
        }

        // Translucent radial gradient sphere
        val lighter = blendWithWhite(tint, 0.42f)
        val deeper = blendWithBlack(tint, 0.18f)
        bubbleFillPaint.shader = RadialGradient(
            x - r * 0.3f,
            y - r * 0.32f,
            r * 1.25f,
            intArrayOf(lighter, tint, deeper),
            floatArrayOf(0f, 0.58f, 1f),
            Shader.TileMode.CLAMP
        )
        canvas.drawCircle(x, y, r, bubbleFillPaint)

        // Glass rim
        canvas.drawCircle(x, y, r - density, rimPaint)

        // Top-left glossy highlight arc
        val inset = r * 0.22f
        arcRect.set(x - r + inset, y - r + inset, x + r - inset, y + r - inset)
        canvas.drawArc(arcRect, 205f, 52f, false, highlightPaint)

        // Crisp initial + short name inside bubble
        initialPaint.textSize = (r * 0.48f).coerceIn(16f * density, 28f * density)
        val initialY = y - r * 0.06f
        canvas.drawText(node.item.initial, x, initialY, initialPaint)

        val shortName = if (node.item.title.length > 10) {
            node.item.title.take(9) + "…"
        } else {
            node.item.title
        }
        titlePaint.textSize = (r * 0.24f).coerceIn(10.5f * density, 13.5f * density)
        canvas.drawText(shortName, x, y + r * 0.38f, titlePaint)

        // Subtle distance pill below bubble (never clipped by circle edge)
        if (node.scale > 0.72f && node.item.subtitle.isNotBlank()) {
            val textW = subtitlePaint.measureText(node.item.subtitle)
            val pillW = textW + 14f * density
            val pillH = 18f * density
            val pillTop = y + r + 5f * density
            pillRect.set(x - pillW * 0.5f, pillTop, x + pillW * 0.5f, pillTop + pillH)
            canvas.drawRoundRect(pillRect, pillH * 0.5f, pillH * 0.5f, subtitleBgPaint)
            val textY = pillTop + pillH * 0.5f - (subtitlePaint.descent() + subtitlePaint.ascent()) * 0.5f
            canvas.drawText(node.item.subtitle, x, textY, subtitlePaint)
        }
    }

    private fun drawPopEffect(canvas: Canvas, effect: PopEffect, now: Long) {
        val t = ((now - effect.startMs).toFloat() / effect.durationMs).coerceIn(0f, 1f)
        val eased = 1f - (1f - t) * (1f - t)

        // Expanding shockwave ring
        val ringR = effect.radius * (0.95f + eased * 1.05f)
        popRingPaint.color = effect.color
        popRingPaint.alpha = ((1f - t) * 230).toInt().coerceIn(0, 230)
        popRingPaint.strokeWidth = (4.5f * (1f - t * 0.65f)) * density
        canvas.drawCircle(effect.x, effect.y, ringR, popRingPaint)

        // 10 radial mini droplets bursting outward
        dropletPaint.color = blendWithWhite(effect.color, 0.3f)
        dropletPaint.alpha = ((1f - t) * 245).toInt().coerceIn(0, 245)
        val count = 10
        for (i in 0 until count) {
            val (dx, dy) = BubblePhysics.dropletDirection(i, count)
            val dist = effect.radius * (0.75f + eased * 1.25f)
            val px = effect.x + dx * dist
            val py = effect.y + dy * dist
            val dr = (if (i % 2 == 0) 5.5f else 3.5f) * density * (1f - t * 0.6f)
            canvas.drawCircle(px, py, dr.coerceAtLeast(1f), dropletPaint)
        }
    }

    private fun bubbleTint(item: BubbleItem): Int = when {
        item.isSos -> dangerColor
        item.isHighlighted -> successColor
        item.isDemo -> accentColor
        item.signalStrength >= 0.72f -> successColor
        else -> primaryColor
    }

    private fun blendWithWhite(color: Int, factor: Float): Int {
        val r = (Color.red(color) + (255 - Color.red(color)) * factor).toInt().coerceIn(0, 255)
        val g = (Color.green(color) + (255 - Color.green(color)) * factor).toInt().coerceIn(0, 255)
        val b = (Color.blue(color) + (255 - Color.blue(color)) * factor).toInt().coerceIn(0, 255)
        return Color.rgb(r, g, b)
    }

    private fun blendWithBlack(color: Int, factor: Float): Int {
        val r = (Color.red(color) * (1f - factor)).toInt().coerceIn(0, 255)
        val g = (Color.green(color) * (1f - factor)).toInt().coerceIn(0, 255)
        val b = (Color.blue(color) * (1f - factor)).toInt().coerceIn(0, 255)
        return Color.rgb(r, g, b)
    }
}
