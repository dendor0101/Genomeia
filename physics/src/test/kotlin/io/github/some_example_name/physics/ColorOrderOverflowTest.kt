package io.github.some_example_name.physics

import org.junit.Test
import org.junit.Assert.assertEquals
import org.junit.Assert.assertArrayEquals

class ColorOrderOverflowTest {
    @Test
    fun denseFlapsKeepStableTailAndClearMask() {
        val src = IntArray(68) { if (it == 64) -1 else it }
        val dst = IntArray(68) { -1 }
        val mask = LongArray(2)
        val n = colorOrder(src, 0, 68, dst, 0, mask) { id, parts ->
            parts[0] = if (id == 66) 1 else 0
            1
        }
        assertEquals(67, n)
        assertArrayEquals(intArrayOf(0, 66, 1) + IntArray(62) { it + 2 } + intArrayOf(65, 67, -1), dst)
        assertArrayEquals(LongArray(2), mask)
    }
}
