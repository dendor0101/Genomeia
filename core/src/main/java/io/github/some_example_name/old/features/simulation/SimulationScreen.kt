package io.github.some_example_name.old.features.simulation

import io.github.some_example_name.old.core.FormFactor
import io.github.some_example_name.old.core.PlatformTuning
import io.github.some_example_name.old.core.ui.uiDensity
import io.github.some_example_name.old.features.settings.UserPreferences
import com.badlogic.gdx.Application
import com.badlogic.gdx.Gdx
import com.badlogic.gdx.Input
import com.badlogic.gdx.Screen
import com.badlogic.gdx.graphics.Color
import com.badlogic.gdx.graphics.GL20
import com.badlogic.gdx.graphics.OrthographicCamera
import com.badlogic.gdx.graphics.Texture
import com.badlogic.gdx.graphics.g2d.BitmapFont
import com.badlogic.gdx.graphics.g2d.SpriteBatch
import com.badlogic.gdx.graphics.g2d.TextureRegion
import com.badlogic.gdx.graphics.glutils.ShapeRenderer
import com.badlogic.gdx.math.Matrix4
import com.badlogic.gdx.math.Vector2
import com.badlogic.gdx.scenes.scene2d.Actor
import com.badlogic.gdx.scenes.scene2d.InputEvent
import com.badlogic.gdx.scenes.scene2d.Stage
import com.badlogic.gdx.scenes.scene2d.Touchable
import com.badlogic.gdx.scenes.scene2d.actions.Actions
import com.badlogic.gdx.scenes.scene2d.ui.Button
import com.badlogic.gdx.scenes.scene2d.ui.Label
import com.badlogic.gdx.scenes.scene2d.ui.Table
import com.badlogic.gdx.scenes.scene2d.utils.ClickListener
import com.badlogic.gdx.utils.Align
import com.badlogic.gdx.utils.viewport.ScreenViewport
import com.kotcrab.vis.ui.VisUI
import com.kotcrab.vis.ui.widget.VisDialog
import com.kotcrab.vis.ui.widget.VisLabel
import com.kotcrab.vis.ui.widget.VisTextButton
import io.github.some_example_name.old.bug.BugReplay
import io.github.some_example_name.old.commands.insidePlacementBounds
import io.github.some_example_name.old.bug.ReplayTarget
import io.github.some_example_name.old.commands.GameCommand
import io.github.some_example_name.old.commands.GoBack
import io.github.some_example_name.old.commands.GoGenomeEditor
import io.github.some_example_name.old.commands.GoMenu
import io.github.some_example_name.old.commands.GoReplace
import io.github.some_example_name.old.commands.GoSettings
import io.github.some_example_name.old.commands.GoTutorialContinue
import io.github.some_example_name.old.editor.tutorial.TutorialSession
import io.github.some_example_name.old.editor.tutorial.TutorialTargets
import io.github.some_example_name.old.features.editor.TutorialHighlight
import io.github.some_example_name.old.features.editor.TutorialPanel
import io.github.some_example_name.old.commands.Menu
import io.github.some_example_name.old.commands.PlayerCommand
import io.github.some_example_name.old.core.ui.ConfirmDialog
import io.github.some_example_name.old.core.ui.KeyboardFocus
import io.github.some_example_name.old.core.DIGameGlobalContainer
import io.github.some_example_name.old.core.DISimulationContainer
import io.github.some_example_name.old.core.DISimulationContainer.simulationData
import io.github.some_example_name.old.commands.aliveIn
import io.github.some_example_name.old.core.ui.CameraControl
import io.github.some_example_name.old.core.ui.STYLE_BEIGE
import io.github.some_example_name.old.core.ui.dp
import io.github.some_example_name.old.core.ui.h
import io.github.some_example_name.old.core.ui.showDebugFilterDialog
import io.github.some_example_name.old.core.ui.hint
import io.github.some_example_name.old.core.ui.keepWindowsOnScreen
import io.github.some_example_name.old.core.ui.makeStyledButton
import io.github.some_example_name.old.core.ui.makeStyledIconButton
import io.github.some_example_name.old.core.ui.makeStyledNP
import io.github.some_example_name.old.core.ui.setupTitleSize
import io.github.some_example_name.old.core.ui.w
import io.github.some_example_name.old.features.editor.GenomeEditorCaller
import io.github.some_example_name.old.features.settings.GlobalSettings
import io.github.some_example_name.old.features.worldeditor.WorldSpec
import io.github.some_example_name.old.features.levels.dialogs.LevelFailDialog
import io.github.some_example_name.old.game.applyCustomFont
import io.github.some_example_name.old.game.applyCustomFontMedium
import io.github.some_example_name.old.systems.genomics.library.GenomeCatalog
import io.github.some_example_name.old.systems.logic.LevelHud
import io.github.some_example_name.old.systems.logic.LevelRules
import io.github.some_example_name.old.systems.simulation.ControllerKeys
import io.github.some_example_name.render.RenderMode

