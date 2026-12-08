package io.github.some_example_name.old.editor.undo_redo_commands

import io.github.some_example_name.old.editor.entities.EditorCell
import io.github.some_example_name.old.systems.genomics.genome.Action
import io.github.some_example_name.old.systems.genomics.genome.GenomeStage

class ChangeDivideCommand(
    val clickedCell: EditorCell,
    val divide: Action,
    stageInstruction: MutableList<GenomeStage>,
    currentTick: Int
) : StageCommand(
    tick = currentTick,
    genomeStageInstruction = stageInstruction,
    doesNeedAddNewStage = false
) {

    override fun executeOnStage(stage: GenomeStage): StageResult {
        val oldValue = stage.cellActions[clickedCell.parentId] ?: throw Exception("Nothing to change")
        val existingDivide = oldValue.divide ?: throw Exception("Nothing to change")

        val newValue = oldValue.copy(
            divide = existingDivide.copy(
                cellType = divide.cellType,
                radius = divide.radius,
                color = divide.color,
                angleDirected = divide.angleDirected,
                funActivation = divide.funActivation,
                a = divide.a,
                b = divide.b,
                c = divide.c,
                isSum = divide.isSum,
                colorRecognition = divide.colorRecognition,
                lengthDirected = divide.lengthDirected,
                pheromoneType = divide.pheromoneType,
                // Свои данные клетки (начальный вес и торможение синапса, клавиша контроллера, задержка): до 01.12
                // их здесь не было, и всё, что игрок менял в них через «изменить деление», молча терялось.
                special = divide.special
            )
        )

        return StageResult.Keep(stage.copy(cellActions = stage.cellActions + (clickedCell.parentId to newValue)))
    }
}
