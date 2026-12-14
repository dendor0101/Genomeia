package io.github.some_example_name.old.bug

import io.github.some_example_name.old.editor.entities.EditorCell
import io.github.some_example_name.old.editor.undo_redo_commands.DivideCellCommand
import io.github.some_example_name.old.systems.genomics.genome.Action
import io.github.some_example_name.old.systems.genomics.genome.GenomeStage
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame
import kotlin.test.assertTrue

class ReplayDivisionLinksTest {
    private val links = linkedMapOf(47 to "a", 53 to "b", 66 to "c")

    @Test fun newDivisionKeepsNeighbourOrderAcrossUndoAndRedo() {
        fun cell(id: Int) = EditorCell(id, id, -1, -1, 0f, 0f, 1f, 0f, null, false, null, null, null)
        val stages = mutableListOf(GenomeStage())
        val command = DivideCellCommand(cell(66), links.keys.map(::cell), Action(), 80, 1f to 0f, stages, 0)
        repeat(2) {
            assertTrue(command.redo())
            assertEquals(links.keys.toList(), stages.single().cellActions.getValue(66).divide!!.physicalLink.keys.toList())
            assertTrue(command.undo())
        }
    }

    @Test fun newReportsNeverDependOnPlatform() {
        for (platform in listOf("Android", "Desktop", "WebGL")) {
            val manifest = mapOf("platform" to platform, "device.sdk" to "31", DIVISION_ORDER_KEY to "insertion")
            assertSame(links, replayDivisionLinks(links, manifest))
        }
    }

    @Test fun legacy5952160aUsesRecordingDeviceOrder() {
        fun order(sdk: String) = replayDivisionLinks(links, mapOf("platform" to "Android", "device.sdk" to sdk))
        assertEquals(listOf(66, 53, 47), order("31").keys.toList())
        assertEquals(listOf(53, 66, 47), order("36").keys.toList())
        assertEquals(links, order("31"))
    }

    @Test fun legacyWebReversesOnlyCollisions() {
        val colliding = linkedMapOf(5 to 0, 2 to 1, 1 to 2)
        assertEquals(listOf(1, 5, 2), replayDivisionLinks(colliding, mapOf("platform" to "WebGL")).keys.toList())
        assertEquals(listOf(5, 1, 2), replayDivisionLinks(colliding, mapOf("platform" to "Desktop")).keys.toList())
    }
}
