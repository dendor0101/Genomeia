package io.github.some_example_name.old.features.simulation

import io.github.some_example_name.old.core.ui.uiDensity
import com.badlogic.gdx.Gdx
import com.badlogic.gdx.graphics.Texture
import com.badlogic.gdx.math.Vector2
import com.badlogic.gdx.scenes.scene2d.Actor
import com.badlogic.gdx.scenes.scene2d.Stage
import com.badlogic.gdx.scenes.scene2d.ui.Image
import com.badlogic.gdx.scenes.scene2d.utils.ChangeListener
import com.badlogic.gdx.scenes.scene2d.utils.TextureRegionDrawable
import com.badlogic.gdx.utils.Align
import com.badlogic.gdx.utils.I18NBundle
import com.badlogic.gdx.utils.Scaling
import com.kotcrab.vis.ui.widget.VisDialog
import com.kotcrab.vis.ui.widget.VisLabel
import com.kotcrab.vis.ui.widget.VisTable
import com.kotcrab.vis.ui.widget.VisTextButton
import io.github.some_example_name.old.core.ui.STYLE_BEIGE
import io.github.some_example_name.old.core.ui.closeOnClickOutside
import io.github.some_example_name.old.core.ui.makeStyledButton
import io.github.some_example_name.old.core.ui.makeStyledSlider
import io.github.some_example_name.old.core.ui.renderModeSelectBox
import io.github.some_example_name.old.core.ui.setupTitleSize
import io.github.some_example_name.old.game.MyGame
import io.github.some_example_name.old.game.applyCustomFontMedium
import io.github.some_example_name.render.RenderMode

/**
 * Окно «Меню» экрана симуляции: всё, что раньше висело над миром рядом кнопок.
 *
 * Как и все окна экрана, само ничего не меняет: каждое действие уходит колбэком, а экран
 * превращает его в команду. Показывает то, что ему передали при открытии.
 *
 * [onSave] и [onSaveAndExit] — только у обычного мира: тест генома временный, из него
 * возвращаются в редактор, и [exitLabel] у него — «Назад в редактор».
 */
class SimulationMenuDialog(
    game: MyGame,
    bundle: I18NBundle,
    renderMode: RenderMode,
    targetUps: Int,
    maxSpeed: Boolean,
    exitLabel: String,
    onTargetUps: (Int) -> Unit,
    onMaxSpeed: (Boolean) -> Unit,
    onRenderMode: (RenderMode) -> Unit,
    onRestart: () -> Unit,
    onWorldSettings: () -> Unit,
    onSettings: () -> Unit,
    onSave: (() -> Unit)?,
    onSaveAndExit: (() -> Unit)?,
    onExit: () -> Unit
) : VisDialog(bundle.get("button.menu")) {

    private val textures = mutableListOf<Texture>()

    init {
        isModal = true
        isMovable = true
        setupTitleSize(game)

        val density = uiDensity
        val pad = 8f * density

        // --- Скорость: та же, что была в окне «Ускорить» ---
        val upsLabel = VisLabel(bundle.format("label.targetUps", targetUps))
        game.applyCustomFontMedium(upsLabel)
        val upsSlider = makeStyledSlider(1f, 1000f, 1f, false, textures).apply {
            value = targetUps.toFloat()
            addListener(object : ChangeListener() {
                override fun changed(event: ChangeEvent, actor: Actor?) {
                    onTargetUps(value.toInt())
                    upsLabel.setText(bundle.format("label.targetUps", value.toInt()))
                }
            })
        }
        val maxSpeedToggle = makeStyledButton(bundle.get("button.maxSpeed"), game, textures, toggle = true).apply {
            isChecked = maxSpeed
            onChange { onMaxSpeed(isChecked) }
        }

        // --- Шейдер мира ---
        val shaderLabel = VisLabel(bundle.get("label.renderMode"))
        game.applyCustomFontMedium(shaderLabel)
        val shaderSelect = renderModeSelectBox(selected = renderMode, onSelect = onRenderMode)

        val options = VisTable()
        options.pad(pad)
        options.defaults().growX().padBottom(pad)
        options.add(upsLabel).left().row()
        options.add(upsSlider).minWidth(0f).row()
        options.add(maxSpeedToggle).row()

        val shaderRow = VisTable()
        shaderRow.add(shaderLabel).left().row()
        shaderRow.add(shaderSelect).minWidth(0f).growX()
        options.add(shaderRow).padBottom(pad * 2).row()

        // --- Действия: окно закрывается до действия, чтобы не висело над новым экраном ---
        fun action(key: String, label: String = bundle.get(key), block: () -> Unit) {
            val button = makeStyledButton(label, game, textures).onChange { fadeOut(); block() }
            // Выход подсвечивает обучение в мире: «Назад в редактор».
            if (key == "button.exit") button.name = io.github.some_example_name.old.editor.tutorial.TutorialTargets.WORLD_EXIT
            options.add(button).row()
        }
        action("button.restart", block = onRestart)
        action("button.worldSettings", block = onWorldSettings)
        action("button.settings", block = onSettings)
        if (onSave != null) action("button.save", block = onSave)
        if (onSaveAndExit != null) action("button.saveAndExit", block = onSaveAndExit)
        action("button.exit", label = exitLabel, block = onExit)

        val scroll = com.badlogic.gdx.scenes.scene2d.ui.ScrollPane(options)
        scroll.setScrollingDisabled(true, false)
        contentTable.add(scroll).minSize(0f).grow()
        closeOnEscape()
        pack()
        centerWindow()
    }

    override fun getPrefWidth() = minOf(super.getPrefWidth(), Gdx.graphics.width * .96f)
    override fun getPrefHeight() = minOf(super.getPrefHeight(), Gdx.graphics.height * .96f)

    /** Окно ушло со сцены (закрыли, выбрали) — рамки кнопок больше не рисуются. */
    override fun remove(): Boolean {
        textures.forEach { it.dispose() }
        textures.clear()
        return super.remove()
    }

}

