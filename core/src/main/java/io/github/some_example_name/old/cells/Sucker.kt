package io.github.some_example_name.old.cells

import io.github.some_example_name.old.commands.WorldCommandType
import io.github.some_example_name.old.core.CellSettings
import io.github.some_example_name.old.core.utils.orangeColors

class Sucker(cellTypeId: Int) : Cell(
    key = "sucker",
    defaultColor = orangeColors.first(),
    cellTypeId = cellTypeId,
    effectOnContact = true,
    isCollidable = false,
    defaultCellSettings = CellSettings(
        maxEnergy = 8f
    )
) {

    override fun onContact(cellIndex: Int, particleIndexCollided: Int, distance: Float, threadId: Int) {

        if (!particleEntity.isCell[particleIndexCollided] && particleEntity.isSub[particleIndexCollided]) {
            val cellRadius = cellEntity.getRadius(cellIndex)
            val subRadius = particleEntity.radius[particleIndexCollided]

            if (distance < cellRadius) {
                val collidedSubIndex = particleEntity.holderEntityIndex[particleIndexCollided]

                worldCommandsManager.worldCommandBuffer[threadId].push(
                    type = WorldCommandType.DELETE_SUBSTANCE,
                    ints = intArrayOf(collidedSubIndex, substancesEntity.getGeneration(collidedSubIndex))
                )

                cellEntity.energy[cellIndex] += subRadius * subRadius * cellEntity.substrateSettings.data.amountOfFoodEnergy * 4
            } else {
                // ВЗАИМНАЯ ТЯГА. Присоска и еда тянутся друг к другу: скорость сближения та же, что
                // раньше (PULL_RATE от расстояния), но делится обратно массам, так что импульс пары
                // не меняется. Раньше скорость прибавлялась только еде — сила без противодействия:
                // крупная еда, прижатая тягой к соседним клеткам, толкала тело, и организм с едой
                // в присоске катался по всей карте (отчёт игрока 32639343 04.12.2026).
                // Массы — квадраты радиусов: так их считает и физика (r² на среднюю площадь
                // клетки мира, у клеток и у свободной еды одинаково; игра setMass не зовёт).
                // Писать в частицу присоски из этой стадии можно так же, как в еду: пару
                // обрабатывает один воркер, соседние куски сетки идут в другой половине стадии.
                val cellX = cellEntity.getX(cellIndex)
                val cellY = cellEntity.getY(cellIndex)
                val subX = particleEntity.x(particleIndexCollided)
                val subY = particleEntity.y(particleIndexCollided)
                val pullX = (cellX - subX) * PULL_RATE
                val pullY = (cellY - subY) * PULL_RATE
                val cellMass = cellRadius * cellRadius
                val subMass = subRadius * subRadius
                val invTotalMass = 1f / (cellMass + subMass)
                val subShare = cellMass * invTotalMass
                val cellShare = subMass * invTotalMass

                particleEntity.addVelocity(particleIndexCollided, pullX * subShare, pullY * subShare)
                cellEntity.addVelocity(cellIndex, -pullX * cellShare, -pullY * cellShare)
            }
        }
    }

    private companion object {
        /** Доля расстояния, которую пара присоска–еда закрывает скоростью сближения за тик. */
        const val PULL_RATE = 0.025f
    }
}
