package io.github.some_example_name.old.systems.simulation

import kotlin.test.Test
import kotlin.test.assertEquals

class DesktopWorkersTest {
    @Test fun leavesRoomForRenderingWithoutExceedingLimit() {
        assertEquals(listOf(1, 1, 3, 5, 7, 8, 8),
            listOf(1, 2, 4, 6, 8, 12, 16).map { ThreadManager.desktopWorkers(it, 8) })
    }
}
