package io.github.some_example_name.old.cells

import io.github.some_example_name.old.cells.base.SpecialModData
import io.github.some_example_name.old.commands.WorldCommandType
import io.github.some_example_name.old.core.utils.redColors
import io.github.some_example_name.old.systems.genomics.genome.Action
import io.github.some_example_name.old.systems.physics.CollisionManager.Companion.PARTICLE_MAX_RADIUS
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.protobuf.ProtoNumber

class Producer(cellTypeId: Int): Cell(
    key = "producer",
    defaultColor = redColors[4],
    cellTypeId = cellTypeId,
    isDirected = true,
    isNeural = true
) {

    /** Своё состояние на клетку: сколько тиков ждать до следующей зиготы. */
    override fun createSpecialData(action: Action): SpecialModData = ProducerState()

    override fun doOnTick(cellIndex: Int, threadId: Int): Unit = with(cellEntity) {
        val impulse = neuronImpulseOutput[cellIndex]

        neuronImpulseOutput[cellIndex] = 0f
        if(energy[cellIndex] < substrateSettings.cellsSettings[cellType[cellIndex].toInt()].maxEnergy || impulse < 1) return

        //TODO Make the impulse increase smoothly from 0 to 1, and have the producer divide at the moment when the impulse equals 1
        val organIndex = organIndex[cellIndex]
        val producer = specialEntity.getSpecialData(cellIndex) as? ProducerState ?: return
        val time = producer.reproductionRestriction

        if (time <= 0) {
            val genomeIndex = organEntity.genomeIndex[organIndex] // TODO сделать выбор sub-genome
            val genome = genomeManager.genomes[genomeIndex]
            var counter = 0
            genome.stageInstruction.forEach {
                counter += it.cellActions.size
            }
            producer.reproductionRestriction = counter * substrateSettings.data.producerRestoreTimeTickCoefficient.toInt()
        } else {
            producer.reproductionRestriction = time - 1
        }

        if (producer.reproductionRestriction != 1) return

        val zygote = cellList[cellList.indexOfKey("zygote")]
        val color: Int = zygote.defaultColor.toIntBits()
        val radius: Float = PARTICLE_MAX_RADIUS
        val cellType: Int = zygote.cellTypeId
        val parentIndex: Int = -1
        val angleDiffCosDefault: Float = 1f
        val angleDiffSinDefault: Float = 0f
        val a: Float = 1f
        val b: Float = 0f
        val c: Float = 0f
        val isSum: Boolean = true
        val activationFuncType: Int = 0
        val finalCos = angleCos[cellIndex]
        val finalSin = angleSin[cellIndex]

        // Вплотную к краю родителя, без перекрытия: радиус продюсера плюс радиус зиготы, как еда у Excreta.
        // При 0.05 от центра физика убивала обеих (центр внутри чужого радиуса — глубокое проникновение). При 1.1
        // наибольшего радиуса (до 07.12.2026) зигота рождалась внахлёст с продюсером, на ~15% суммы радиусов касания:
        // решатель разводил пару за один подшаг, а при 20 подшагах на тик это скорость в разы больше обычной —
        // зигота улетала (1.5 за тик), тело продюсера получало толчок назад (0.5 на клетку), и с каждой зиготой
        // продюсер разгонялся, как ракета (отчёт 05ff14a7525e: «вместо потомка кусок еды и сильно ускоряется»).
        // Радиус касания в физике не больше игрового радиуса, поэтому сумма игровых радиусов перекрытия не даёт.
        val offset = getRadius(cellIndex) + radius
        val x = getX(cellIndex) + finalCos * offset
        val y = getY(cellIndex) + finalSin * offset

        val isMorphogenesis = false
        val pheromoneType = -1

        worldCommandsManager.worldCommandBuffer[threadId].push(
            type = WorldCommandType.ADD_CELL,
            booleans = booleanArrayOf(isSum, isMorphogenesis),
            floats = floatArrayOf(x, y, radius, finalCos, finalSin, angleDiffCosDefault, angleDiffSinDefault, a, b, c),
            ints = intArrayOf(
                color,
                0,          //cellGenomeId
                cellType,
                organIndex,
                parentIndex,
                activationFuncType,
                pheromoneType,
                -1, //свои данные клетки: у зиготы их нет
                // Родителя нет (parentIndex = -1), поэтому и поколения нет —
                // обработчик ADD_CELL в этом случае проверку пропускает.
                -1
            )
        )

        neuronImpulseOutput[cellIndex] = 1f
        energy[cellIndex] -= energy[cellIndex]
    }
}

/** Состояние продюсера: тиков до следующей зиготы. Изменяемое — объект свой у каждой клетки. */
@OptIn(ExperimentalSerializationApi::class)
@Serializable
@SerialName("producer")
data class ProducerState(
    @ProtoNumber(1) var reproductionRestriction: Int = 0
) : SpecialModData
