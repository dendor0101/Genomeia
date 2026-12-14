package io.github.some_example_name.old.editor.system.logic

import io.github.some_example_name.old.editor.tutorial.TutorialSkill
import io.github.some_example_name.old.editor.tutorial.skillOf
import com.badlogic.gdx.graphics.Color
import com.badlogic.gdx.graphics.OrthographicCamera
import io.github.some_example_name.old.core.DIGameGlobalContainer
import io.github.some_example_name.old.bug.BugReplay
import io.github.some_example_name.old.journal.CommandSource
import io.github.some_example_name.old.journal.SessionJournal
import io.github.some_example_name.old.editor.di.DIGenomeEditorContainer
import io.github.some_example_name.old.editor.system.command.CommandEditorStackManager
import io.github.some_example_name.old.editor.di.DIGenomeEditorContainer.currentTick
import io.github.some_example_name.old.editor.di.DIGenomeEditorContainer.grabbedCellIndex
import io.github.some_example_name.old.editor.di.DIGenomeEditorContainer.isDruggingCamera
import io.github.some_example_name.old.editor.di.DIGenomeEditorContainer.isNeuralLinking
import io.github.some_example_name.old.editor.di.DIGenomeEditorContainer.isRightClick
import io.github.some_example_name.old.editor.di.DIGenomeEditorContainer.lastGrabbedCellX
import io.github.some_example_name.old.editor.di.DIGenomeEditorContainer.lastGrabbedCellY
import io.github.some_example_name.old.editor.di.DIGenomeEditorContainer.lastTick
import io.github.some_example_name.old.editor.di.DIGenomeEditorContainer.linkColor
import io.github.some_example_name.old.editor.di.DIGenomeEditorContainer.nextStageTick
import io.github.some_example_name.old.editor.di.DIGenomeEditorContainer.previousCtrlClicked
import io.github.some_example_name.old.editor.di.DIGenomeEditorContainer.uiScreenCommands
import io.github.some_example_name.old.editor.entities.CellReplay
import io.github.some_example_name.old.editor.system.CellSearchManager
import io.github.some_example_name.old.editor.system.control.LeftRightClickManager
import io.github.some_example_name.old.editor.system.control.TryActionManager
import io.github.some_example_name.old.editor.system.simulation.EditorSimulationSystem
import io.github.some_example_name.old.editor.tutorial.EditorTutorial
import io.github.some_example_name.old.editor.tutorial.TutorialFish
import io.github.some_example_name.old.editor.tutorial.TutorialGenome
import io.github.some_example_name.old.editor.tutorial.TutorialStage
import io.github.some_example_name.old.entities.CellEntity
import io.github.some_example_name.old.entities.LinkEntity
import io.github.some_example_name.old.entities.ParticleEntity
import io.github.some_example_name.old.systems.genomics.genome.getEmptyGenome
import io.github.some_example_name.old.systems.genomics.genome.saveGenome
import io.github.some_example_name.old.systems.physics.GridManager
import kotlin.system.measureNanoTime

