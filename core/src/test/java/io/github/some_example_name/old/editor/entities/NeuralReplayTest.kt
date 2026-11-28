package io.github.some_example_name.old.editor.entities

import io.github.some_example_name.old.cells.base.CellTypes
import io.github.some_example_name.old.entities.NeuralEntity
import kotlin.test.Test
import kotlin.test.assertEquals

class NeuralReplayTest {

    /**
     * Запись читают по номеру нейрона (слоту), а слоты идут с дырками: нейрон мутировал в лист,
     * его слот освободился, а у следующего номер больше числа живых. Раньше такой нейрон в
     * запись не попадал, и диалог клетки в редакторе падал на «a is null» (отчёты 28.11).
     */
    @Test
    fun `нейрон за дыркой от удалённого читается по своему номеру`() {
        val cells = CellTypes.createAll()
        val neuron = cells.indexOfKey("neuron")
        val entity = NeuralEntity(16, cells)
        val first = entity.addNeural(neuron, a = 2f, isSum = true, activationFuncType = 0)
        entity.addNeural(neuron, a = 3f, isSum = true, activationFuncType = 0)
        val last = entity.addNeural(neuron, a = 4f, b = 0.5f, c = -1f, isSum = false, activationFuncType = 1)
        entity.deleteNeural(first)

        val replay = NeuralReplay(entity)
        replay.copy()

        assertEquals(2, entity.aliveList.size)
        assertEquals(4f, replay.getA(0, last))
        assertEquals(0.5f, replay.getB(0, last))
        assertEquals(-1f, replay.getC(0, last))
        assertEquals(false, replay.getIsSum(0, last))
        assertEquals(1.toByte(), replay.getActivationFuncType(0, last))
    }
}
