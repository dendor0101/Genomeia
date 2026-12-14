package io.github.some_example_name.old.systems.simulation

import kotlin.test.Test
import kotlin.test.assertEquals

class DesktopWorkersTest {
    @Test fun shortStagesOnlyForSmallScenes() {
        assertEquals(true, ThreadManager.useSerialCellStages(1, 765))
        assertEquals(true, ThreadManager.useSerialCellStages(16, 1024))
        assertEquals(false, ThreadManager.useSerialCellStages(17, 1024))
        assertEquals(false, ThreadManager.useSerialCellStages(1, 1025))
        assertEquals(false, ThreadManager.useSerialCellStages(17820, 19352))
    }

    @Test fun leavesRoomForRenderingWithoutExceedingLimit() {
        assertEquals(listOf(1, 1, 2, 3, 5, 6, 7, 8, 8, 8),
            listOf(1, 2, 3, 4, 6, 7, 8, 12, 16, 32).map { ThreadManager.desktopWorkers(it, 8) })
        assertEquals(2, ThreadManager.desktopWorkers(16, 2))
    }
}
