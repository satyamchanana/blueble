package com.blueble

import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Pure Kotlin 2D physics helpers for [BubbleFieldView] so sizing, placement,
 * and circle-collision impulses stay predictable and unit-testable.
 */
object BubblePhysics {

    data class Body(
        val id: String,
        var x: Float,
        var y: Float,
        var vx: Float = 0f,
        var vy: Float = 0f,
        var radius: Float,
        var restX: Float,
        var restY: Float,
        var isDragged: Boolean = false
    )

    /** Maps BLE RSSI (dBm) into a normalized 0f (far) .. 1f (very close) value. */
    fun rssiToStrength(rssi: Int): Float {
        return ((rssi + 96f) / 48f).coerceIn(0f, 1f)
    }

    /** Computes bubble radius based on signal strength and peer count crowding. */
    fun computeRadius(
        signalStrength: Float,
        minRadius: Float,
        maxRadius: Float,
        peerCount: Int
    ): Float {
        val base = minRadius + (maxRadius - minRadius) * signalStrength.coerceIn(0f, 1f)
        val crowdScale = when {
            peerCount <= 4 -> 1.0f
            peerCount <= 6 -> 0.88f
            else -> 0.78f
        }
        return base * crowdScale
    }

    /**
     * Resolves pairwise overlaps and transfers collision velocity along the normal.
     * Returns true if any collision had meaningful impact velocity (useful for throttled haptics).
     */
    fun resolveCollisions(
        bodies: List<Body>,
        padding: Float,
        restitution: Float = 0.72f,
        hapticSpeedThreshold: Float = 45f
    ): Boolean {
        var impactTriggered = false
        for (i in 0 until bodies.size) {
            val a = bodies[i]
            for (j in i + 1 until bodies.size) {
                val b = bodies[j]
                val dx = b.x - a.x
                val dy = b.y - a.y
                var dist = hypot(dx, dy)
                val minDist = a.radius + b.radius + padding
                if (dist >= minDist) continue

                // Avoid division by zero when two centers coincide.
                val nx: Float
                val ny: Float
                if (dist < 0.001f) {
                    val angle = (i * 2.39996f) + (j * 0.7f)
                    nx = cos(angle)
                    ny = sin(angle)
                    dist = 0.001f
                } else {
                    nx = dx / dist
                    ny = dy / dist
                }

                val overlap = minDist - dist
                when {
                    a.isDragged && !b.isDragged -> {
                        b.x += nx * overlap
                        b.y += ny * overlap
                    }
                    b.isDragged && !a.isDragged -> {
                        a.x -= nx * overlap
                        a.y -= ny * overlap
                    }
                    !a.isDragged && !b.isDragged -> {
                        val half = overlap * 0.5f
                        a.x -= nx * half
                        a.y -= ny * half
                        b.x += nx * half
                        b.y += ny * half
                    }
                }

                val rvx = b.vx - a.vx
                val rvy = b.vy - a.vy
                val velAlongNormal = rvx * nx + rvy * ny
                if (velAlongNormal < 0f) {
                    val impulse = -(1f + restitution) * velAlongNormal
                    when {
                        a.isDragged && !b.isDragged -> {
                            b.vx += nx * impulse * 0.95f
                            b.vy += ny * impulse * 0.95f
                        }
                        b.isDragged && !a.isDragged -> {
                            a.vx -= nx * impulse * 0.95f
                            a.vy -= ny * impulse * 0.95f
                        }
                        !a.isDragged && !b.isDragged -> {
                            val halfImpulse = impulse * 0.5f
                            a.vx -= nx * halfImpulse
                            a.vy -= ny * halfImpulse
                            b.vx += nx * halfImpulse
                            b.vy += ny * halfImpulse
                        }
                    }
                    if (abs(velAlongNormal) >= hapticSpeedThreshold) {
                        impactTriggered = true
                    }
                }
            }
        }
        return impactTriggered
    }

    /** Places a bubble symmetrically around center, closer for stronger signal. */
    fun computeRestPosition(
        index: Int,
        total: Int,
        signalStrength: Float,
        centerX: Float,
        centerY: Float,
        maxOrbitX: Float,
        maxOrbitY: Float
    ): Pair<Float, Float> {
        if (total <= 1) return centerX to centerY
        val baseAngle = -Math.PI.toFloat() / 2f + (2f * Math.PI.toFloat() * index / total)
        val distFactor = (1f - signalStrength.coerceIn(0f, 1f)) * 0.55f + 0.35f
        val rx = maxOrbitX * distFactor
        val ry = maxOrbitY * distFactor
        val x = centerX + cos(baseAngle) * rx
        val y = centerY + sin(baseAngle) * ry
        return x to y
    }

    /** Softly clamps a body inside bounds with gentle bounce. */
    fun constrainToBounds(
        body: Body,
        minX: Float,
        maxX: Float,
        minY: Float,
        maxY: Float,
        bounce: Float = 0.45f
    ) {
        if (body.x - body.radius < minX) {
            body.x = minX + body.radius
            if (body.vx < 0f) body.vx = -body.vx * bounce
        } else if (body.x + body.radius > maxX) {
            body.x = maxX - body.radius
            if (body.vx > 0f) body.vx = -body.vx * bounce
        }
        if (body.y - body.radius < minY) {
            body.y = minY + body.radius
            if (body.vy < 0f) body.vy = -body.vy * bounce
        } else if (body.y + body.radius > maxY) {
            body.y = maxY - body.radius
            if (body.vy > 0f) body.vy = -body.vy * bounce
        }
    }

    /** Finds deterministic radial droplet vectors for bubble pop particles. */
    fun dropletDirection(index: Int, count: Int): Pair<Float, Float> {
        val angle = (2.0 * Math.PI * index / count) + (if (index % 2 == 0) 0.14 else -0.1)
        val mag = if (index % 3 == 0) 1.15f else 0.92f
        val x = cos(angle).toFloat() * mag
        val y = sin(angle).toFloat() * mag
        return x to y
    }

    /** Helper for tests/layout diagnostics. */
    fun distance(ax: Float, ay: Float, bx: Float, by: Float): Float {
        val dx = bx - ax
        val dy = by - ay
        return sqrt(dx * dx + dy * dy)
    }

    /** Returns normalized angle in radians from center to point. */
    fun angleFromCenter(cx: Float, cy: Float, x: Float, y: Float): Float = atan2(y - cy, x - cx)
}
