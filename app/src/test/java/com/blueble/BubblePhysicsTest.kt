package com.blueble

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class BubblePhysicsTest {

    @Test
    fun rssiToStrengthClampsAndScalesMonotonically() {
        assertEquals(0f, BubblePhysics.rssiToStrength(-110), 0.001f)
        assertEquals(1f, BubblePhysics.rssiToStrength(-40), 0.001f)
        assertTrue(BubblePhysics.rssiToStrength(-55) > BubblePhysics.rssiToStrength(-80))
    }

    @Test
    fun computeRadiusGrowsWithSignalAndShrinksWhenCrowded() {
        val strong = BubblePhysics.computeRadius(1f, 38f, 54f, peerCount = 2)
        val weak = BubblePhysics.computeRadius(0f, 38f, 54f, peerCount = 2)
        val crowded = BubblePhysics.computeRadius(1f, 38f, 54f, peerCount = 8)
        assertTrue(strong > weak)
        assertTrue(crowded < strong)
    }

    @Test
    fun draggedBubblePushesNeighborWithoutMovingItself() {
        val dragged = BubblePhysics.Body(
            id = "a", x = 100f, y = 100f, vx = 180f, vy = 0f,
            radius = 40f, restX = 100f, restY = 100f, isDragged = true
        )
        val neighbor = BubblePhysics.Body(
            id = "b", x = 150f, y = 100f, vx = 0f, vy = 0f,
            radius = 40f, restX = 150f, restY = 100f, isDragged = false
        )

        val impacted = BubblePhysics.resolveCollisions(listOf(dragged, neighbor), padding = 10f)

        assertTrue("Collision should trigger haptic impact", impacted)
        assertEquals(100f, dragged.x, 0.01f)
        assertTrue("Neighbor should be pushed right past minDist", neighbor.x >= 190f - 0.01f)
        assertTrue("Neighbor should inherit rightward velocity", neighbor.vx > 0f)
    }

    @Test
    fun boundsConstraintPreventsBubblesLeavingField() {
        val body = BubblePhysics.Body(
            id = "x", x = 5f, y = 290f, vx = -50f, vy = 80f,
            radius = 30f, restX = 100f, restY = 100f
        )
        BubblePhysics.constrainToBounds(body, minX = 10f, maxX = 200f, minY = 10f, maxY = 280f)
        assertEquals(40f, body.x, 0.01f)
        assertEquals(250f, body.y, 0.01f)
        assertTrue(body.vx > 0f)
        assertTrue(body.vy < 0f)
    }

    @Test
    fun strongerSignalPlacesRestPositionCloserToCenter() {
        val near = BubblePhysics.computeRestPosition(0, 4, 0.95f, 200f, 200f, 120f, 100f)
        val far = BubblePhysics.computeRestPosition(0, 4, 0.1f, 200f, 200f, 120f, 100f)
        assertTrue(
            BubblePhysics.distance(200f, 200f, near.first, near.second) <
                BubblePhysics.distance(200f, 200f, far.first, far.second)
        )
    }
}