/**
 * Выбор инструмента — что делает касание мира. Всплывает под кнопкой инструмента, касание
 * мимо закрывает. Выбранный отмечен.
 */
class SimulationToolDialog(
    game: MyGame,
    bundle: I18NBundle,
    icons: HudIcons,
    current: SimulationTool,
    onSelect: (SimulationTool) -> Unit
) : VisDialog(bundle.get("tool.title")) {

    private val textures = mutableListOf<Texture>()

    init {
        isModal = true
        isMovable = false
        setupTitleSize(game)
        closeOnClickOutside()

        val density = uiDensity
        contentTable.pad(8f * density)
        contentTable.defaults().growX().padBottom(6f * density)

        for (tool in SimulationTool.entries) {
            val button = makeStyledButton(bundle.get(tool.labelKey), game, textures, toggle = true)
            button.isChecked = tool == current
            // Значок слева от подписи: в кнопке уже есть ячейка с надписью.
            val icon = Image(TextureRegionDrawable(icons.of(tool)).tint(STYLE_BEIGE)).apply { setScaling(Scaling.fit) }
            button.clearChildren()
            // Значок с высоту строки: шрифт кнопок зависит от экрана, а dp — нет.
            button.add(icon).size(maxOf(ICON_DP * density, button.label.prefHeight * 1.1f)).padRight(10f * density)
            button.add(button.label).left().growX()
            button.label.setAlignment(Align.left)
            button.onChange {
                fadeOut()
                if (tool != current) onSelect(tool)
            }
            contentTable.add(button).row()
        }
        pack()
    }

    /** Под кнопкой [anchor], правым краем по ней; не за край экрана. */
    fun showUnder(stage: Stage, anchor: Actor) {
        show(stage, null)
        val corner = anchor.localToStageCoordinates(Vector2(anchor.width, 0f))
        val gap = 6f * uiDensity
        val x = (corner.x - width).coerceIn(0f, (stage.width - width).coerceAtLeast(0f))
        val y = (corner.y - gap - height).coerceIn(0f, (stage.height - height).coerceAtLeast(0f))
        setPosition(x, y)
    }

    /** Окно ушло со сцены (закрыли, выбрали) — рамки кнопок больше не рисуются. */
    override fun remove(): Boolean {
        textures.forEach { it.dispose() }
        textures.clear()
        return super.remove()
    }

    private companion object {
        const val ICON_DP = 28f
    }
}

/** Ключ подписи инструмента в бандле. */
val SimulationTool.labelKey: String
    get() = when (this) {
        SimulationTool.SPAWN_CELL -> "tool.spawnCell"
        SimulationTool.SPAWN_FOOD -> "tool.spawnFood"
        SimulationTool.KILL_CELL -> "tool.killCell"
    }

/** Изменение кнопки, а не click: так срабатывает и клавиатура, и переключатель. */
private fun VisTextButton.onChange(action: () -> Unit): VisTextButton = apply {
    addListener(object : ChangeListener() {
        override fun changed(event: ChangeEvent, actor: Actor?) = action()
    })
}
