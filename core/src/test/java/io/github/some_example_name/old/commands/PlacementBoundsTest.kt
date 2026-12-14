package io.github.some_example_name.old.commands

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PlacementBoundsTest {
    @Test fun recordedTapsAndMapEdges() {
        assertTrue(insidePlacementBounds(40f, 82f, 128, 128))
        assertFalse(insidePlacementBounds(73.76f, -0.96f, 128, 128))
        assertFalse(insidePlacementBounds(-13.44f, -43.52f, 128, 128))
        assertFalse(insidePlacementBounds(0f, 10f, 128, 64))
        assertFalse(insidePlacementBounds(10f, 64f, 128, 64))
    }
}
