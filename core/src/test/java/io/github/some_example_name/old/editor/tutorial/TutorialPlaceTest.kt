package io.github.some_example_name.old.editor.tutorial

import io.github.some_example_name.old.commands.PlayerCommand
import io.github.some_example_name.old.commands.ScreenCell
import io.github.some_example_name.old.features.simulation.SimulationIntent
import io.github.some_example_name.old.systems.simulation.ControllerKeys
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Обучение на двух экранах (06.12.2026): шаги редактора, испытание рыбки в мире, возврат в редактор. Между местами
 * переходят не «Далее», а навигация (EditorTutorial.enter из TutorialSession).
 */
class TutorialPlaceTest {

    private fun steps() = listOf(
        TutorialStep("a"),
        TutorialStep("to_world"),
        TutorialStep("w1", listOf(TutorialTask.Actions("t", 1) { it is SimulationIntent.Restart }), place = TutorialPlace.WORLD),
        TutorialStep("w2", place = TutorialPlace.WORLD),
        TutorialStep("back"),
        TutorialStep("end"),
    )

    private fun tutorial() = EditorTutorial(steps()) { error("организм не нужен") }

    @Test
    fun `в мир — только с последнего шага редактора, «Далее» туда нет`() {
        val t = tutorial()
        assertFalse(t.enter(TutorialPlace.WORLD), "с первого шага в мир обучение не идёт")
        t.nextStep()
        assertEquals("to_world", t.step.id)
        assertFalse(t.hasNextButton)
        t.nextStep()
        assertEquals("to_world", t.step.id, "«Далее» в мир не переводит")
        assertTrue(t.enter(TutorialPlace.WORLD))
        assertEquals("w1", t.step.id)
    }

    @Test
    fun `в мире задания по командам мира, в редактор — с любого шага мира`() {
        val t = tutorial()
        t.nextStep()
        t.enter(TutorialPlace.WORLD)
        assertFalse(t.isStepDone)
        t.afterCommand(SimulationIntent.Restart)
        assertTrue(t.isStepDone)
        // Вернулся раньше шага «вернись»: оставшиеся шаги мира пропускаются.
        assertTrue(t.enter(TutorialPlace.EDITOR))
        assertEquals("back", t.step.id)
        assertTrue(t.hasNextButton)
    }

    @Test
    fun `настоящее обучение — рыбка, мир и снова редактор`() {
        val steps = TutorialSteps.all
        val ids = steps.map { it.id }
        val ready = ids.indexOf("ready")
        assertEquals(1, ready, "готовая рыбка — сразу после первого шага")
        assertEquals(TutorialGenome.FISH, steps[ready].genome)
        val world = steps.indices.filter { steps[it].place == TutorialPlace.WORLD }
        assertEquals(
            listOf("world_spawn", "world_keys", "world_more", "world_back", "world_controller", "world_muscles", "world_antiphase"),
            world.map { ids[it] }
        )
        assertEquals("save_test", ids[world.first() - 1])
        assertEquals("camera", ids[ids.indexOf("world_back") + 1])
        // После испытания рыбки — своё из зиготы; после испытаний своего — дальше со своим (геном не задан).
        assertEquals(TutorialGenome.ZYGOTE, steps[ids.indexOf("camera")].genome)
        for (part in listOf("controller", "muscles", "antiphase")) {
            val at = ids.indexOf("world_$part")
            assertEquals("test_$part", ids[at - 1], "в мир $part ведёт шаг испытания")
            assertTrue(TutorialSkill.SAVE in steps[at - 1].unlocks, "на испытании $part можно сохранить")
            val next = steps[at + 1]
            assertEquals(TutorialPlace.EDITOR, next.place)
            assertEquals(null, next.genome, "после $part редактор открывается с испытанным геномом")
            assertTrue(TutorialSkill.SAVE in next.locks, "после $part сохранение снова закрыто до следующего испытания")
        }
    }

    @Test
    fun `посадка — касание пустого места`() {
        fun task(step: String) = TutorialSteps.all.single { it.id == step }.tasks.single() as TutorialTask.Actions
        val spawn = task("world_spawn")
        assertTrue(spawn.match(SimulationIntent.TapWorld(PlayerCommand.Tap(1f, 1f, isLeftButton = true, target = ScreenCell(-1, 0, 0)))))
        assertFalse(spawn.match(SimulationIntent.TapWorld(PlayerCommand.Tap(1f, 1f, isLeftButton = true, target = ScreenCell(5, 0, 0)))), "касание клетки только выделяет её")
        assertFalse(spawn.match(SimulationIntent.TapWorld(PlayerCommand.Tap(1f, 1f, isLeftButton = false, target = ScreenCell(-1, 0, 0)))), "правая кнопка сыплет еду")
        assertEquals(3, task("world_more").target)
    }

    /**
     * «Зажми W на 2-3 секунды» (автор, 06.12.2026): засчитывается отпускание не раньше чем через TutorialSteps.HOLD_W_TICKS
     * тиков после нажатия — по тикам команд из журнала, как и в повторе .bug.
     */
    @Test
    fun `удержание W — по тикам от нажатия до отпускания`() {
        val steps = TutorialSteps.all
        val t = EditorTutorial(listOf(steps.single { it.id == "world_keys" }, TutorialStep("end"))) { error("организм не нужен") }
        val keyW = ControllerKeys.indexOf("W")
        val down = SimulationIntent.SetControllerKey(keyW, pressed = true)
        val up = SimulationIntent.SetControllerKey(keyW, pressed = false)
        val hold = TutorialSteps.HOLD_W_TICKS

        t.afterCommand(down, tick = 100)
        t.afterCommand(up, tick = 100 + hold - 1)
        assertFalse(t.isStepDone, "отпустил раньше")

        t.afterCommand(SimulationIntent.SetControllerKey(ControllerKeys.indexOf("A"), pressed = true), tick = 300)
        t.afterCommand(SimulationIntent.SetControllerKey(ControllerKeys.indexOf("A"), pressed = false), tick = 300 + hold * 2)
        assertFalse(t.isStepDone, "другая клавиша не в счёт")

        // Повторное «нажато» (клавиатура и экранная кнопка разом) не сдвигает начало удержания.
        t.afterCommand(down, tick = 500)
        t.afterCommand(down, tick = 520)
        t.afterCommand(up, tick = 500 + hold)
        assertTrue(t.isStepDone)
    }
}
