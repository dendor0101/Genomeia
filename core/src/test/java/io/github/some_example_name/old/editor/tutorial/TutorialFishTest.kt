package io.github.some_example_name.old.editor.tutorial

import io.github.some_example_name.old.cells.ControllerData
import io.github.some_example_name.old.systems.genomics.genome.decodeGenome
import io.github.some_example_name.old.systems.genomics.genome.encodeGenome
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Готовая рыбка обучения (TutorialFish): состав, который обещает текст шага, рост, который геном может выполнить, и
 * нейросвязи. Выращивание в мире редактора здесь не проверить (нужен Gdx) — его смотрят глазами на шаге «ready».
 */
class TutorialFishTest {

    private val genome = TutorialFish.genome("fish") { null }
    private val divides = genome.stageInstruction.flatMapIndexed { stage, s ->
        s.cellActions.mapNotNull { (parent, action) -> action.divide?.let { Triple(stage, parent, it) } }
    }

    @Test
    fun `состав - клетки обучения, четыре мышцы, три хвоста, хамелеон, контроллер, жир`() {
        val types = TutorialFish.cellTypes.groupingBy { it }.eachCount()
        assertEquals(4, types[TutorialSteps.MUSCLE])
        assertEquals(3, types[TutorialSteps.TAIL])
        assertEquals(1, types[TutorialSteps.CHAMELEON])
        assertEquals(1, types[TutorialSteps.CONTROLLER])
        assertEquals(2, types[TutorialSteps.FAT])
        assertEquals(3, types[TutorialSteps.NEURON])
        val allowed = TutorialSteps.CELL_TYPES + TutorialSteps.ZYGOTE
        assertTrue(types.keys.all { it in allowed }, "только клетки обучения: ${types.keys}")
    }

    @Test
    fun `каждая клетка рождается один раз от уже выросшего родителя и связана с ним`() {
        val n = TutorialFish.cellTypes.size
        val bornAt = IntArray(n) { -1 }.also { it[0] = -2 }
        for ((stage, parent, action) in divides) {
            assertTrue(bornAt[action.id] == -1, "клетка ${action.id} рождается дважды")
            assertTrue(bornAt[parent] != -1 && bornAt[parent] < stage, "родитель $parent клетки ${action.id} ещё не вырос")
            assertTrue(parent in action.physicalLink, "клетка ${action.id} не связана с родителем")
            for (other in action.physicalLink.keys) {
                assertTrue(bornAt[other] != -1 && bornAt[other] < stage, "связь ${action.id} -> $other: сосед ещё не вырос")
            }
            bornAt[action.id] = stage
        }
        assertTrue(bornAt.all { it != -1 }, "выросли не все клетки")
        // Шкала времени — для обучения: стадий хватает, чтобы ими пощёлкать, и не так много, чтобы листать долго.
        assertTrue(genome.stageInstruction.size in 5..12, "стадий ${genome.stageInstruction.size}")
    }

    @Test
    fun `нейросвязи - часы к синусам, синусы к мышцам в противофазе, контроллер к хвостам`() {
        val types = TutorialFish.cellTypes
        val wires = genome.stageInstruction.last().cellActions.mapValues { (_, a) -> a.mutate!!.physicalLink.keys }
        val controller = types.indexOf(TutorialSteps.CONTROLLER)
        assertEquals(types.indices.filter { types[it] == TutorialSteps.TAIL }.toSet(), wires[controller])
        val clock = divides.single { it.third.funActivation == "time" }.third.id
        val sines = divides.filter { it.third.funActivation == "sin" }.map { it.third }
        assertEquals(sines.map { it.id }.toSet(), wires[clock])
        assertEquals(setOf(0f, Math.PI.toFloat()), sines.map { it.b }.toSet(), "синусы в противофазе")
        val muscles = sines.flatMap { s -> wires.getValue(s.id).filter { types[it] == TutorialSteps.MUSCLE } }
        assertEquals(4, muscles.toSet().size, "каждая мышца — от своего синуса")
        assertTrue(sines.any { s -> wires.getValue(s.id).any { types[it] == TutorialSteps.CHAMELEON } }, "нос мигает")
        val key = divides.single { it.third.id == controller }.third.special
        assertEquals("W", (key as ControllerData).key)
    }

    @Test
    fun `геном пишется в файл и читается обратно`() {
        val back = decodeGenome(encodeGenome(genome))
        assertEquals(genome.stageInstruction, back.stageInstruction)
    }

    @Test
    fun `рыбка всегда одна и та же`() {
        assertEquals(genome.stageInstruction, TutorialFish.genome("fish") { null }.stageInstruction)
    }
}
