package io.github.some_example_name.old.features.editor.dialog

import io.github.some_example_name.old.editor.tutorial.TutorialSkill
import io.github.some_example_name.old.editor.tutorial.TutorialTargets
import io.github.some_example_name.old.features.editor.tutorialButton
import io.github.some_example_name.old.core.ui.hint
import com.kotcrab.vis.ui.widget.VisDialog
import com.kotcrab.vis.ui.widget.VisTable
import io.github.some_example_name.old.core.DIGameGlobalContainer.bundle
import io.github.some_example_name.old.core.DIGameGlobalContainer.game
import io.github.some_example_name.old.editor.di.DIGenomeEditorContainer.cellList
import io.github.some_example_name.old.editor.di.DIGenomeEditorContainer.cellPalette
import io.github.some_example_name.old.editor.entities.EditorCell
import io.github.some_example_name.old.editor.geometry.CellPlacement
import io.github.some_example_name.old.editor.system.ActionDialogSystem
import io.github.some_example_name.old.editor.undo_redo_commands.hasCellMutation
import io.github.some_example_name.old.features.editor.colorPickerDialog
import io.github.some_example_name.old.systems.genomics.genome.Action
import io.github.some_example_name.old.systems.physics.CollisionManager.Companion.PARTICLE_MAX_RADIUS
import io.github.some_example_name.old.core.ui.dp
import io.github.some_example_name.old.core.ui.globalVisTable
import io.github.some_example_name.old.core.ui.visLabel
import io.github.some_example_name.old.core.ui.visSelectBox
import io.github.some_example_name.old.core.ui.visSlider
import io.github.some_example_name.old.core.ui.visTable
import io.github.some_example_name.old.core.ui.visTextButton
import io.github.some_example_name.old.core.ui.setupTitleSize
import io.github.some_example_name.old.core.ui.dialogScroll
import io.github.some_example_name.old.core.ui.packToScreen
import io.github.some_example_name.old.core.ui.dialogMaxWidth
import io.github.some_example_name.old.core.ui.dialogMaxHeight
import io.github.some_example_name.old.core.ui.wrapIfNarrow
import com.badlogic.gdx.scenes.scene2d.ui.ScrollPane
import com.badlogic.gdx.graphics.Color
import kotlin.math.round

enum class ActionDialogType {
    DIVIDE,
    MUTATION,
    CHANGE_REMOVE
}

