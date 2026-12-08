package io.github.some_example_name.old.editor.system.control

import io.github.some_example_name.old.editor.undo_redo_commands.AddNeuralLinkCommand
import io.github.some_example_name.old.editor.di.DIGenomeEditorContainer.currentTick
import io.github.some_example_name.old.editor.di.DIGenomeEditorContainer.linkColor
import io.github.some_example_name.old.editor.di.DIGenomeEditorContainer.linkInPairs
import io.github.some_example_name.old.editor.di.DIGenomeEditorContainer.nextStageTick
import io.github.some_example_name.old.editor.di.DIGenomeEditorContainer.previousCtrlClicked
import io.github.some_example_name.old.editor.di.DIGenomeEditorContainer.uiScreenCommands
import io.github.some_example_name.old.editor.entities.EditorCell
import io.github.some_example_name.old.editor.entities.NeuralLinkReplay
import io.github.some_example_name.old.editor.system.CellSearchManager
import io.github.some_example_name.old.editor.system.SymmetryManager
import io.github.some_example_name.old.editor.system.command.CommandEditorStackManager
import io.github.some_example_name.old.editor.system.logic.ShowChangeRemoveDialog
import io.github.some_example_name.old.editor.system.logic.ShowMutateDialog
import io.github.some_example_name.old.editor.system.logic.ShowMutateOrDivideDialog
import io.github.some_example_name.old.editor.system.logic.ToEditorDataMapper
import io.github.some_example_name.old.editor.system.simulation.EditorSimulationSystem
import io.github.some_example_name.old.entities.CellEntity
import io.github.some_example_name.old.entities.LinkEntity
import io.github.some_example_name.old.systems.physics.CollisionManager.Companion.PARTICLE_MAX_RADIUS

class LeftRightClickManager(
    val commandEditorStackManager: CommandEditorStackManager,
    val editorSimulationSystem: EditorSimulationSystem,
    val cellEntity: CellEntity,
    val linkEntity: LinkEntity,
    val neuralLinkReplay: NeuralLinkReplay,
    val symmetryManager: SymmetryManager,
    val cellSearchManager: CellSearchManager,
    val toEditorDataMapper: ToEditorDataMapper,
    val tryActionManager: TryActionManager
) {

    fun leftClick(clickedIndex: Int, clickedCell: EditorCell, isCtrl: Boolean) {
        val genomeStageInstruction = editorSimulationSystem.genomeStageInstruction
        if (!isCtrl) {
            // Место ищется под каждый радиус дочери: мелкая помещается там, где крупной
            // тесно. Делить можно, если влезает хоть самая мелкая; диалог потом не даст
            // выбрать радиус крупнее помещающегося.
            val places = cellSearchManager.getDivisionPlaces(
                clickedCellIndex = clickedIndex,
                symmetryManager = symmetryManager
            )
            val newDividedCellPosition = places.maxRadius?.let { places.positionFor(it) }

            uiScreenCommands = when {
                clickedCell.isPhantom && clickedCell.divide != null -> {
                    ShowChangeRemoveDialog(clickedCell)
                }

                newDividedCellPosition != null && clickedCell.divide == null -> {
                    ShowMutateOrDivideDialog(
                        clickedCell = clickedCell,
                        parentCell = if (clickedCell.parentIndex != -1) toEditorDataMapper.mapToEditorData(
                            clickedCell.parentIndex
                        ) else null,
                        newDividedCellPosition = newDividedCellPosition,
                        places = places,
                        currentTick = currentTick
                    )
                }

                else -> {
                    ShowMutateDialog(
                        clickedCell = clickedCell,
                        parentCell = if (clickedCell.parentIndex != -1) toEditorDataMapper.mapToEditorData(
                            clickedCell.parentIndex
                        ) else null,
                        currentTick = currentTick
                    )
                }
            }
        } else {
            if (previousCtrlClicked != -1 && previousCtrlClicked != clickedIndex) {
                //Выполнение команды по созданию нейролинка
                val cellFrom = toEditorDataMapper.mapToEditorData(previousCtrlClicked)
                val cellTo = toEditorDataMapper.mapToEditorData(clickedIndex)
                // Есть ли связь между ними на тике, который виден, — по записи тика (NeuralLinkReplay.findLink).
                val neuralLinkIndex = neuralLinkReplay.findLink(nextStageTick, previousCtrlClicked, clickedIndex)
                // У какой из двух клеток связь записана — по её концам, а не по порядку нажатий: снять связь можно кликом с
                // любого конца. Раньше брался флаг направления сигнала, будто первый клик — всегда первый конец; клик
                // сначала по второму концу искал запись не у той клетки, и связь этой же стадии оставалась (отзыв автора
                // 06.12.2026: «удаление стало работать только по направлению нейролинка»).
                val linkStoredAtTo = neuralLinkIndex != -1 &&
                    neuralLinkReplay.firstCell(nextStageTick, neuralLinkIndex) == clickedIndex

                commandEditorStackManager.executeCommand(
                    command = AddNeuralLinkCommand(
                        cellFrom = cellFrom,
                        cellTo = cellTo,
                        linkStoredAtTo = linkStoredAtTo,
                        color = linkColor,
                        linkIndex = neuralLinkIndex,
                        stageInstruction = genomeStageInstruction,
                        currentTick = currentTick
                    )
                )
                // Кнопка телефона — парой касаний: связь проведена, выбор сброшен (SetNeuralLinking.pairs).
                previousCtrlClicked = if (linkInPairs) -1 else clickedIndex
            } else {
                previousCtrlClicked = clickedIndex
            }
        }
    }

    fun rightClick(clickedIndex: Int, clickedCell: EditorCell) {
        //Выполнение послдней команды
        when (tryActionManager.defaultActionType) {
            LastActionType.DIVIDE -> {
                if (!clickedCell.isPhantom && clickedCell.divide == null ) {
                    tryActionManager.defaultAction?.let {
                        val newDividedCellPosition = cellSearchManager.getPositionForNewCell(
                            clickedCellIndex = clickedIndex,
                            childRadius = it.radius ?: PARTICLE_MAX_RADIUS,
                            symmetryManager = symmetryManager
                        )
                        tryActionManager.tryToDivide(clickedIndex, newDividedCellPosition, it.copy(
                            id = -1,
                            angle = null,
                            physicalLink = hashMapOf()
                        ))
                    }
                }
            }
            LastActionType.MUTATE -> {
                tryActionManager.defaultAction?.let {
                    tryActionManager.tryToMutate(
                        clickedIndex, it.copy(
                            id = -1,
                            angle = null,
                            physicalLink = hashMapOf()
                        )
                    )
                }
            }
            LastActionType.CHANGE -> {
                if (clickedCell.isPhantom && clickedCell.divide != null) {
                    tryActionManager.defaultAction?.let {
                        tryActionManager.tryToChange(clickedIndex, it.copy(
                            id = -1,
                            angle = null,
                            physicalLink = hashMapOf()
                        ))
                    }
                }
            }
            LastActionType.DELETE -> {
                if (clickedCell.isPhantom && clickedCell.divide != null) {
                    tryActionManager.tryToRemove(clickedIndex)
                }
            }
            null -> {}
        }
    }
}
