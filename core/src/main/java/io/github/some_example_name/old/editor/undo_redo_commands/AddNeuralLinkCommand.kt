package io.github.some_example_name.old.editor.undo_redo_commands

import com.badlogic.gdx.graphics.Color
import io.github.some_example_name.old.core.prettyPrint
import io.github.some_example_name.old.editor.entities.EditorCell
import io.github.some_example_name.old.systems.genomics.genome.Action
import io.github.some_example_name.old.systems.genomics.genome.CellAction
import io.github.some_example_name.old.systems.genomics.genome.GenomeStage
import io.github.some_example_name.old.systems.genomics.genome.LinkData

class AddNeuralLinkCommand(
    val cellFrom: EditorCell,
    val cellTo: EditorCell,
    val color: Color,
    val linkIndex: Int,
    /**
     * Снимаемая связь ([linkIndex] != -1) записана у [cellTo]: он её первый конец в записи тика (NeuralLinkReplay.firstCell).
     * Решает клик (LeftRightClickManager) по концам связи, а не по порядку нажатий — снять её можно с любого конца.
     */
    val linkStoredAtTo: Boolean,
    stageInstruction: MutableList<GenomeStage>,
    currentTick: Int
) : StageCommand(
    tick = currentTick,
    genomeStageInstruction = stageInstruction,
    doesNeedAddNewStage = stageInstruction.size <= currentTick
) {

    override fun executeOnStage(stage: GenomeStage): StageResult {
        // === 1. Определяем, что делать со связью (добавить / удалить) ===
        val linkData: LinkData? = when {
            linkIndex == -1 -> LinkData(
                isNeuronal = true,
                directedNeuronLink = cellTo.id,
                color = color
            )
            else -> null // удаляем нейро-линк
        }

        // === 2. Основная логика обновления ===
        val newCellActions: Map<Int, CellAction> = when {
            // === Случай: оба фантома (или один фантом) — работаем с divide ===
            cellFrom.isPhantom || cellTo.isPhantom -> {
                val targetCell = when {
                    cellFrom.isPhantom && cellTo.isPhantom ->
                        if (cellFrom.divide?.physicalLink?.containsKey(cellTo.id) == true) cellFrom
                        else cellTo
                    cellFrom.isPhantom -> cellFrom
                    else -> cellTo
                }
                val targetId = targetCell.id
                val parentTargetId = targetCell.parentId

                val oldAction = stage.cellActions[parentTargetId]
                val oldDivide = oldAction?.divide
                val otherCellId = if (targetId == cellFrom.id) cellTo.id else cellFrom.id

                val newPhysicalLink = if (linkData == null) {
                    //Удаление нейролинка
                    oldDivide?.physicalLink?.minus(otherCellId) ?: emptyMap()
                } else {
                    //Добавление нейролинка
                    val oldLinks = oldDivide?.physicalLink ?: emptyMap()
                    val oldLink = oldLinks[otherCellId] ?: linkData
                    oldLinks + (otherCellId to oldLink.copy(
                        isNeuronal = linkData.isNeuronal,
                        directedNeuronLink = linkData.directedNeuronLink,
                        color = linkData.color
                    ))
                }

                val newDivide = oldDivide?.copy(physicalLink = newPhysicalLink)
                val newAction = if (newDivide != null) {
                    oldAction.copy(divide = newDivide)
                } else {
                    oldAction?.copy(divide = null)
                }

                if (newAction != null && (newAction.divide != null || newAction.mutate != null)) {
                    stage.cellActions + (parentTargetId to newAction)
                } else {
                    stage.cellActions - parentTargetId
                }
            }

            // === Случай: работаем с mutate (клетки которые уже есть в этом тике) ===
            else -> {
                var targetParentId = cellFrom.id
                var otherCellId = cellTo.id

                if (linkIndex != -1) {
                    targetParentId = if (linkStoredAtTo) cellTo.id else cellFrom.id
                    otherCellId = if (linkStoredAtTo) cellFrom.id else cellTo.id
                }

                val oldAction = stage.cellActions[targetParentId]
                val oldMutate = oldAction?.mutate

                // Вычисляем новый physicalLink для mutate
                val currentLinks = oldMutate?.physicalLink ?: emptyMap()

                val newLinks: Map<Int, LinkData?> = when {
                    linkData == null -> {
                        if (currentLinks.containsKey(otherCellId)) {
                            currentLinks - otherCellId
                        } else {
                            currentLinks + (otherCellId to linkData)
                        }
                    }
                    else -> currentLinks + (otherCellId to linkData)
                }

                // Мутация — это не только связи: тип, цвет, формула, параметры. Без связей она уходит, только если в ней
                // больше ничего нет (такую «пустую» мутацию для связи заводит сама эта команда). Прежде снятие последней
                // связи обнуляло мутацию целиком — проложил и убрал нейросвязь, и мутация клетки на этой стадии пропала
                // (отчёт 05ff14a7525e, 07.12.2026).
                val newMutate = (oldMutate ?: Action()).copy(physicalLink = newLinks).takeUnless { it == Action() }

                val newAction = when (newMutate) {
                    null if oldAction?.divide == null -> null
                    null -> oldAction?.copy(mutate = null)
                    else -> (oldAction ?: CellAction()).copy(mutate = newMutate)
                }

                if (newAction != null) {
                    stage.cellActions + (targetParentId to newAction)
                } else {
                    stage.cellActions - targetParentId
                }
            }
        }

        val newStage = stage.copy(cellActions = newCellActions)

        return if (newStage.cellActions.isEmpty()) {
            StageResult.Remove
        } else {
            StageResult.Keep(newStage)
        }
    }
}