class ActionDialog(
    val clickedCell: EditorCell,
    val actionDialogType: ActionDialogType,
    newDividedCellPosition: Pair<Float, Float>? = null,
    /** Деление: самый крупный радиус дочери, для которого есть место; null — без ограничения. */
    maxChildRadius: Float? = null,
    val onDivide: ((Action) -> Unit)? = null,
    val onChange: ((Action) -> Unit)? = null,
    val onRemove: (() -> Unit)? = null,
    val onMutate: ((Action) -> Unit)? = null,
    val onCancelMutation: (() -> Unit)? = null,
) : VisDialog("${bundle.get("button.cellId")} ${clickedCell.id}"), CellDialog {

    override val actionSystem = ActionDialogSystem(actionDialogType, newDividedCellPosition, clickedCell)

    /** Верх слайдера радиуса: крупнее места для дочери нет. */
    private val radiusLimit = maxChildRadius ?: CellPlacement.CHILD_RADIUS_MAX

    /** Клетка «как будет выглядеть» (CellPreviewWidget); секции крутят на ней стрелку направления. */
    override var cellPreview: CellPreviewWidget? = null
        private set

    /** Прокрутка с содержимым: окно не больше экрана (core/ui/DialogFit.kt). */
    private lateinit var scroll: ScrollPane

    init {
        setupTitleSize(game)

        isModal = true
        isMovable = true
        val dialog = this

        val rootTable = globalVisTable {
            composeRoot(dialog)
        }

        scroll = dialogScroll(rootTable)
        contentTable.add(scroll).grow()

        closeOnEscape()

        packToScreen(scroll)
        centerWindow()
    }

    // Не больше экрана и после pack() из show() (core/ui/DialogFit.kt).
    override fun getPrefWidth() = kotlin.math.min(super.getPrefWidth(), dialogMaxWidth)
    override fun getPrefHeight() = kotlin.math.min(super.getPrefHeight(), dialogMaxHeight)

    private fun VisTable.composeRoot(dialog: ActionDialog) {
        var dynamicContent: VisTable? = null

        //Выбор типа клетки — из палитры редактора; свой тип клетки виден, даже если скрыт.
        val cellChoices = cellPalette.actionCellChoices(cellList, current = actionSystem.cellType)
        visSelectBox(
            items = cellChoices.map { it.name }.toTypedArray(),
            // Типа нет в списке — клетка от мода, которого нет; показывается первый.
            selectedIndex = cellChoices.indexOfFirst { it.key == actionSystem.cellType }.coerceAtLeast(0),
            onChange = { _, choice ->
                val fromCellType = actionSystem.cell
                val toCellType = cellChoices[choice]
                actionSystem.setUpDefaultActionData(fromCellType.key, toCellType.key)

                //Настройка угла, цвета и типа превью в зависимости от типа клетки
                if (fromCellType.isDirected && !toCellType.isDirected) {
                    cellPreview?.setAngle(null)
                } else if (!fromCellType.isDirected && toCellType.isDirected) {
                    cellPreview?.setAngle(actionSystem.angleParent)
                }
                cellPreview?.setCellType(toCellType.key)
                cellPreview?.setCellColor(actionSystem.getCellColor())

                //Перерисовка UI
                dynamicContent?.clearChildren()
                dynamicContent?.composeDynamic()
                dynamicContent?.invalidateHierarchy()
                dialog.packToScreen(scroll)
                dialog.centerWindow()
            }
        ) { left() }.hint(bundle.get("editor.hint.cellType")).also {
            // Проводник обучения подсвечивает список и нужный пункт по ключу (TutorialGuide).
            it.name = TutorialTargets.CELL_TYPE
            it.userObject = cellChoices.map { c -> c.key }
        }
        row()

        dynamicContent = visTable { }
        dynamicContent.composeDynamic()
        row()

        if (actionDialogType == ActionDialogType.DIVIDE || actionDialogType == ActionDialogType.CHANGE_REMOVE) {
            //Настройка радиуса клетки при делении
            // Место есть только под мелкую дочь — радиус по умолчанию сразу самый крупный
            // из помещающихся, иначе деление встало бы на место, посчитанное под другой.
            val defaultRadius = minOf(actionSystem.action.radius ?: PARTICLE_MAX_RADIUS, radiusLimit)
            if (defaultRadius != (actionSystem.action.radius ?: PARTICLE_MAX_RADIUS)) {
                actionSystem.action = actionSystem.action.copy(radius = defaultRadius)
            }
            val radiusLabel = visLabel("${bundle.get("button.radius")}: $defaultRadius", font = game.extraLargeFont).hint(bundle.get("editor.hint.radius"))
            row()
            // Место только под самую мелкую — выбирать нечего, а слайдер с равными краями
            // делит на ноль, рисуя ползунок.
            if (radiusLimit > CellPlacement.CHILD_RADIUS_MIN) {
                visSlider(
                    CellPlacement.CHILD_RADIUS_MIN, radiusLimit, CellPlacement.CHILD_RADIUS_STEP, value = defaultRadius,
                    onValueChange = {
                        val radius = round(it * 100f) / 100f
                        actionSystem.action = actionSystem.action.copy(radius = radius)
                        radiusLabel.setText("${bundle.get("button.radius")}: $radius")
                    }) { growX().expandX() }.hint(bundle.get("editor.hint.radius"))
                row()
            }
        }

        visTable {
            if (actionDialogType == ActionDialogType.MUTATION) {
                //Как сейчас выглядит клетка в текущем тике
                val cellType = clickedCell.actual?.cellType ?: throw Exception("actual cellType can't be null")
                visCellPreview(
                    cellTypeKey = cellType,
                    cellColor = clickedCell.actual.color ?: Color.WHITE,
                    angle = if (cellList.byKey(cellType).isDirected) {
                        actionSystem.angleParent + (clickedCell.angleDirected ?: 0f)
                    } else null
                ).hint(bundle.get("editor.hint.previewNow"))

                visLabel("->", font = game.extraLargeFont)
            }

            //Как будет вылгядеть клетка после создания при divide
            // ДЕЛЕНИЕ БЕЗ ЦВЕТА — БЕЛАЯ КЛЕТКА, а не падение (09.12, itch-6, веб: окно «изменить/удалить» у ещё не
            // родившейся клетки Octopod падало «color is null»). У такой клетки нет actual, а в делении геномов из
            // игры и старых файлов цвета может не быть: мир (DivideManager) и редактор (EditorRenderSystem) тогда
            // рисуют её белой — окно показывает то же самое.
            cellPreview = visCellPreview(
                cellTypeKey = actionSystem.cellType,
                cellColor = actionSystem.action.color ?: clickedCell.actual?.color ?: Color.WHITE,
                angle = if (actionSystem.isDirected) actionSystem.angleParent + actionSystem.angleDirected else null
            ).hint(bundle.get("editor.hint.preview"))
        }
        row()

        if (actionDialogType == ActionDialogType.MUTATION) {
            //Текст списка изменений в следствии mutation
            // С переносом: строка «формула: было -> стало» бывает шире экрана телефона. Ширину подписи
            // задаёт окно (growX), сама она в ширину окна не тянет.
            visLabel(text = actionSystem.makeMutateList(), font = game.largeFont) { left().padLeft(8.dp()).growX() }
                .also { it.wrap = true }
                .hint(bundle.get("editor.hint.mutateList"))
            row()
        }

        visTable {
            //Цвет клетки и кнопки action
            visTextButton(bundle.get("button.chooseCellColorDialog"), onClick = {
                stage.colorPickerDialog(
                    initColor = actionSystem.action.color ?: clickedCell.actual?.color ?: Color.WHITE,
                    onFinished = {
                        actionSystem.action = actionSystem.action.copy(color = it)
                        cellPreview?.setCellColor(it)
                    }
                )
            }).hint(bundle.get("editor.hint.cellColor")).tutorialButton(TutorialSkill.CELL_COLOR, TutorialTargets.CELL_COLOR)

            visTextButton(
                text = when (actionDialogType) {
                    ActionDialogType.DIVIDE -> bundle.get("button.divide")
                    ActionDialogType.MUTATION -> bundle.get("button.mutate")
                    ActionDialogType.CHANGE_REMOVE -> bundle.get("button.change")
                },
                onClick = {
                    when (actionDialogType) {
                        ActionDialogType.DIVIDE -> { onDivide?.invoke(actionSystem.action) }
                        ActionDialogType.MUTATION -> {
                            if (clickedCell.mutate != actionSystem.action && actionSystem.action != Action()) {
                                println(actionSystem.action)
                                onMutate?.invoke(actionSystem.action)
                            }
                        }
                        ActionDialogType.CHANGE_REMOVE -> {
                            if (clickedCell.divide != actionSystem.action) {
                                onChange?.invoke(actionSystem.action)
                            }
                        }
                    }
                    fadeOut()
                }
            ).hint(
                bundle.get(
                    when (actionDialogType) {
                        ActionDialogType.DIVIDE -> "editor.hint.divide"
                        ActionDialogType.MUTATION -> "editor.hint.mutate"
                        ActionDialogType.CHANGE_REMOVE -> "editor.hint.change"
                    }
                )
            ).let {
                when (actionDialogType) {
                    ActionDialogType.DIVIDE -> it.tutorialButton(TutorialSkill.DIVIDE, TutorialTargets.DIVIDE)
                    ActionDialogType.MUTATION -> it.tutorialButton(TutorialSkill.MUTATE, TutorialTargets.MUTATE)
                    ActionDialogType.CHANGE_REMOVE -> it.also { b -> b.name = TutorialTargets.CHANGE }
                }
            }

            if (actionDialogType == ActionDialogType.CHANGE_REMOVE) {
                visTextButton(
                    text = bundle.get("button.remove"),
                    onClick = {
                        onRemove?.invoke()
                        fadeOut()
                    }
                ).hint(bundle.get("editor.hint.remove")).tutorialButton(TutorialSkill.CHANGE_REMOVE, TutorialTargets.REMOVE)
            }
        }.wrapIfNarrow() // три кнопки в строку шире узкого экрана телефона

        //Отмена мутации — отдельной строкой под кнопками и только если на этой стадии
        //клетка действительно мутирует
        if (actionDialogType == ActionDialogType.MUTATION && clickedCell.mutate.hasCellMutation()) {
            row()
            visTextButton(
                text = bundle.get("button.cancelMutation"),
                onClick = {
                    onCancelMutation?.invoke()
                    fadeOut()
                }
            ) { center() }.hint(bundle.get("editor.hint.cancelMutation"))
                .tutorialButton(TutorialSkill.CHANGE_REMOVE, TutorialTargets.CANCEL_MUTATION)
        }
    }

    /** Свои настройки выбранного типа клетки — его секции сверху вниз (Cell.editorSections). */
    private fun VisTable.composeDynamic() {
        for (section in actionSystem.cell.editorSections()) {
            with(section) { compose(this@ActionDialog) }
        }
    }
}
