package io.github.some_example_name.old.editor.undo_redo_commands

import io.github.some_example_name.old.editor.entities.EditorCell
import io.github.some_example_name.old.systems.genomics.genome.Action
import io.github.some_example_name.old.systems.genomics.genome.CellAction
import io.github.some_example_name.old.systems.genomics.genome.GenomeStage
import io.github.some_example_name.old.systems.genomics.genome.LinkData
import kotlin.math.atan2
import kotlin.math.sqrt

/**
 * Деление клетки в редакторе: дочь [newId] в [newPoint] со связями к [neighboursCells] (текущий и следующий тик).
 *
 * СВЯЗИ С КЛЕТКАМИ, КОТОРЫЕ РОДЯТСЯ ПОЗЖЕ ([laterNeighbours]: номер в геноме → длина). Связь заводит та из пары, что
 * рождается позже, — к её рождению вторая уже есть. Поэтому дочь не пишет их себе, а дописывается в их деление (в
 * стадии, где они рождаются). Раньше такую пару не связывал никто, и перекрытые клетки тела оставались без связи
 * (09.12, отчёт 79d2fb086fce). Команда меняет несколько стадий, поэтому она не StageCommand; отмена от этого не
 * усложняется (см. UndoRedoCommand).
 */
class DivideCellCommand(
    val clickedCell: EditorCell,
    val neighboursCells: List<EditorCell>,
    val divide: Action,
    val newId: Int,
    val newPoint: Pair<Float, Float>,
    stageInstruction: MutableList<GenomeStage>,
    currentTick: Int,
    private val laterNeighbours: Map<Int, Float> = emptyMap()
) : UndoRedoCommand(stageInstruction) {

    private val tick = currentTick
    private val doesNeedAddNewStage = stageInstruction.size <= tick

    override fun execute(stages: List<GenomeStage>): List<GenomeStage> {
        val result = stages.toMutableList()
        if (doesNeedAddNewStage) result.add(GenomeStage())
        result[tick] = divideOnStage(result[tick])
        if (laterNeighbours.isNotEmpty()) {
            for (s in result.indices) result[s] = linkLaterBorn(result[s])
        }
        return result
    }

    private fun divideOnStage(stage: GenomeStage): GenomeStage {
        val justAddedCellX = newPoint.first
        val justAddedCellY = newPoint.second

        val deltaXAngle = justAddedCellX - clickedCell.x
        val deltaYAngle = justAddedCellY - clickedCell.y

        val angle = atan2(deltaYAngle, deltaXAngle) - clickedCell.angleToParent

        val physicalLink = HashMap(neighboursCells.associate {
            val deltaX = justAddedCellX - it.x
            val deltaY = justAddedCellY - it.y
            val length = sqrt((deltaX * deltaX + deltaY * deltaY).toDouble()).toFloat()
            it.id to LinkData(length = length)
        })

        val divideAction = divide.copy(
            id = newId,
            angle = angle,
            physicalLink = physicalLink
        )

        val oldValue = stage.cellActions[clickedCell.id]

        val newValue = oldValue?.copy(divide = divideAction) ?: CellAction(divide = divideAction)

        return stage.copy(cellActions = stage.cellActions + (clickedCell.id to newValue))
    }

    /** Деления в [stage], рождающие клетки из [laterNeighbours], — со связью к новой дочери. */
    private fun linkLaterBorn(stage: GenomeStage): GenomeStage {
        var changed: MutableMap<Int, CellAction>? = null
        for ((parentId, cellAction) in stage.cellActions) {
            val later = cellAction.divide ?: continue
            val length = laterNeighbours[later.id] ?: continue
            if (later.physicalLink.containsKey(newId)) continue
            val linked = later.copy(physicalLink = later.physicalLink + (newId to LinkData(length = length)))
            if (changed == null) changed = LinkedHashMap(stage.cellActions)
            changed[parentId] = cellAction.copy(divide = linked)
        }
        return if (changed == null) stage else stage.copy(cellActions = changed)
    }
}