class SimulationScreen(
    /** Рецепт мира из редактора. null — мир не из редактора (тест генома). */
    val world: WorldSpec?,
    val genomeName: String?,
    /** Слот сохранённого мира: мир загружается из него, см. MapSave. */
    val savedWorld: String? = null,
    /** Испытание генома из редактора: стадия редактора, на которую вернёт выход (GoSimulation.editorTick). */
    private val editorTick: Int = 0
) : Screen, ReplayTarget, GenomeEditorCaller {

    private val simulationSystem = DISimulationContainer.simulationSystem
    private val renderSystem = DISimulationContainer.renderSystem
    private val userCommandManager = DISimulationContainer.userCommandManager

    private val camera = OrthographicCamera().apply { setToOrtho(false, w, h) }
    // Слежение за выбранной клеткой меняет камеру уже после отрисовки мира.
    private val displayedCamera = OrthographicCamera()

    /**
     * Все кнопки экрана — через неё. Сам экран состояние не меняет: он собирает команду
     * из нажатия и показывает результат, см. GameCommand.
     */
    private val viewModel = SimulationViewModel(
        genomeName = genomeName,
        world = world,
        savedWorld = savedWorld,
        camera = camera
    )

    val cameraControl = CameraControl(
        camera = camera,
        inputCamera = displayedCamera,
        zoom = 0.08f,
        // Центр мира ставится в show(), когда размер сетки уже взят из мира.
        onTouchDown = { x, y, isLeft ->
            if (!levelMessageOpen(hint = false)) {
                viewModel.pushWorldCommand(PlayerCommand.TouchDown(x, y, isLeft, renderSystem.displayedCellAt(x, y)))
            }
        },
        onTap = ::onWorldTap,
        onMiddleClick = ::markCellAt,
        onFling = {
            userCommandManager.push(PlayerCommand.StopDrag)
        },
        onPan = { x, y, dx, dy ->
            if (userCommandManager.grabbedParticleIndex != -1) {
                userCommandManager.push(
                    PlayerCommand.Drag(x, y, dx, dy)
                )
            } else {
                viewModel.handle(SimulationIntent.MoveCamera(dx, dy))
            }
        },
        onZoom = { zoom, x, y ->
            viewModel.handle(SimulationIntent.ZoomCamera(zoom, x, y))
        }
    )

    private lateinit var spriteBatch: SpriteBatch
    private lateinit var font: BitmapFont
    private lateinit var stage: Stage
    private lateinit var root: Table
    /** Цель уровня: текст цели и прогресс. Отдельно от root — root пересобирается кнопками. */
    private lateinit var levelHud: Table
    /** Подложка HUD: своя текстура, у неё своя жизнь — rebuildMenu её не трогает. */
    private val levelHudTextures = mutableListOf<Texture>()
    private var levelHudSnapshot = LevelHud()
    private var levelDestination: Pair<Float, Float>? = null
    /** Зона старта из LevelInfo: x, y, радиус. Сравнивается, чтобы не пересобирать HUD зря. */
    private var levelSpawn: Triple<Float, Float, Float>? = null
    /** Что рисует LevelOverlay: свои метки уровня плюс точка назначения из LevelInfo. */
    private var overlayHud = LevelHud()
    /** Окно провала показано: второй раз за заход его не открываем. */
    private var failShown = false
    /** Пауза, которую поставил сам уровень (popup с pause), а не игрок. */
    private var pausedByReading = false
    private lateinit var fontMatrix: Matrix4
    private lateinit var shapeRenderer: ShapeRenderer

    /** Экран уже уничтожен: кадр после dispose не должен трогать освобождённый SpriteBatch. */
    private var disposed = false

    private var currentScreenWidth = 0
    private var currentScreenHeight = 0

    private val extraTextures = mutableListOf<Texture>()
    private lateinit var icons: HudIcons

    /** Кнопка паузы: эффект ViewModel поправляет её отметку. Пересоздаётся в rebuildMenu. */
    private var pauseButton: Button? = null

    /** Открытая панель «Настройки мира» или null. Лежит на сцене отдельно от [root]. */
    private var worldPanel: WorldSettingsPanel? = null

    /** Что показывает панель настроек мира — живёт дольше самой панели, см. openWorldSettings. */
    private var rulesView: WorldRulesView? = null

    /**
     * Самая верхняя из кнопок внизу экрана: над ней рисуется текст угла (FPS, UPS…), чтобы
     * не ложиться на кнопки ни при каком размере окна.
     */
    private var bottomAnchor: Actor? = null
    private val anchorTop = Vector2()

    /**
     * Мир уже построен. Экран показывается второй раз, когда игрок возвращается из
     * редактора генома или настроек, открытых поверх мира: тогда мир не строится заново.
     */
    private var isStarted = false

    /** Снять паузу, когда игрок вернётся (из настроек): ставил её не он, а уход с экрана. */
    private var resumeOnReturn = false

    /** «Сохранить и выйти»: выйти, как только мир сохранится. */
    private var exitAfterSave = false

    /**
     * Последнее состояние клавиш контроллера НА КЛАВИАТУРЕ. Команда уходит только при
     * смене состояния: опрос идёт каждый кадр, а журналу нужно нажатие, а не кадр.
     */
    private val keyboardKeys = BooleanArray(ControllerKeys.KEY_CODES.size)

    // --- Обучение в мире (TutorialSession): испытание готовой рыбки. Без обучения всё это null. ---
    private var tutorialPanel: TutorialPanel? = null
    private var tutorialBridge: Actor? = null
    private var tutorialHighlight: TutorialHighlight? = null
    private var onTutorialChanged: (() -> Unit)? = null

    /** Панель, мост ввода и подсветка обучения, если оно идёт в мире. Зовётся раз, при первом показе. */
    private fun startTutorial() {
        val tutorial = TutorialSession.tutorial
        if (!TutorialSession.inWorld || tutorial == null) return
        val panel = TutorialPanel(
            tutorial = tutorial,
            onNext = { viewModel.handle(SimulationIntent.TutorialNextStep) },
            // Последний шаг обучения — в редакторе: «Завершить» здесь не бывает.
            onFinish = {}
        )
        tutorialPanel = panel
        val onChanged = { panel.refresh() }
        onTutorialChanged = onChanged
        tutorial.onChanged = onChanged
        tutorialBridge = panel.inputBridge.also(stage::addActor)
        val guide = WorldTutorialGuide(tutorial)
        tutorialHighlight = TutorialHighlight(guide::target, camera = null).also(stage::addActor)
    }

    override fun show() {
        if (isStarted) {
            returnFromScreenOnTop()
            return
        }
        isStarted = true
        disposed = false

        viewModel.loadGenomes()
        viewModel.onEffect = ::applyEffect

        spriteBatch = SpriteBatch()
        stage = Stage(ScreenViewport())
        fontMatrix = Matrix4()
        shapeRenderer = ShapeRenderer()

        Gdx.input.inputProcessor = cameraControl.getInputMultiplexer(stage)

        font = BitmapFont()
        // Масштабируем шрифт симуляционной информации под DPI (density)
        // Это обеспечивает корректный размер текста при любом разрешении/DPI
        font.data.setScale(uiDensity)

        icons = HudIcons()
        renderSystem.showDebugInfo = GlobalSettings.SHOW_DEBUG_INFO

        root = Table()
        root.setFillParent(true)
        stage.addActor(root)

        // HUD уровня (цель и прогресс) — полоса под панелью кнопок. Своя подложка, а не
        // голая надпись: мир под ней яркий, и бежевый текст на траве не читается.
        levelHud = Table().apply { isVisible = false }
        levelHud.background = makeStyledNP(HUD_FILL, HUD_BORDER, levelHudTextures)

        startTutorial()
        rebuildMenu()
        currentScreenWidth = Gdx.graphics.width
        currentScreenHeight = Gdx.graphics.height

        renderSystem.create(
            fontMatrix = fontMatrix,
            spriteBatch = spriteBatch,
            font = font,
            shapeRenderer = shapeRenderer,
            camera = camera
        )

        // Построение мира и запуск потока симуляции — в ViewModel, см. startWorld.
        // Очередь окон прошлой сессии не должна переезжать в этот мир (окно, поставленное
        // перед победой, иначе всплывало первым в следующем запуске).
        DIGameGlobalContainer.luaEnv.env.resetPopups()
        val started = viewModel.startWorld()
        // Кнопки собраны выше, с паузой прежнего мира, а новый мир её снимает (startWorld).
        applyEffect(SimulationEffect.PauseChanged)
        // Размер сетки известен только теперь: его задаёт рецепт или сохранение мира.
        camera.position.set(DISimulationContainer.gridWidth / 2f, DISimulationContainer.gridHeight / 2f, 0f)
        camera.update()
        if (!started) showLoadError()
    }

    /**
     * Вернулись с экрана, открытого поверх мира (редактор генома, настройки). Мир стоял под
     * ним на паузе и строиться заново не должен. Возвращаются ввод и рендер; вёрстку
     * пересоберёт resize, который Game.setScreen зовёт сразу после show: пока игрока не
     * было, могли смениться и размер окна, и язык.
     */
    private fun returnFromScreenOnTop() {
        Gdx.input.inputProcessor = cameraControl.getInputMultiplexer(stage)
        // Рендер мира один на всю игру, и редактор генома мог перенастроить его под себя.
        renderSystem.create(
            fontMatrix = fontMatrix,
            spriteBatch = spriteBatch,
            font = font,
            shapeRenderer = shapeRenderer,
            camera = camera
        )
        renderSystem.showDebugInfo = GlobalSettings.SHOW_DEBUG_INFO
        currentScreenWidth = 0
        currentScreenHeight = 0
        if (resumeOnReturn) {
            resumeOnReturn = false
            viewModel.handle(SimulationIntent.SetPaused(false))
        }
    }

    private fun showLoadError() {
        val game = DIGameGlobalContainer.game
        val bundle = DIGameGlobalContainer.bundle
        VisDialog(bundle.get("dialog.worlds")).apply {
            isModal = true
            setupTitleSize(game)
            val message = VisLabel(bundle.get("label.loadFailed"))
            game.applyCustomFontMedium(message)
            contentTable.add(message).pad(16f * uiDensity)
            closeOnEscape()
            pack()
            centerWindow()
        }.show(stage)
    }

    override fun replay(command: GameCommand): Boolean {
        if (command !is SimulationIntent) return false
        viewModel.handle(command)
        return true
    }

    override fun onReplayFinished() = applyEffect(SimulationEffect.PauseChanged)

    override fun saveWorldForReplay(slot: String, done: (String?) -> Unit): Boolean {
        viewModel.saveWorldForReplay(slot, done)
        return true
    }

    /** Вёрстка того, что попросила ViewModel. */
    private fun applyEffect(effect: SimulationEffect) {
        when (effect) {
            SimulationEffect.RebuildMenu -> rebuildMenu()

            SimulationEffect.PauseChanged -> pauseButton?.isChecked = viewModel.isPaused

            // Значок кнопки инструмента — нынешний инструмент.
            SimulationEffect.ToolChanged -> rebuildMenu()

            is SimulationEffect.WorldSaved -> onWorldSaved(effect.success)
        }
    }

    private fun onWorldSaved(success: Boolean) {
        showToast(if (success) "label.saved" else "label.saveFailed")
        if (!exitAfterSave) return
        exitAfterSave = false
        // Выходим только с сохранённым миром: упало — игрок остаётся и видит ошибку.
        // Не сразу, а следующим кадром: сохранение заканчивается внутри отрисовки мира,
        // а выход освобождает этот экран.
        if (success) Gdx.app.postRunnable { exit() }
    }

    /** Средняя кнопка отмечает клетку показанного кадра. Метаданные читаются между тиками. */
    private fun markCellAt(x: Float, y: Float) {
        val c = DISimulationContainer
        val target = renderSystem.displayedCellAt(x, y)
        val found = simulationSystem.betweenTicks {
            if (!target.aliveIn(c.cellEntity)) null else {
                val cell = target.index
                intArrayOf(cell, target.generation, c.cellEntity.organIndex[cell], c.cellEntity.cellGenomeId[cell])
            }
        }
        viewModel.handle(
            if (found == null) SimulationIntent.MarkCell(x, y, -1, 0, -1, -1)
            else SimulationIntent.MarkCell(x, y, found[0], found[1], found[2], found[3])
        )
    }

    /**
     * ОКНО УРОВНЯ ОТКРЫТО — МИР СТОИТ (LogicEnv.popup ждёт закрытия), и касание мира ничего бы не сделало: оно встало бы
     * в очередь до тика, а тика нет. 09.12, отчёт ff1dfb3ab01d (itch-7, веб, уровень Fat во второй раз): игрок не закрыл
     * вводные окна и 15 раз касался мира — «my cells are not spawning even after doing everything correctly». Теперь
     * касание не принимается, а [hint] — надпись «Сначала закройте сообщение» (решение автора 09.12). Только вид: до
     * команды, в журнал ничего не идёт.
     */
    private var closeMessageToast: Actor? = null
    private fun levelMessageOpen(hint: Boolean): Boolean {
        if (!DISimulationContainer.simulationData.isLevel || !DIGameGlobalContainer.luaEnv.env.isPopupOpen) return false
        if (hint && closeMessageToast?.stage == null) closeMessageToast = showToast("level.closeMessage")
        return true
    }

    private fun onWorldTap(x: Float, y: Float, isLeft: Boolean) {
        if (levelMessageOpen(hint = true)) return
        val target = renderSystem.displayedCellAt(x, y)
        // Решается здесь, при создании команды: в запись сессии уходит уже итоговое действие.
        when (val tool = viewModel.tool) {
            SimulationTool.KILL_CELL -> viewModel.pushWorldCommand(PlayerCommand.KillCell(x, y, target))
            SimulationTool.SPAWN_CELL, SimulationTool.SPAWN_FOOD -> {
                // «Еда» меняет кнопки местами: левая сыплет еду, правая ставит организм.
                val putOrganism = tool == SimulationTool.SPAWN_CELL
                val tap = PlayerCommand.Tap(x, y, isLeftButton = if (isLeft) putOrganism else !putOrganism, target = target)
                viewModel.handle(SimulationIntent.TapWorld(tap))
                val grid = DISimulationContainer.gridManager
                if (tap.isLeftButton && !insidePlacementBounds(x, y, grid.gridWidth, grid.gridHeight)) {
                    placementHint("genome.outsideMap")
                }
            }
        }
    }

    /** Из редактора, открытого кнопкой «Создать новый геном», вернулись с сохранённым геномом. */
    override fun onGenomeSaved(fileName: String) {
        viewModel.handle(SimulationIntent.UseSavedGenome(fileName))
        // Геном сделан, чтобы сразу его посадить: мир идёт дальше. Вышел из редактора без
        // сохранения («Назад в мир») — мир остаётся на паузе, см. openOnTop.
        viewModel.handle(SimulationIntent.SetPaused(false))
        // Кнопки уже пересобраны при возвращении на экран — с паузой, какой она была до этого.
        applyEffect(SimulationEffect.PauseChanged)
    }

    /**
     * Через менеджер, а не game.screen = ...: иначе переход не виден журналу, а стек
     * остаётся от прошлого маршрута — «Назад» в меню уводило бы туда, откуда игрок уже вышел.
     */
    private fun exit() {
        DIGameGlobalContainer.navigationCommandsManager.performCommand(
            if (simulationSystem.simulationData.isLevel) {
                // Уровень открыт из кампании или редактора уровней — туда и возвращаемся.
                GoBack
            } else if (genomeName == null) {
                GoReplace(GoMenu)
            } else if (TutorialSession.inWorld) {
                // Испытание в обучении: назад — в редактор обучения, с испытанным геномом и на той же стадии (после
                // готовой рыбки — с новой зиготой, это решает шаг: GoTutorialContinue).
                GoReplace(GoTutorialContinue(genomeName.replace(".json", ""), editorTick))
            } else {
                GoReplace(GoGenomeEditor(genomeName.replace(".json", ""), editorTick))
            }
        )
    }

    /**
     * Экран поверх мира (редактор генома, настройки). Мир на это время встаёт: его не
     * видно, а на телефоне он ещё и жёг бы батарею в фоне. [resume] — снять паузу по
     * возвращении (настройки). Из редактора паузу снимает только сохранённый геном
     * ([onGenomeSaved]); вернулся без него — мир ждёт игрока на паузе.
     */
    private fun openOnTop(command: Menu, resume: Boolean) {
        resumeOnReturn = resume && !viewModel.isPaused
        viewModel.handle(SimulationIntent.SetPaused(true))
        DIGameGlobalContainer.navigationCommandsManager.performCommand(command)
    }

    /**
     * «Сохранить»: имя мира, а если под ним лежит другой мир — вопрос, перезаписать ли.
     * Оба окна только спрашивают; сохраняет команда SaveWorld с уже решённым именем.
     */
    private fun showSaveDialog(exitAfter: Boolean) {
        val bundle = DIGameGlobalContainer.bundle
        fun save(name: String) {
            exitAfterSave = exitAfter
            viewModel.handle(SimulationIntent.SaveWorld(name))
        }
        lateinit var dialog: SaveWorldDialog
        dialog = SaveWorldDialog(viewModel.suggestedSaveName(bundle.get("map.defaultName"))) { name ->
            if (!viewModel.wouldOverwrite(name)) {
                dialog.fadeOut()
                save(name)
                return@SaveWorldDialog
            }
            ConfirmDialog(
                title = bundle.get("dialog.saveWorld"),
                message = bundle.format("label.overwriteMap", name),
                confirm = bundle.get("button.overwrite"),
                cancel = bundle.get("button.otherName"),
                onConfirm = {
                    dialog.fadeOut()
                    save(name)
                },
                onCancel = { dialog.editName() }
            ).show(stage)
        }
        dialog.show(stage)
    }

    private var lastPlacementHint: Actor? = null
    private val toastTextures = mutableListOf<Texture>()
    private val toastBackground by lazy {
        makeStyledNP(TOAST_FILL, Color(STYLE_BEIGE).also { it.a = 0.65f }, toastTextures)
    }

    private fun placementHint(key: String, name: String? = null) {
        lastPlacementHint?.remove()
        lastPlacementHint = showToast(key, name)
    }

    private fun showToast(key: String, name: String? = null): Actor {
        val game = DIGameGlobalContainer.game
        val text = DIGameGlobalContainer.bundle.get(key)
        val label = VisLabel(if (name == null) text else "$name\n$text")
        game.applyCustomFontMedium(label)
        label.setAlignment(Align.center)
        val density = uiDensity
        // Сцена экрана, а не таблицы: у ещё не добавленной таблицы своей сцены нет.
        val screenStage = stage
        val toast = Table().apply {
            background = toastBackground
            touchable = Touchable.disabled
            val maxWidth = (screenStage.width - 48f * density).coerceAtLeast(1f)
            val labelWidth = label.prefWidth.coerceAtMost(maxWidth)
            label.setWrap(true)
            add(label).width(labelWidth).pad(8f * density, 16f * density, 8f * density, 16f * density)
            pack()
            setPosition((screenStage.width - width) / 2f, screenStage.height - height - (HUD_BUTTON_DP + 24f) * density)
            addAction(Actions.sequence(Actions.delay(if (name == null) 1.5f else 3f), Actions.fadeOut(0.4f), Actions.removeActor()))
        }
        screenStage.addActor(toast)
        return toast
    }

    override fun render(delta: Float) {
        if (disposed) return
        if(renderSystem.mode==RenderMode.TISSUE_MAP){
            viewModel.restoreOpticalPreferences()
            UserPreferences.flushOptical(delta)
        }
        // Пока игрок печатает (окно отчёта, поле ввода), клавиатура — его тексту, а не игре:
        // иначе «в» в описании бага — это клавиша D, а «н» — Y. Нажатые клавиши при этом
        // отпускаются, чтобы не залипли.
        val typing = KeyboardFocus.isTyping(stage)
        if (FormFactor.isDesktopLike) {
            for (i in ControllerKeys.KEY_CODES.indices) {
                val pressed = !typing && Gdx.input.isKeyPressed(ControllerKeys.KEY_CODES[i])
                if (pressed != keyboardKeys[i]) {
                    keyboardKeys[i] = pressed
                    viewModel.handle(SimulationIntent.SetControllerKey(i, pressed))
                }
            }
        }

        // Без своего потока симуляции (веб) тики, которым пришло время, идут здесь: после
        // ввода этого кадра и до рисования. С потоком — ничего не делает.
        simulationSystem.frame()

        // Фон здесь не важен ни в одном режиме: реалистичный закрывает экран постпроцессом,
        // а отладочный и ностальгический рисуют свой фон сами — он часть их рисунка.
        // Раньше под отладкой здесь заливался бежевый: тогда отладка рисовала клетки прямо
        // поверх очищенного экрана.
        Gdx.gl.glClearColor(0.0f, 0.0f, 0.0f, 1f)
        Gdx.gl.glClear(GL20.GL_COLOR_BUFFER_BIT)

        shapeRenderer.projectionMatrix = camera.combined
        displayedCamera.invProjectionView.set(camera.invProjectionView)

        // Вёрстка с прошлого кадра: сцена в пикселях экрана (ScreenViewport), поэтому верх
        // кнопки в координатах сцены — это и есть высота над нижним краем в пикселях.
        renderSystem.textBottom = bottomAnchor?.let { it.localToStageCoordinates(anchorTop.set(0f, it.height)).y } ?: 0f

        updateLevelHud()
        syncReadingPause()
        checkLevelFail()
        // Окна уровня показываем здесь, на потоке рендера: скрипт кладёт их в очередь
        // через postRunnable, а show() трогает сцену.
        DIGameGlobalContainer.luaEnv.env.pumpPopups()
        // popup/провал могли выполнить GoBack и уничтожить этот экран прямо в кадре.
        if (disposed) return

        renderSystem.render()
        LevelOverlay.draw(shapeRenderer, camera, overlayHud)

        // Окна добавляются на сцену позже — мост панели обучения и подсветка поднимаются над ними.
        tutorialBridge?.toFront()
        tutorialHighlight?.toFront()
        stage.act(Gdx.graphics.deltaTime)
        // Кнопка «Меню»/провал в stage.act могла выполнить GoReplace/GoBack и уничтожить
        // экран; scene2d тогда уже освобождён, рисовать его нельзя.
        if (disposed) return
        stage.draw()

        // Z — ПЕРЕКЛЮЧАТЕЛЬ, а с Ctrl/Cmd — не трогать (09.12, отчёт 67b4e444f6c8: игрок нажал Ctrl+Z, как «отменить», —
        // интерфейс пропал, следующие нажатия снова только прятали его, а о клавише Y он не знал; игру пришлось
        // перезапустить). Что сделать — решается здесь, до команды: в журнал идёт SetUiVisible уже со значением.
        val withModifier = Gdx.input.isKeyPressed(Input.Keys.CONTROL_LEFT) || Gdx.input.isKeyPressed(Input.Keys.CONTROL_RIGHT) ||
            Gdx.input.isKeyPressed(Input.Keys.SYM)
        if (!typing && !withModifier && Gdx.input.isKeyJustPressed(Input.Keys.Z)) {
            viewModel.handle(SimulationIntent.SetUiVisible(!viewModel.isUiVisible))
        }
        if (!typing && Gdx.input.isKeyJustPressed(Input.Keys.Y)) {
            viewModel.handle(SimulationIntent.SetUiVisible(true))
        }

    }

    override fun resize(width: Int, height: Int) {
        if (disposed) return
        if (width == currentScreenWidth && height == currentScreenHeight) return

        stage.viewport.update(width, height, true)

        camera.viewportWidth = width.toFloat()
        camera.viewportHeight = height.toFloat()
        camera.update()

        font.data.setScale(uiDensity)

        renderSystem.resize(width, height)
        val uiProjection = fontMatrix.setToOrtho2D(
            0f,
            0f,
            Gdx.graphics.width.toFloat(),
            Gdx.graphics.height.toFloat()
        )
        spriteBatch.projectionMatrix = uiProjection

        currentScreenWidth = width
        currentScreenHeight = height
        tutorialPanel?.resize()
        rebuildMenu()
        // Размер панели настроек мира — от окна: открытая строится заново, с той же вкладкой.
        val view = rulesView
        if (worldPanel != null && view != null) showWorldPanel(view)
        stage.keepWindowsOnScreen()
    }

    override fun pause() {
        UserPreferences.flushOptical(force=true)
        viewModel.handle(SimulationIntent.AppPaused)
    }

    override fun resume() {
        viewModel.handle(SimulationIntent.AppResumed)
    }

    override fun hide() { UserPreferences.flushOptical(force=true) }

    override fun dispose() {
        if (disposed) return
        disposed = true
        // «Карта велика для микроскопа» — про этот мир: настройки из меню о нём не знают.
        PlatformTuning.microscopeWorldTooBig = false
        // Обучение живёт дальше (TutorialSession); слушатель снимаем, только если его не сменил следующий экран.
        TutorialSession.tutorial?.let { if (it.onChanged === onTutorialChanged) it.onChanged = null }
        tutorialHighlight?.dispose()
        tutorialPanel?.dispose()
        UserPreferences.flushOptical(force=true)
        viewModel.stopWorld()
        renderSystem.dispose()
        simulationSystem.closeWorld()
        // Пул воркеров живёт в синглтоне контейнера и раньше не останавливался никогда.
        // На десктопе это сходило с рук: потоки daemon, и они умирали вместе с JVM. На
        // Android процесс переживает Activity, поэтому после выхода в меню пул продолжал
        // бы просыпаться по таймауту до самой смерти процесса. Порядок важен: сначала
        // останавливается поток симуляции, только потом пул, которым он пользуется.
        DISimulationContainer.threadManager.dispose()
        closeWorldSettings()
        stage.dispose()
        toastTextures.forEach { it.dispose() }
        spriteBatch.dispose()
        font.dispose()
        extraTextures.forEach { it.dispose() }
        levelHudTextures.forEach { it.dispose() }
        icons.dispose()
    }


    /**
     * Цель, прогресс, метка и зона из Lua-скрипта уровня.
     *
     * Экран только рисует состояние: правила считает LevelRules в потоке симуляции, а
     * здесь мы сверяем неизменяемый снимок и пересобираем HUD только когда он поменялся
     * (Lua зовёт objective/progress редко — не каждый тик).
     */
    private fun updateLevelHud() {
        val data = DISimulationContainer.simulationData
        val hud = if (data.isLevel) DIGameGlobalContainer.luaEnv.env.rules.hud else LevelHud()
        val destination = if (data.isLevel && data.level.needDestination) data.level.destination else null
        // Радиус — признак «зона есть»: у старых уровней он 0, и клик работает как раньше.
        val spawn = if (data.isLevel && data.level.spawnRadius > 0f) {
            Triple(data.level.spawnX, data.level.spawnY, data.level.spawnRadius)
        } else null

        if (hud == levelHudSnapshot && destination == levelDestination && spawn == levelSpawn) return

        levelHudSnapshot = hud
        levelDestination = destination
        levelSpawn = spawn
        levelHud.clear()

        if (!data.isLevel) {
            levelHud.isVisible = false
            overlayHud = LevelHud()
            return
        }

        if (hud.objective.isNotEmpty()) {
            val objective = VisLabel(hud.objective)
            DIGameGlobalContainer.game.applyCustomFontMedium(objective)
            levelHud.add(objective).center().padTop(10.dp()).row()
        }
        if (hud.progress >= 0) {
            val progress = VisLabel("${hud.progress} / ${hud.progressMax}")
            DIGameGlobalContainer.game.applyCustomFontMedium(progress)
            levelHud.add(progress).center().padTop(4.dp()).padBottom(8.dp()).row()
        }
        // Пустая полоса над миром — лишний тёмный прямоугольник: показываем её только
        // когда скрипт уровня что-то в неё положил.
        levelHud.isVisible = hud.objective.isNotEmpty() || hud.progress >= 0

        // Если скрипт не поставил свою метку, показываем точку назначения из LevelInfo:
        // иначе игрок не видит, куда плыть.
        overlayHud = if (!hud.hasMarker && destination != null) {
            hud.copy(markerX = destination.first, markerY = destination.second, hasMarker = true)
        } else {
            hud
        }
        if (spawn != null) {
            overlayHud = overlayHud.copy(
                spawnX = spawn.first,
                spawnY = spawn.second,
                spawnRadius = spawn.third,
                hasSpawnZone = true
            )
        }
    }

    /**
     * popup(..., true) просит паузу, пока игрок читает. Ставит её обычная команда, а не
     * симуляция: пауза меняет ход мира, значит должна попасть в журнал.
     */
    private fun syncReadingPause() {
        val want = DISimulationContainer.simulationData.isLevel &&
            DIGameGlobalContainer.luaEnv.env.rules.readingPause
        if (want == pausedByReading) return
        pausedByReading = want
        viewModel.handle(SimulationIntent.SetPaused(want))
    }

    /** Провал уровня: окно с причиной и кнопками. Показ — только из потока рендера. */
    private fun checkLevelFail() {
        if (failShown || !DISimulationContainer.simulationData.isLevel) return

        val rules = DIGameGlobalContainer.luaEnv.env.rules
        val reason = rules.failReason ?: return
        failShown = true
        rules.clearFail()
        if (!viewModel.isPaused) viewModel.handle(SimulationIntent.SetPaused(true))

        // Без своего текста правила кладут ключ бандла (см. LevelRules.failReason).
        val reasonText = when (reason) {
            LevelRules.FAIL_DEFAULT_KEY, LevelRules.FAIL_TIMEOUT_KEY, LevelRules.FAIL_SCRIPT_KEY ->
                DIGameGlobalContainer.bundle.get(reason)
            else -> reason
        }
        LevelFailDialog(
            reason = reasonText,
            onRetry = {
                failShown = false
                viewModel.handle(SimulationIntent.Restart)
                viewModel.handle(SimulationIntent.SetPaused(false))
            },
            onMenu = {
                DIGameGlobalContainer.navigationCommandsManager.performCommand(GoReplace(GoMenu))
            }
        ).show(stage)
    }

    private fun rebuildMenu() {
        extraTextures.forEach { it.dispose() }
        extraTextures.clear()
        root.clear()
        pauseButton = null
        bottomAnchor = null
        worldPanel?.isVisible = viewModel.isUiVisible

        // Интерфейс спрятан (клавиша Z) — только мир, без единой кнопки.
        if (!viewModel.isUiVisible) return

        val bundle = DIGameGlobalContainer.bundle
        val density = uiDensity
        val size = HUD_BUTTON_DP * density
        val pad = 8f * density

        // --- Сверху: слева меню и геном, справа инструмент и пауза ---
        val topBar = Table()
        topBar.add(iconButton(icons.menu).apply { name = TutorialTargets.WORLD_MENU }.hint(bundle.get("button.menu")).onClick { showMenu() })
            .size(size).padRight(pad)
        // Геномы выбирают только в обычном мире: у теста генома он один.
        if (viewModel.isSandbox) {
            topBar.add(iconButton(icons.organism).hint(bundle.get("button.selectGenome")).onClick { showGenomeList() })
                .size(size)
        }
        if(renderSystem.mode==RenderMode.TISSUE_MAP){
            topBar.add(iconButton(icons.optics).apply{name="microscope-settings-button"}.hint(bundle.get("microscope.settings")).onClick { showMicroscopeSettings() }).size(size).padLeft(pad)
        }
        // Сверху по центру — фильтр отладочного режима: только в нём он что-то значит.
        if (renderSystem.mode == RenderMode.DEBUG) {
            topBar.add(iconButton(icons.optics).apply { name = "debug-filter-button" }
                .hint(bundle.get("debugFilter.hint")).onClick {
                    stage.showDebugFilterDialog(renderSystem.debugFilter) {
                        viewModel.handle(SimulationIntent.SetDebugFilter(it))
                    }
                }).size(size).padLeft(pad)
            val options = iconButton(icons.options)
            options.hint(bundle.get("debugOptions.hint"))
            options.onClick { showDebugOptions(options) }
            topBar.add(options).size(size).padLeft(pad)
        }
        topBar.add().expandX()

        val toolButton = iconButton(icons.of(viewModel.tool))
        toolButton.hint(bundle.get("tool.title") + ": " + bundle.get(viewModel.tool.labelKey))
        toolButton.onClick { showToolMenu(toolButton) }
        topBar.add(toolButton).size(size).padRight(pad)

        val pause = iconButton(icons.pause, checkedIcon = icons.play)
        pause.isChecked = viewModel.isPaused
        pause.hint(bundle.get("button.pause"))
        pause.onClick { viewModel.handle(SimulationIntent.SetPaused(pause.isChecked)) }
        pauseButton = pause
        // Справа место под кнопку-жук отчёта об ошибке (BugOverlay): она поверх всех экранов.
        topBar.add(pause).size(size).padRight(BUG_BUTTON_RESERVE_DP * density)

        root.top().left()
        root.add(topBar).growX().pad(pad).row()
        // Цель и прогресс уровня — строкой под верхними кнопками: на узком экране
        // кнопки занимают больше места, и HUD с фиксированным отступом накрыл бы их.
        root.add(levelHud).growX().row()

        // --- Посередине — мир; экранная клавиатура контроллера, если включена ---
        val keyboardShown = simulationSystem.simulationData.showControllerKeys
        // Ряды клавиатуры — шириной экрана, а не колонки: верхняя полоса кнопок на узком экране бывает шире экрана, колонка
        // тянется под неё, и ряд «во всю ширину» уезжал за край (последняя цифра и стрелка «>» обрезаны, отчёт
        // 05ff14a7525e, 08.12.2026).
        if (keyboardShown) root.add(controllerNumbers()).width(stage.width).left().padTop(pad).row()
        val panel = tutorialPanel?.root
        if (panel != null && tutorialPanel?.isPortrait == true) {
            // Обучение на вертикальном экране — сверху во всю ширину, не выше трети экрана (как в редакторе).
            root.add(panel).minHeight(0f).maxHeight(stage.height / 3f).growX().top().padLeft(4f * density).padRight(4f * density).row()
            root.add().grow().row()
        } else if (panel != null) {
            // Пустое место ввод не перехватывает: касания идут в мир. Панель справа сверху, высотой по своему тексту
            // (как в редакторе); не уместился текст — прокручивается внутри.
            root.add(panel).minHeight(0f).expand().top().right().padRight(4f * density).row()
        } else {
            root.add().grow().row()
        }
        val bottomKeyboard = if (keyboardShown) controllerKeyboard() else null
        if (bottomKeyboard != null) root.add(bottomKeyboard).width(stage.width).bottom().left().padBottom(pad).row()

        // --- Снизу слева — клавиши контроллера ---
        val keysToggle = controllerKeysToggle(size)
        root.add(keysToggle).size(size * KEYS_BUTTON_WIDTH, size).left().pad(pad)

        bottomAnchor = bottomKeyboard ?: keysToggle
    }

    private fun iconButton(icon: TextureRegion, checkedIcon: TextureRegion? = null): Button =
        makeStyledIconButton(icon, extraTextures, checkedIcon).also {
            // Свой отступ вместо отступов рамки: у скруглённой рамки они почти с саму
            // кнопку, и значку не оставалось места.
            it.pad(HUD_ICON_INSET_DP * uiDensity)
            it.imageCell.grow()
        }

    /**
     * Кнопка «Клавиши контроллера»: на ней нарисованы клавиши W, A, S, D. Переключатель —
     * показывает и прячет экранную клавиатуру.
     */
    private fun controllerKeysToggle(size: Float): Button {
        val game = DIGameGlobalContainer.game
        val button = makeStyledButton("", game, extraTextures, toggle = true)
        button.clearChildren()
        button.pad(size * 0.06f)

        // Клавиша — тёмный квадрат в светлой обводке. Не скруглённая рамка makeStyledNP:
        // её углы больше такой маленькой клавиши, и она рисовалась кругами.
        val skin = VisUI.getSkin()
        val keyBorder = skin.newDrawable("white", STYLE_BEIGE)
        val keyFill = skin.newDrawable("white", KEYCAP_FILL)
        val keyStyle = Label.LabelStyle(game.smallFont, STYLE_BEIGE)
        val keySize = size * 0.3f
        // Буква — в полклавиши, какой бы ни была плотность экрана и размер шрифта.
        val letterScale = keySize * 0.42f / game.smallFont.capHeight
        fun key(letter: String) = Table().apply {
            background = keyBorder
            add(Table().apply {
                background = keyFill
                add(Label(letter, keyStyle).apply { setFontScale(letterScale) }).expand().center()
            }).grow().pad(maxOf(1.5f, keySize * 0.08f))
        }

        val keys = Table()
        keys.defaults().size(keySize).pad(size * 0.02f)
        keys.add()
        keys.add(key("W"))
        keys.add().row()
        keys.add(key("A"))
        keys.add(key("S"))
        keys.add(key("D"))
        button.add(keys).expand().center()

        button.isChecked = simulationSystem.simulationData.showControllerKeys
        button.name = TutorialTargets.WORLD_KEYS
        button.hint(DIGameGlobalContainer.bundle.get("button.controllerKeys"))
        button.onClick {
            // Панель пересоберёт эффект RebuildMenu: клавиатуру надо показать или спрятать.
            viewModel.handle(SimulationIntent.SetControllerKeysVisible(button.isChecked))
        }
        return button
    }

    /** Окно «Меню»: всё, что раньше было рядом кнопок над миром. */
    private fun showMenu() {
        val bundle = DIGameGlobalContainer.bundle
        val data = simulationSystem.simulationData
        SimulationMenuDialog(
            game = DIGameGlobalContainer.game,
            bundle = bundle,
            renderMode = renderSystem.mode,
            targetUps = data.targetUPS,
            maxSpeed = data.maxSpeed,
            exitLabel = bundle.get(
                when {
                    data.isLevel -> "button.back"
                    genomeName == null -> "button.exit"
                    else -> "button.backToEditor"
                }
            ),
            onTargetUps = { viewModel.handle(SimulationIntent.SetTargetUps(it)) },
            onMaxSpeed = { viewModel.handle(SimulationIntent.SetMaxSpeed(it)) },
            // Режим — свой у симуляции: ни меню, ни редактор генома его не видят.
            onRenderMode = { viewModel.handle(SimulationIntent.SetRenderMode(it)) },
            onRestart = { viewModel.handle(SimulationIntent.Restart) },
            onWorldSettings = ::openWorldSettings,
            onSettings = { openOnTop(GoSettings, resume = true) },
            // Сохранение только у обычного мира: тест генома — временный мир, из которого
            // возвращаются в редактор, а уровень каждый раз начинается с начала.
            onSave = if (viewModel.isSandbox && !data.isLevel) ({ showSaveDialog(exitAfter = false) }) else null,
            onSaveAndExit = if (viewModel.isSandbox && !data.isLevel) ({ showSaveDialog(exitAfter = true) }) else null,
            onExit = ::exit,
        ).show(stage)
    }

    /**
     * Панель «Настройки мира» (WorldSettingsPanel). Снимок правил — между тиками; на паузе
     * остаётся прежний: в нём уже то, что игрок поставил, а команды ещё ждут тика. При повторе
     * бага — всегда свежий: правила меняет запись, а не панель.
     */
    private fun openWorldSettings() {
        val old = rulesView
        val view = if (old != null && viewModel.isPaused && !BugReplay.isActive) old
        else simulationSystem.betweenTicks { WorldRulesView.of(DISimulationContainer.worldRules) }.also { fresh ->
            if (old != null) { fresh.section = old.section; fresh.cellType = old.cellType }
        }
        rulesView = view
        showWorldPanel(view)
    }

    /**
     * Панель по размеру окна: справа, под верхними кнопками, не шире экрана без полей (ширину по
     * содержимому выбирает сама). Пересоздаётся при смене размера.
     */
    private fun showWorldPanel(view: WorldRulesView) {
        worldPanel?.remove()
        val density = uiDensity
        val top = (HUD_BUTTON_DP + 2 * 8f + 4f) * density
        val height = (stage.height - top - 8f * density).coerceAtLeast(160f * density)
        val panel = WorldSettingsPanel(
            game = DIGameGlobalContainer.game,
            bundle = DIGameGlobalContainer.bundle,
            icons = icons,
            view = view,
            cells = DISimulationContainer.cellList,
            maxWidth = stage.width - 16f * density,
            panelHeight = height,
            // Правила меняют мир — командой мира, в тике (на паузе — в следующем).
            onRule = { key, cellType, value -> viewModel.pushWorldCommand(PlayerCommand.SetWorldRule(key, value, cellType)) },
            onReset = { viewModel.pushWorldCommand(PlayerCommand.ResetWorldRules) },
            onClose = ::closeWorldSettings
        )
        panel.place(stage, top)
        panel.isVisible = viewModel.isUiVisible
        stage.addActor(panel)
        worldPanel = panel
    }

    private fun closeWorldSettings() {
        worldPanel?.remove()
        worldPanel = null
    }

    private fun showDebugOptions(anchor: Actor) {
        val sim = simulationSystem.simulationData
        DebugOptionsDialog(
            game = DIGameGlobalContainer.game,
            bundle = DIGameGlobalContainer.bundle,
            state = DebugOptions(renderSystem.showBoundary, renderSystem.showLinks, renderSystem.showNeuralLinks, renderSystem.fillAreas, renderSystem.genomeColors, sim.debugNoTailThrust, sim.debugNoDeepKill),
            onBoundary = { viewModel.handle(SimulationIntent.SetShowBoundary(it)) },
            onFillAreas = { viewModel.handle(SimulationIntent.SetFillAreas(it)) },
            onGenomeColors = { viewModel.handle(SimulationIntent.SetGenomeColors(it)) },
            onLinks = { viewModel.handle(SimulationIntent.SetShowLinks(it)) },
            onNeuralLinks = { viewModel.handle(SimulationIntent.SetShowNeuralLinks(it)) },
            // Эти две меняют мир — командой мира.
            onPhysics = { noTail, noDeepKill -> userCommandManager.push(PlayerCommand.SetPhysicsDebug(noTail, noDeepKill)) }
        ).showUnder(stage, anchor)
    }

    private fun showMicroscopeSettings() {
        io.github.some_example_name.old.core.ui.TissueSettingsDialog(DIGameGlobalContainer.game, DIGameGlobalContainer.bundle, renderSystem.opticalSettings,
            reset={viewModel.handle(SimulationIntent.ResetMicroscopeSettings)}) { key, value ->
            viewModel.handle(SimulationIntent.SetMicroscopeParameter(key, value))
        }.show(stage)
    }

    private fun showToolMenu(anchor: Actor) {
        SimulationToolDialog(
            game = DIGameGlobalContainer.game,
            bundle = DIGameGlobalContainer.bundle,
            icons = icons,
            current = viewModel.tool,
            onSelect = { viewModel.handle(SimulationIntent.SetTool(it)) }
        ).showUnder(stage, anchor)
    }

    /** Цифры экранной клавиатуры контроллера — строкой под верхними кнопками. */
    private fun controllerNumbers(): Table {
        val density = uiDensity
        // Десять клавиш с отступами — не шире экрана: на телефоне шириной 360 последняя уходила за край.
        val keySize = minOf(minOf(Gdx.graphics.width.toFloat(), Gdx.graphics.height.toFloat()) * 0.075f,
            (stage.width - 16f * density) / 10f - 6f * density)
        val numbersTable = Table()
        numbersTable.defaults().pad(3f * density).width(keySize).height(keySize)
        for (num in 0..9) {
            numbersTable.add(controllerKeyButton(num.toString(), index = num))
        }
        return numbersTable
    }

    /**
     * Нижняя часть экранной клавиатуры контроллера: WASD, пробел и стрелки.
     * Индексы клавиш — те же, что в [ControllerKeys.KEY_CODES].
     */
    private fun controllerKeyboard(): Table {
        val density = uiDensity
        val screenW = minOf(Gdx.graphics.width.toFloat(), Gdx.graphics.height.toFloat())

        // Размеры кнопок
        val keySize = screenW * 0.075f          // ~8.5% ширины экрана
        val spaceSize = screenW * 0.38f         // ~38% ширины экрана
        val keyPad = 3f * density

        val w = controllerKeyButton("W=10", index = 10).apply { name = TutorialTargets.WORLD_KEY_W }
        val up = controllerKeyButton("^=15", index = 15)
        val left = listOf(controllerKeyButton("A=11", index = 11), controllerKeyButton("S=12", index = 12),
            controllerKeyButton("D=13", index = 13))
        val right = listOf(controllerKeyButton("<=16", index = 16), controllerKeyButton("v=17", index = 17),
            controllerKeyButton(">=18", index = 18))
        val space = controllerKeyButton("(SPACE)=14", index = 14)

        // КЛАВИША НЕ УЖЕ СВОЕЙ ПОДПИСИ. Квадрат в 7.5% короткой стороны на телефоне шириной 360 — 27 точек, а
        // «A=11» шире: подписи налезали друг на друга, правая тройка уходила за край (отчёт 05ff14a7525e,
        // 08.12.2026, «чуть неудобный интерфейс»). Не влезает строка «A S D — пробел — ← ↓ →» — пробел своей строкой.
        val all = left + right + w + up + space
        val rowPad = 3f * density
        val margin = 8f * density + 4 * rowPad
        // Обе тройки в ряд должны влезть в экран: иначе ряд раздувает всю колонку интерфейса, и за край уходят и
        // клавиши, и цифры. Не влезают с крупными подписями — шрифт мельче, шаг за шагом; клавиша не шире шестой
        // части ряда (на самом мелком шрифте подпись в крайнем случае чуть подрежется рамкой, но не налезет на соседа).
        val maxKeyW = (stage.width - margin) / 6f - 2 * keyPad
        val game = DIGameGlobalContainer.game
        for (font in listOf(game.mediumFont, game.smallFont)) {
            if ((left + right + w + up).maxOf { it.prefWidth } <= maxKeyW) break
            all.forEach { key ->
                key.style = VisTextButton.VisTextButtonStyle(key.style as VisTextButton.VisTextButtonStyle).also { it.font = font }
                key.pad(2f * density, 3f * density, 2f * density, 3f * density)
            }
        }
        val keyW = maxOf(keySize, (left + right + w + up).maxOf { it.prefWidth }).coerceAtMost(maxKeyW)
        val groupW = 3 * (keyW + 2 * keyPad)
        val fits = 2 * groupW + spaceSize + margin + 2 * rowPad <= stage.width

        val bottomKeyboard = Table()
        bottomKeyboard.defaults().pad(4f * density).left()

        // Строка 2: W                    ↑   (W над S, ↑ над ↓)
        val row2 = Table()
        row2.defaults().height(keySize)
        row2.add(w)
            .padLeft(keyW + 2 * keyPad + keyPad)
            .width(keyW)
            .left()
        // Пустое растягивающееся пространство
        row2.add().growX()
        row2.add(up)
            .padRight(keyW + 2 * keyPad + keyPad)
            .width(keyW)
            .right()
        bottomKeyboard.add(row2).growX().row()

        // Строка 3: A S D   (SPACE)   ← ↓ →
        val row3 = Table()
        row3.defaults().pad(rowPad).height(keySize)

        val leftGroup = Table()
        leftGroup.defaults().pad(keyPad).width(keyW).height(keySize)
        left.forEach { leftGroup.add(it) }

        val rightGroup = Table()
        rightGroup.defaults().pad(keyPad).width(keyW).height(keySize)
        right.forEach { rightGroup.add(it) }

        row3.add(leftGroup).left().expandX()
        if (fits) row3.add(space).width(spaceSize).center()
        row3.add(rightGroup).right().expandX()

        bottomKeyboard.add(row3).growX().row()
        if (!fits) bottomKeyboard.add(space).width(spaceSize).height(keySize).center().expandX().row()
        return bottomKeyboard
    }

    /** Клавиша экранной клавиатуры: нажата, пока на ней палец. */
    private fun controllerKeyButton(text: String, index: Int): VisTextButton =
        makeStyledButton(text, DIGameGlobalContainer.game, extraTextures).apply {
            addListener(object : ClickListener() {
                override fun touchDown(event: InputEvent?, x: Float, y: Float, pointer: Int, button: Int): Boolean {
                    viewModel.handle(SimulationIntent.SetControllerKey(index, pressed = true))
                    return true
                }

                override fun touchUp(event: InputEvent?, x: Float, y: Float, pointer: Int, button: Int) {
                    viewModel.handle(SimulationIntent.SetControllerKey(index, pressed = false))
                }
            })
        }

    /**
     * Выбор генома для посадки: свои, а под чертой — встроенные, их можно сажать сразу.
     * Список — из папки геномов, какой она есть сейчас; номер генома в мире по имени
     * находит ViewModel (SelectGenome).
     */
    private fun showGenomeList() {
        val bundle = DIGameGlobalContainer.bundle
        val genomes = GenomeCatalog.all()
        GenomeListDialog(
            genomesList = genomes,
            selectedGenome = viewModel.genomeNames.getOrNull(simulationSystem.simulationData.currentGenomeIndex),
            title = bundle.get("button.selectGenome"),
            createLabel = bundle.get("button.createGenome"),
            editLabel = bundle.get("button.edit"),
            editIcon = icons.edit,
            canEdit = { !GenomeCatalog.isBundled(it) },
            onCreate = { openOnTop(GoGenomeEditor(null), resume = false) },
            onEdit = { openOnTop(GoGenomeEditor(it), resume = false) },
            onSelect = { name ->
                viewModel.handle(SimulationIntent.SelectGenome(name))
                if (viewModel.genomeNames.getOrNull(simulationSystem.simulationData.currentGenomeIndex) == name) {
                    // Только живое действие. В старых записях инструмент после выбора не менялся.
                    if (viewModel.tool != SimulationTool.SPAWN_CELL) {
                        viewModel.handle(SimulationIntent.SetTool(SimulationTool.SPAWN_CELL))
                    }
                    placementHint("genome.placeHint", GenomeCatalog.displayName(name))
                }
            },
            game = DIGameGlobalContainer.game,
            displayName = GenomeCatalog::displayName,
            sectionStart = genomes.indexOfFirst(GenomeCatalog::isBundled),
            sectionTitle = bundle.get("label.bundledGenomes")
        ).show(stage)
    }

    /** Обработчик нажатия в одну строку: здесь их много, и все устроены одинаково. */
    private fun <T : Button> T.onClick(action: () -> Unit): T = apply {
        addListener(object : ClickListener() {
            override fun clicked(event: InputEvent?, x: Float, y: Float) = action()
        })
    }

    private companion object {
        /** Подложка HUD: та же палитра, что у панелей редактора (тёплый тёмный + охра). */
        val HUD_FILL = Color(0.07f, 0.05f, 0.04f, 0.82f)
        val HUD_BORDER = Color(0.92f, 0.55f, 0.22f, 0.55f)

        /** Сторона кнопок-значков по углам экрана. */
        const val HUD_BUTTON_DP = 48f

        /** Отступ значка от рамки кнопки. */
        const val HUD_ICON_INSET_DP = 8f

        /** Кнопка клавиш контроллера шире квадрата: на ней три клавиши в ряд. */
        const val KEYS_BUTTON_WIDTH = 1.35f

        /** Место справа сверху под кнопку-жук BugOverlay (36 dp и отступы). */
        const val BUG_BUTTON_RESERVE_DP = io.github.some_example_name.old.bug.BugOverlay.TOP_RIGHT_RESERVE_DP

        val KEYCAP_FILL = Color(0.10f, 0.10f, 0.12f, 0.9f)
        val TOAST_FILL = Color(0.14f, 0.13f, 0.11f, 0.92f)
    }

    /** Сцена экрана: на неё LogicEnv.pumpPopups ставит окна уровня. */
    fun getStage(): Stage = stage
}
