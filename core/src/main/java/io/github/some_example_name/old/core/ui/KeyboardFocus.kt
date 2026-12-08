package io.github.some_example_name.old.core.ui

import com.badlogic.gdx.InputMultiplexer
import com.badlogic.gdx.InputProcessor
import com.badlogic.gdx.scenes.scene2d.Stage
import com.badlogic.gdx.scenes.scene2d.ui.TextField
import com.kotcrab.vis.ui.widget.VisTextField
import io.github.some_example_name.old.bug.BugOverlay

/**
 * Печатает ли сейчас игрок.
 *
 * Горячие клавиши экранов опрашивают клавиатуру напрямую (Gdx.input.isKeyPressed), мимо
 * событий scene2d, — поэтому текстовое поле их не «съедает»: набор описания бага нажимал
 * игровые клавиши. «в» в русской раскладке — это клавиша D, «н» — Y, пробел — клавиша контроллера. Экраны
 * пропускают опрос, пока здесь true.
 */
object KeyboardFocus {
    fun isTyping(stage: Stage?): Boolean =
        BugOverlay.isDialogOpen || stage?.keyboardFocus is TextField || stage?.keyboardFocus is VisTextField

    /**
     * Стоит ли фокус на текстовом поле в какой-нибудь сцене цепочки ввода [processor]. Веб по этому
     * решает, отдать ли клавиатуру браузера скрытому полю ввода (WebTextInput): иначе на телефоне
     * экранная клавиатура не открывается вовсе, а во фрейме itch.io нажатия уходили мимо игры.
     */
    fun textFieldFocused(processor: InputProcessor?): Boolean = when (processor) {
        is Stage -> processor.keyboardFocus.let { it is TextField || it is VisTextField }
        is InputMultiplexer -> {
            val list = processor.processors
            (0 until list.size).any { textFieldFocused(list[it]) }
        }
        else -> false
    }
}
