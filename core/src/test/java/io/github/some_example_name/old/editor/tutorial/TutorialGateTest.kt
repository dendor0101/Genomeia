package io.github.some_example_name.old.editor.tutorial

import io.github.some_example_name.old.editor.system.logic.CtrlZ
import io.github.some_example_name.old.editor.system.logic.NextTickButtonTap
import io.github.some_example_name.old.editor.system.logic.PanScreen
import io.github.some_example_name.old.editor.system.logic.SaveGenome
import io.github.some_example_name.old.editor.system.logic.SetNeuralLinking
import io.github.some_example_name.old.editor.system.logic.SetRepeatLastAction
import io.github.some_example_name.old.editor.system.logic.TapScreen
import io.github.some_example_name.old.editor.system.logic.TouchDown
import io.github.some_example_name.old.editor.system.logic.TutorialNextStep
import io.github.some_example_name.old.editor.system.logic.ZoomCamera
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Запрет непоказанного в обучении (TutorialGate.kt): умения открываются шагами по порядку, на последнем шаге
 * доступно всё, а команда без открытого умения редактором не выполняется. Без Gdx и контейнера редактора.
 */
class TutorialGateTest {

    private fun tutorial(steps: List<TutorialStep>) = EditorTutorial(steps) { error("организм не нужен") }

    /** Шаг без заданий — «Далее» доступна сразу. */
    private fun step(id: String, vararg unlocks: TutorialSkill) = TutorialStep(id, unlocks = unlocks.toSet())

    private val leftTap = TapScreen(0f, 0f, isLeft = true, isCtrl = false)
    private val rightTap = TapScreen(0f, 0f, isLeft = false, isCtrl = false)
    private val ctrlTap = TapScreen(0f, 0f, isLeft = true, isCtrl = true)
    private val pan = PanScreen(0f, 0f, 1f, 1f)

    @Test
    fun `умения открываются шагами по порядку, на последнем — все`() {
        val t = tutorial(listOf(step("a"), step("b", TutorialSkill.CAMERA), step("c", TutorialSkill.TIMELINE), step("end")))
        assertFalse(t.allows(TutorialSkill.CAMERA))
        t.nextStep()
        assertTrue(t.allows(TutorialSkill.CAMERA))
        assertFalse(t.allows(TutorialSkill.TIMELINE))
        t.nextStep()
        assertTrue(t.allows(TutorialSkill.CAMERA), "открытое раньше остаётся открытым")
        assertTrue(t.allows(TutorialSkill.TIMELINE))
        assertFalse(t.allows(TutorialSkill.OPTIONS))
        t.nextStep()
        assertTrue(t.isLastStep)
        TutorialSkill.entries.forEach { assertTrue(t.allows(it), "на последнем шаге $it доступно") }
    }

    @Test
    fun `команды без открытого умения отбрасываются, служебные — никогда`() {
        val t = tutorial(listOf(step("a"), step("end")))
        assertTrue(t.blocks(pan, grabbingCell = false))
        assertTrue(t.blocks(ZoomCamera(1f, 0f, 0f), grabbingCell = false))
        assertTrue(t.blocks(NextTickButtonTap, grabbingCell = false))
        assertTrue(t.blocks(leftTap, grabbingCell = false))
        assertTrue(t.blocks(rightTap, grabbingCell = false))
        assertTrue(t.blocks(ctrlTap, grabbingCell = false))
        assertTrue(t.blocks(CtrlZ, grabbingCell = false))
        assertTrue(t.blocks(SaveGenome("g"), grabbingCell = false))
        assertTrue(t.blocks(SetNeuralLinking(true), grabbingCell = false))
        assertTrue(t.blocks(SetRepeatLastAction(true), grabbingCell = false))
        // Выключить режим, коснуться поля и перейти дальше можно всегда.
        assertFalse(t.blocks(SetNeuralLinking(false), grabbingCell = false))
        assertFalse(t.blocks(SetRepeatLastAction(false), grabbingCell = false))
        assertFalse(t.blocks(TouchDown(0f, 0f), grabbingCell = false))
        assertFalse(t.blocks(TutorialNextStep, grabbingCell = false))
    }

    @Test
    fun `«посмотри результат» засчитывается только после остальных заданий шага`() {
        val t = tutorial(listOf(
            TutorialStep("s", listOf(
                TutorialTask.Actions("edit", 1) { it == CtrlZ },
                TutorialTask.Actions("see_result", 1, afterOthers = true) { it == NextTickButtonTap },
            )),
            step("end"),
        ))
        fun send(c: io.github.some_example_name.old.editor.system.logic.UiEditorCommands) { t.beforeCommand(c); t.afterCommand(c) }
        send(NextTickButtonTap) // раньше правки — не в счёт
        assertEquals(0, t.progress(1))
        send(CtrlZ)
        assertFalse(t.isStepDone)
        send(NextTickButtonTap)
        assertTrue(t.isStepDone)
    }

    @Test
    fun `сдвиг — камера или перемещение клетки, по тому, что схвачено`() {
        val t = tutorial(listOf(step("camera", TutorialSkill.CAMERA), step("end")))
        assertFalse(t.blocks(pan, grabbingCell = false))
        assertTrue(t.blocks(pan, grabbingCell = true), "клетку тащить ещё нельзя")
    }

    @Test
    fun `настоящее обучение открывает умения на своих шагах`() {
        val steps = TutorialSteps.all
        fun unlockStep(skill: TutorialSkill) = steps.indexOfFirst { skill in it.unlocks }
        val index = steps.withIndex().associate { (i, s) -> s.id to i }
        assertEquals(index["camera"], unlockStep(TutorialSkill.CAMERA))
        // Шкалу времени учат на готовой рыбке (06.12.2026), до камеры.
        assertEquals(index["slider"], unlockStep(TutorialSkill.TIMELINE))
        assertEquals(index["first_divide"], unlockStep(TutorialSkill.DIVIDE))
        assertEquals(index["repeat"], unlockStep(TutorialSkill.REPEAT))
        assertEquals(index["move"], unlockStep(TutorialSkill.MOVE))
        assertEquals(index["undo"], unlockStep(TutorialSkill.UNDO))
        assertEquals(index["mutate"], unlockStep(TutorialSkill.MUTATE))
        assertEquals(index["color"], unlockStep(TutorialSkill.CELL_COLOR))
        assertEquals(index["remove"], unlockStep(TutorialSkill.CHANGE_REMOVE))
        assertEquals(index["neural_links"], unlockStep(TutorialSkill.NEURAL_LINKS))
        assertEquals(index["link_color"], unlockStep(TutorialSkill.LINK_COLOR))
        // «Сохранить» — на испытании рыбки, потом закрыто до «Франкенштейна»: иначе «Сохранить и протестировать»
        // увело бы недоделанный организм в мир.
        assertEquals(index["save_test"], unlockStep(TutorialSkill.SAVE))
        assertEquals(index["camera"], steps.indexOfFirst { TutorialSkill.SAVE in it.locks })
        assertTrue(TutorialSkill.SAVE in steps[index.getValue("frankenstein")].unlocks)
        val tutorial = EditorTutorial(steps) { error("организм не нужен") }
        assertTrue(tutorial.allows(TutorialSkill.SAVE).not())
        // Каждое умение, кроме окна «Опции», открывает какой-то шаг до последнего: иначе задание шага не выполнить.
        TutorialSkill.entries.filter { it != TutorialSkill.OPTIONS }.forEach {
            val at = unlockStep(it)
            assertTrue(at in 0 until steps.lastIndex, "$it открывается шагом обучения")
        }
    }
}
