package io.github.some_example_name.old.systems.genomics

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class SignalProductTest {
    @Test
    fun zeroAfterOverflow() {
        val overflow = multiplySignals(1.6127797e19f, 2.3147798e19f)
        assertTrue(overflow.isInfinite())
        assertEquals(0f, multiplySignals(overflow, 0f))
        assertEquals(0f, multiplySignals(-0f, -overflow))
        assertEquals(-0f, multiplySignals(-2f, 0f))
        assertEquals(-6f, multiplySignals(2f, -3f))
        assertTrue(multiplySignals(Float.NaN, 0f).isNaN())
    }
}
