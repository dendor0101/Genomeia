package io.github.some_example_name.physics

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

class SnapshotInputTest {
    @Test fun sectionUsesOriginalArrayAndRejectsInvalidSizesWithoutAdvancing() {
        val data = byteArrayOf(1, 2, 3, 4)
        val input = SnapshotInput(data)
        input.read()
        for (n in listOf(-1, 0, 4)) {
            org.junit.Assert.assertThrows(IllegalArgumentException::class.java) {
                input.consumeSection { _, _ -> n }
            }
            assertEquals(3, input.available())
        }
        input.consumeSection { bytes, offset ->
            org.junit.Assert.assertSame(data, bytes)
            assertEquals(1, offset)
            2
        }
        assertEquals(4, input.read())
    }

    @Test fun capturesOnlyPhysicsAndLeavesGameFieldsReadable() {
        val data = byteArrayOf(1, 0, 0, 1, 1, 42)
        val input = SnapshotInput(data)
        assertEquals(1, input.read())
        val snapshot = input.readSection { assertEquals(257, it.readInt()) }
        assertArrayEquals(data.copyOfRange(1, 5), snapshot)
        assertEquals(42, input.read())
    }
}
