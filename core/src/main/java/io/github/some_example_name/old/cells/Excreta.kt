package io.github.some_example_name.old.cells

import io.github.some_example_name.old.commands.WorldCommandType
import io.github.some_example_name.old.core.utils.brownColors

class Excreta(cellTypeId: Int): Cell(
    key = "excreta",
    defaultColor = brownColors.first(),
    cellTypeId = cellTypeId,
    isDirected = true
) {

    override fun doOnTick(cellIndex: Int, threadId: Int) = with(cellEntity) {
        if(energy[cellIndex] < substrateSettings.data.amountOfFoodEnergy) return
        if (neuronImpulseOutput[cellIndex] <= 0) return

        val radius = FOOD_RADIUS
        // Еда — за краем клетки, вплотную к нему. Центр внутри чужого радиуса в физике — глубокое проникновение
        // (KILL_DEPTH): при прежних 0.05 от центра физика на следующем тике убивала и клетку, и её еду. Отчёт игрока
        // 91a3d18e 03.12.2026 («клетка после подачи сигнала умирает»): 353 выброса — 48 смертей Excreta от физики,
        // от нехватки энергии ни одной (энергию на выброс клетка тратит, только если её хватает). Как у Producer.
        val offset = getRadius(cellIndex) + radius
        val x = getX(cellIndex) + angleCos[cellIndex] * offset
        val y = getY(cellIndex) + angleSin[cellIndex] * offset
        val color = getColor(cellIndex)
        val subType = 0

        worldCommandsManager.worldCommandBuffer[threadId].push(
            type = WorldCommandType.ADD_SUBSTANCE,
            ints = intArrayOf(color, subType),
            floats = floatArrayOf(x, y, radius)
        )

        energy[cellIndex] -= substrateSettings.data.amountOfFoodEnergy
    }

    private companion object {
        const val FOOD_RADIUS = 0.1f
    }
}
