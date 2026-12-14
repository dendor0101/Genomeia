package io.github.some_example_name.physics

import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.hypot

/** 7f942a5c. После удаления центра креста остались четыре связанные клетки и еда между ними. */
class TrappedFoodTest {
    @Test fun trappedFoodCannotDriveRestingCells() {
        val world = PhysicsWorld(RustScenes.STRICT, scale = RustScenes.SCALE)
        world.state.quiet = true
        world.state.contactsOn = true
        world.sleepOn = false
        val r = RustScenes.R
        val a = r * 1.2f
        val empty = IntArray(0)
        val body = world.addBody(BodyDefinition(
            floatArrayOf(1f - a, 1f, 1f + a, 1f), floatArrayOf(1f, 1f + a, 1f, 1f - a),
            FloatArray(4) { r }, BooleanArray(4), BooleanArray(4),
            intArrayOf(0, 1, 2, 3), intArrayOf(1, 2, 3, 0),
            empty, empty, empty, FloatArray(0), emptyArray(), emptyArray(), 1f
        ))
        val first = world.bodyFirst(body)
        val food = world.freeParticle(world.addFree(1f, 1f, 0.6f * r, drag = 0.03f / (MEDIUM_DRAG * DT)))
        var drift = 0f
        var gap = 0f
        repeat(600) {
            world.step()
            val s = world.state
            var x = 0f
            var y = 0f
            for (i in first until first + 4) { x += s.px[i]; y += s.py[i] }
            x *= 0.25f
            y *= 0.25f
            drift = maxOf(drift, hypot(x - 1f, y - 1f) / r)
            gap = maxOf(gap, hypot(s.px[food] - x, s.py[food] - y) / r)
        }
        assertTrue("еда вышла из центра на $gap радиусов", gap < 0.4f)
        assertTrue("дрейф на $drift радиусов", drift < 0.1f)
    }
}
