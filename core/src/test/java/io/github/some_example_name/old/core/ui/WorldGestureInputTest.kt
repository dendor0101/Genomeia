package io.github.some_example_name.old.core.ui

import com.badlogic.gdx.InputAdapter
import kotlin.test.Test
import kotlin.test.assertEquals

class WorldGestureInputTest {
    private val events = mutableListOf<String>()
    private val ui = object : InputAdapter() {
        override fun touchDown(x: Int, y: Int, pointer: Int, button: Int) = x < 0
    }
    private val world = object : InputAdapter() {
        override fun touchDown(x: Int, y: Int, pointer: Int, button: Int) = events.add("down$pointer")
        override fun touchDragged(x: Int, y: Int, pointer: Int) = events.add("drag$pointer")
        override fun touchUp(x: Int, y: Int, pointer: Int, button: Int) = events.add("up$pointer")
        override fun touchCancelled(x: Int, y: Int, pointer: Int, button: Int) = events.add("cancel$pointer")
    }
    private val input = WorldGestureInput(ui, world)

    @Test fun releasedPointerCannotPanAgainWithoutDown() {
        input.touchDown(1, 1, 0, 0)
        input.touchDragged(3, 1, 0)
        input.touchUp(3, 1, 0, 0)
        repeat(290) { input.touchDragged(4 + it, 1, 0) }
        assertEquals(3, events.size)
        assertEquals(listOf("down0", "drag0", "up0"), events)
    }

    @Test fun startingOnUiDoesNotDragWorld() {
        input.touchDown(-1, 0, 0, 0)
        input.touchDragged(5, 0, 0)
        input.touchUp(5, 0, 0, 0)
        assertEquals(emptyList(), events)
    }

    @Test fun cancellingSecondFingerKeepsFirstFinger() {
        input.touchDown(0, 1, 0, 0)
        input.touchDown(5, 1, 1, 0)
        input.touchCancelled(5, 1, 1, 0)
        input.touchDragged(9, 1, 1)
        input.touchDragged(3, 1, 0)
        input.touchUp(3, 1, 0, 0)
        assertEquals(listOf("down0", "down1", "cancel1", "drag0", "up0"), events)
    }
}