class EditorLogicSystem(
    val commandEditorStackManager: CommandEditorStackManager,
    val editorSimulationSystem: EditorSimulationSystem,
    val cellReplay: CellReplay,
    val cellEntity: CellEntity,
    val particleEntity: ParticleEntity,
    val linkEntity: LinkEntity,
    val gridManager: GridManager,
    val cellSearchManager: CellSearchManager,
    val toEditorDataMapper: ToEditorDataMapper,
    val leftRightClickManager: LeftRightClickManager,
    val moveCellManager: MoveCellManager,
    val tryActionManager: TryActionManager
): RestartSimulationCallBack {

    private lateinit var camera: OrthographicCamera

    /**
     * Обучение, если редактор открыт в нём (GoTutorial), иначе null. Его выставляет и
     * снимает экран; задания обучения смотрят на каждую команду отсюда.
     */
    var tutorial: EditorTutorial? = null
        set(value) {
            field = value
            commandEditorStackManager.historyListener = value
        }

    init {
        commandEditorStackManager.bind(this)
        // Связи для клеток, которые сдвинула правка (EditorBodyRelinker).
        commandEditorStackManager.relinker = io.github.some_example_name.old.editor.system.EditorBodyRelinker(
            cellReplay, particleEntity
        ) { editorSimulationSystem.genomeStageInstruction }
    }

    fun bindToScreen(
        camera: OrthographicCamera
    ) {
        this.camera = camera
    }

    override fun restartSimulation() {
        val nanoTime = measureNanoTime {
            editorSimulationSystem.simulate()
        }
        println("simulate: ${nanoTime / 1_000_000.0} ms")
        lastTick = cellReplay.getTickCount() - 1
        if (lastTick < currentTick) currentTick = lastTick
    }

    /**
     * Единственный вход для действий игрока в редакторе генома: экран только собирает
     * команду из жеста или кнопки, а состояние редактора меняется здесь.
     */
    fun putUiCommand(command: UiEditorCommands) =
        SessionJournal.execute(CommandSource.EDITOR, command) {
            // Обучение: умение ещё не показано — команда не выполняется (TutorialGate.kt). Здесь, а не в кнопках:
            // так закрыты и жесты, и горячие клавиши, и повтор .bug проходит ту же проверку.
            if (tutorial?.blocks(it, grabbingCell = grabbedCellIndex != -1) == true) return@execute
            tutorial?.beforeCommand(it)
            applyCommand(it)
            dropStaleNeuralLinkStart()
            closeLockedDialog()
            tutorial?.afterCommand(it)
        }

    /** Касание клетки открыло окно действия, которого обучение ещё не показало, — окна нет. */
    private fun closeLockedDialog() {
        val tutorial = tutorial ?: return
        val dialog = uiScreenCommands ?: return
        if (!tutorial.allows(skillOf(dialog))) uiScreenCommands = null
    }

    private fun applyCommand(command: UiEditorCommands) {
        when (command) {
            CtrlY -> { dropGrab(); commandEditorStackManager.redo() }

            CtrlZ -> { dropGrab(); commandEditorStackManager.undo() }

            is TouchDown -> {
                val clickedCell = cellSearchManager.getClickedCellIndex(
                    clickX = command.x,
                    clickY = command.y
                )

                // Перетаскивать клетку обучение учит на шаге «Перемещение»; до него жест на клетке двигает камеру.
                val canMove = tutorial?.allows(TutorialSkill.MOVE) != false
                if (clickedCell != null && clickedCell.second && canMove) {
                    grabbedCellIndex = clickedCell.first
                    lastGrabbedCellX = particleEntity.x(grabbedCellIndex)
                    lastGrabbedCellY = particleEntity.y(grabbedCellIndex)
                    isDruggingCamera = false
                } else {
                    grabbedCellIndex = -1
                    lastGrabbedCellX = -1.0f
                    lastGrabbedCellY = -1.0f
                    isDruggingCamera = true
                }
            }

            is PanScreen -> {
                if (grabbedCellIndex == -1) {
                    if (isDruggingCamera) {
                        camera.translate(command.deltaX, command.deltaY, 0f)
                        keepCameraOnField()
                    }
                } else {
                    moveCellManager.movingCell(command)
                }
            }

            FlingScreen -> {
                if (grabbedCellIndex != -1) {
                    moveCellManager.cellMoved()
                }

                grabbedCellIndex = -1
                lastGrabbedCellX = -1.0f
                lastGrabbedCellY = -1.0f
                isDruggingCamera = false
            }

            NextTickButtonTap -> { dropGrab(); if (currentTick < lastTick) currentTick++ }

            PrevTickButtonTap -> { dropGrab(); if (currentTick > 0) currentTick-- }

            is TapScreen -> {
                cellSearchManager.getClickedCellIndex(
                    clickX = command.x,
                    clickY = command.y
                )?.let {
                    val clickedIndex = it.first
                    val clickedCell = toEditorDataMapper.mapToEditorData(clickedIndex)
                    grabbedCellIndex = -1

                    // Левый ли это клик, решено ещё при создании команды (см. TapScreen).
                    when {
                        command.isLeft -> leftRightClickManager.leftClick(clickedIndex, clickedCell, command.isCtrl)
                        !command.isCtrl -> leftRightClickManager.rightClick(clickedIndex, clickedCell)
                    }
                }

                grabbedCellIndex = -1
                lastGrabbedCellX = -1.0f
                lastGrabbedCellY = -1.0f
                isDruggingCamera = false
            }

            GoToEndOfTimeLine -> { dropGrab(); currentTick = lastTick }

            GoToStartOfTimeLine -> { dropGrab(); currentTick = 0 }

            is TimeSlider -> { dropGrab(); currentTick = command.value }

            is DivideDialog -> uiScreenCommands = ShowDivideDialog(
                clickedCell = command.clickedCell,
                newDividedCellPosition = command.newDividedCellPosition,
                places = command.places
            )
            is MutateDialog -> uiScreenCommands = ShowMutateDialog(
                clickedCell = command.clickedCell,
                parentCell = command.parentCell,
                currentTick = command.currentTick,
            )

            is TryToChange -> tryActionManager.tryToChange(
                clickedIndex = command.clickedCellIndex,
                divide = command.divide
            )
            is TryToDivide -> tryActionManager.tryToDivide(
                clickedCellIndex = command.clickedCellIndex,
                newDividedCellPosition = command.newDividedCellPosition,
                action = command.divide
            )
            is TryToMutate -> tryActionManager.tryToMutate(
                clickedCellIndex = command.clickedCellIndex,
                action = command.mutate
            )
            is TryToRemove -> tryActionManager.tryToRemove(clickedCellIndex = command.clickedCellIndex)
            is TryToCancelMutation -> tryActionManager.tryToCancelMutation(clickedCellIndex = command.clickedCellIndex)

            is SetNeuralLinking -> {
                isNeuralLinking = command.enabled
                DIGenomeEditorContainer.linkInPairs = command.pairs
                if (!command.enabled) previousCtrlClicked = -1
            }

            is SetRepeatLastAction -> isRightClick = command.enabled

            is SetNeuralLinkColor -> linkColor = Color(command.rgba8888)

            is SetSymmetry -> DIGenomeEditorContainer.symmetryManager.symmetryMode = command.mode

            // Галочки отладки редактора (окно «Опции»). Связи — прежней командой кнопки
            // «Отображать связи»: номер команды — формат файла.
            is SetShowPhysicalLinks -> DIGenomeEditorContainer.editorRenderSystem.showLinks = command.visible
            is SetEditorShowBoundary -> DIGenomeEditorContainer.editorRenderSystem.showBoundary = command.show
            is SetEditorShowNeuralLinks -> DIGenomeEditorContainer.editorRenderSystem.showNeuralLinks = command.show
            is SetEditorGenomeColors -> DIGenomeEditorContainer.editorRenderSystem.genomeColors = command.enabled
            is SetEditorShowFinalStage -> DIGenomeEditorContainer.editorRenderSystem.showFinalStage = command.show

            // Редактор рисует только отладочным режимом без фильтра. Команды остались ради
            // старых .bug: в повторе они ничего не меняют — как и в игре теперь.
            is SetEditorDebugFilter, is SetRenderMode -> Unit

            is SaveGenome -> saveCurrentGenome(command.genomeName)

            // Окно «поделиться» при повторе бага ни к чему: файл и так в песочнице.
            is ExportGenome -> if (!BugReplay.isActive) {
                DIGameGlobalContainer.game.multiPlatformFileProvider.exportGenome("genomes/${command.genomeName}.genome")
            }

            TutorialNextStep -> tutorial?.let { tutorial ->
                val before = tutorial.stepIndex
                tutorial.nextStep()
                if (tutorial.stepIndex != before) {
                    tutorial.step.genome?.let(::showTutorialGenome)
                    tutorial.step.stage?.let(::showTutorialStage)
                }
            }

            is ZoomCamera -> {
                camera.zoom = command.zoom
                camera.position.x = command.x
                camera.position.y = command.y
                keepCameraOnField()
            }
        }
    }

    /**
     * Шаг обучения кладёт в редактор свой геном (готовую рыбку, TutorialFish): как при открытии редактора — с первой
     * стадии и с пустой историей правок. По команде TutorialNextStep, поэтому повтор .bug приходит к тому же геному.
     */
    private fun showTutorialGenome(genome: TutorialGenome) {
        dropGrab()
        previousCtrlClicked = -1
        val cells = DIGenomeEditorContainer.cellList
        editorSimulationSystem.useGenome(when (genome) {
            // Имя — только подсказка в окне сохранения: в команду SaveGenome уходит то, что оставит игрок.
            TutorialGenome.FISH -> TutorialFish.genome(DIGameGlobalContainer.bundle.get("tutorial.fish.name")) { key ->
                if (cells.containsKey(key)) cells.byKey(key).defaultColor else null
            }
            TutorialGenome.ZYGOTE -> getEmptyGenome()
        })
        commandEditorStackManager.clear()
        currentTick = 0
        restartSimulation()
        DIGenomeEditorContainer.editorRenderSystem.isUpdateBuffer = true
    }

    /** Шаг обучения начинается на своей стадии: взрослая рыбка целиком или зигота перед ползунком. */
    private fun showTutorialStage(stage: TutorialStage) {
        dropGrab()
        currentTick = if (stage == TutorialStage.LAST) lastTick else 0
        DIGenomeEditorContainer.editorRenderSystem.isUpdateBuffer = true
    }

    /**
     * Камера — в пределах поля редактора (квадрат gridWidth × gridHeight): отдалить можно, пока квадрат целиком
     * в окне, и край вида за квадрат не уходит. Отзыв тестера 02.12.2026: организм легко было увести с экрана и
     * потерять.
     *
     * Только вид: касания пишутся в координатах поля (TapScreen, TouchDown), поэтому повтор журнала с другим
     * размером окна ведёт себя так же, хотя камера в нём ограничивается по-своему.
     */
    private fun keepCameraOnField() {
        val fieldW = DIGenomeEditorContainer.gridWidth.toFloat()
        val fieldH = DIGenomeEditorContainer.gridHeight.toFloat()
        if (camera.viewportWidth > 0f && camera.viewportHeight > 0f) {
            val maxZoom = minOf(fieldW / camera.viewportWidth, fieldH / camera.viewportHeight)
            if (camera.zoom > maxZoom) camera.zoom = maxZoom
        }
        val halfW = camera.viewportWidth * camera.zoom / 2f
        val halfH = camera.viewportHeight * camera.zoom / 2f
        camera.position.x = if (2f * halfW >= fieldW) fieldW / 2f else camera.position.x.coerceIn(halfW, fieldW - halfW)
        camera.position.y = if (2f * halfH >= fieldH) fieldH / 2f else camera.position.y.coerceIn(halfH, fieldH - halfH)
        camera.update()
    }

    /**
     * Начатая нейросвязь тянется от клетки, которой на текущей стадии больше нет (сдвинули
     * время, отменили деление) — забываем её.
     *
     * Раньше это делал рендер, прямо при рисовании линии к курсору. Тогда состояние
     * редактора менялось не командой, а кадром, и повтор по журналу без окна расходился
     * бы с тем, что видел игрок. Здесь — после каждой команды: только они и меняют
     * стадию и геном, так что результат тот же.
     */
    /**
     * Отпустить схваченную клетку, не записывая перемещение: сменили тик или отменили/повторили
     * действие посреди перетаскивания. Номер схваченной клетки — номер в выращенном теле
     * текущей стадии, а перемещение пишется в стадию текущего тика. Отпусти игрок клетку уже
     * на другом тике, MoveCellCommand писал бы в чужую стадию, а за последней стадией падал:
     * «Index 52 out of bounds for length 52» (отчёт 29.11, genomeia-20261129-113743: тянул
     * клетку, нажал «в конец», отпустил). Камеру после этого не тянем: жест начался на клетке.
     * Клетку возвращаем туда, где схватили: позиции частиц редактора общие для всех тиков, и
     * без этого она висела бы в месте отпускания до следующего пересчёта генома.
     */
    private fun dropGrab() {
        if (grabbedCellIndex != -1) particleEntity.place(grabbedCellIndex, lastGrabbedCellX, lastGrabbedCellY)
        grabbedCellIndex = -1
        lastGrabbedCellX = -1.0f
        lastGrabbedCellY = -1.0f
        isDruggingCamera = false
    }

    private fun dropStaleNeuralLinkStart() {
        if (previousCtrlClicked != -1 && cellReplay.getCellIndex(nextStageTick, previousCtrlClicked) == null) {
            previousCtrlClicked = -1
        }
    }

    /**
     * Запись генома в файл. Тело в этот момент уже выращено в сущностях редактора,
     * поэтому раскладка считается прямо по ним (GenomeBaker.bakeGrown).
     */
    private fun saveCurrentGenome(genomeName: String) {
        val genome = DIGenomeEditorContainer.genomeBaker.bakeGrown(genomeName)

        // Выгрузка топологии для стенда физики. Здесь же, потому что момент тот
        // самый: тело выращено целиком и отработало последний тик, значит координаты
        // это реальная поза покоя. Путь к файлу уходит в лог.
        DIGenomeEditorContainer.bodyExport.exportToFile()

        saveGenome(genome, genomeName)
        // Теперь это свой файл: следующее сохранение под тем же именем — без вопроса (SaveGenomeDialog).
        editorSimulationSystem.savedFileName = genomeName
    }
}
