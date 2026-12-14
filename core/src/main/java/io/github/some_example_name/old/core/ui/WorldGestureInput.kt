package io.github.some_example_name.old.core.ui

import com.badlogic.gdx.InputProcessor

/**
 * После StopDrag в ef1a5bb3 пришли ещё 290 MoveCamera без нового захвата. GestureDetector
 * начинает pan даже по одиночному touchDragged. Например, начало мог забрать интерфейс,
 * а движение уже нет. Пропускаем в мир только продолжение начатого там жеста.
 */
internal class WorldGestureInput(
    private val ui: InputProcessor,
    private val world: InputProcessor
) : InputProcessor by ui {
    // GestureDetector поддерживает два пальца. Второй не сбрасывает первый при щипке.
    private val active = BooleanArray(2)

    override fun touchDown(x: Int, y: Int, pointer: Int, button: Int): Boolean {
        val handled = ui.touchDown(x, y, pointer, button)
        if (pointer !in active.indices) return handled
        active[pointer] = !handled
        return handled || world.touchDown(x, y, pointer, button)
    }

    override fun touchDragged(x: Int, y: Int, pointer: Int): Boolean =
        ui.touchDragged(x, y, pointer) ||
            (pointer in active.indices && active[pointer] && world.touchDragged(x, y, pointer))

    override fun touchUp(x: Int, y: Int, pointer: Int, button: Int): Boolean {
        val handled = ui.touchUp(x, y, pointer, button)
        if (!release(pointer)) return handled
        if (handled) {
            world.touchCancelled(x, y, pointer, button)
            return true
        }
        return world.touchUp(x, y, pointer, button)
    }

    override fun touchCancelled(x: Int, y: Int, pointer: Int, button: Int): Boolean {
        val handled = ui.touchCancelled(x, y, pointer, button)
        if (!release(pointer)) return handled
        return world.touchCancelled(x, y, pointer, button) || handled
    }

    private fun release(pointer: Int): Boolean {
        if (pointer !in active.indices || !active[pointer]) return false
        active[pointer] = false
        return true
    }
}
