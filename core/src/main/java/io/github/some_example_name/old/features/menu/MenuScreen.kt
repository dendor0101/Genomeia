package io.github.some_example_name.old.features.menu

import io.github.some_example_name.old.core.ui.uiDensity
import com.badlogic.gdx.Gdx
import com.badlogic.gdx.files.FileHandle
import com.badlogic.gdx.graphics.Color
import com.badlogic.gdx.graphics.OrthographicCamera
import com.badlogic.gdx.graphics.g2d.BitmapFont
import com.badlogic.gdx.graphics.g2d.SpriteBatch
import com.badlogic.gdx.graphics.glutils.ShapeRenderer
import com.badlogic.gdx.math.Matrix4
import com.badlogic.gdx.scenes.scene2d.ui.Label
import com.kotcrab.vis.ui.widget.VisDialog
import com.kotcrab.vis.ui.widget.VisLabel
import com.kotcrab.vis.ui.widget.VisTable
import io.github.some_example_name.old.bug.ReplayTarget
import io.github.some_example_name.old.commands.GameCommand
import io.github.some_example_name.old.core.FileDropTarget
import io.github.some_example_name.old.core.GameVersion
import io.github.some_example_name.old.core.DIGameGlobalContainer
import io.github.some_example_name.old.core.DIGameGlobalContainer.bundle
import io.github.some_example_name.old.core.DIGameGlobalContainer.game
import io.github.some_example_name.old.core.ui.STYLE_BEIGE_BLACK
import io.github.some_example_name.old.core.ui.VisDslScreen
import io.github.some_example_name.old.core.ui.h
import io.github.some_example_name.old.core.ui.setupTitleSize
import io.github.some_example_name.old.core.ui.visLabel
import io.github.some_example_name.old.core.ui.visTable
import io.github.some_example_name.old.core.ui.visTextButton
import io.github.some_example_name.old.core.ui.w
import io.github.some_example_name.old.game.applyCustomFontMedium
import io.github.some_example_name.old.core.PlatformTuning
import io.github.some_example_name.old.features.settings.GlobalSettings
import io.github.some_example_name.old.core.FormFactor
import com.badlogic.gdx.utils.Align

class MenuScreen : VisDslScreen(
    background = Color(0f, 0f, 0f, 1f),
    isScrollable = true
), ReplayTarget, FileDropTarget {

    private var backgroundOptics: io.github.some_example_name.render.microscope.MenuMicroscopeBackground? = null
    private val backgroundBudget = io.github.some_example_name.render.microscope.MenuBackgroundBudget(
        forceDebug = PlatformTuning.isMobile, microscopeReady = PlatformTuning.menuMicroscopeReady)
    private val camera = OrthographicCamera()
    var onResize: (() -> Unit)? = null
    private val spriteBatch = SpriteBatch()
    private val font = BitmapFont()
    private val fontMatrix = Matrix4()
    private val shapeRenderer = ShapeRenderer()

    private val menuViewModel = MenuViewModel()

    /** Текстуры плашки оценки — один раз на экран: compose() повторяется на каждом resize. */
    private val rateBannerStyle by lazy { RateBannerStyle(extraTextures) }

    /**
     * Слой поверх меню для плашки оценки в углу. Отдельный от rootTable, потому что тот —
     * прокручиваемый столбец по центру. Пустые места слоя касания не ловят (у Table
     * childrenOnly), так что меню под ним работает.
     */
    private val rateCorner = VisTable().apply { setFillParent(true) }

    /** Рамка и иконки ссылки на сообщество — как [rateBannerStyle], один раз на экран. */
    private val communityStyle by lazy { CommunityLinkStyle(extraTextures) }

    /** Такой же слой, как [rateCorner], для ссылки на сообщество в левом нижнем углу. */
    private val communityCorner = VisTable().apply { setFillParent(true) }

    /**
     * Какой [RatePrompt.isVisible] был при последней сборке. Плашка гаснет посреди запуска
     * (нажали её, отправили отчёт, авто-отправка краша на старте) — кадр сверяет и пересобирает.
     */
    private var rateBannerShown = false

    init {
        stage.addActor(rateCorner)
        stage.addActor(communityCorner)
        menuViewModel.onMapImportFailed = ::showImportFailed
        menuViewModel.renderSystem.mode = backgroundBudget.mode
        menuViewModel.startMenuSimulation()
        menuViewModel.renderSystem.isRenderUi = false
        // Меню отдельно выбирает качество фона; настройка игрока в симуляции не меняется.

        menuViewModel.renderSystem.create(
            fontMatrix = fontMatrix,
            spriteBatch = spriteBatch,
            font = font,
            shapeRenderer = shapeRenderer,
            camera = camera
        )
    }

    override fun dslShow() {
        backgroundBudget.beginVisit()
        backgroundOptics = io.github.some_example_name.render.microscope.MenuMicroscopeBackground(
            DIGameGlobalContainer.worldRenderer, backgroundBudget)
        camera.setToOrtho(false, w, h)
        camera.position.set(MenuScene.centerX, MenuScene.centerY, 0f)
        MenuScene.fit(camera)
        camera.update()
    }

    override fun VisTable.compose() {
        // Веб-сборка считает мир в одном потоке и упирается в память вкладки: игрок должен
        // знать это до того, как решит, что игра тормозит сама по себе. Плашка — сверху на
        // всю ширину, меню остаётся по центру оставшегося места.
        if (FormFactor.isWeb) {
            visTable(backgroundColor = WEB_WARNING_BG, cellInit = { top().growX() }) {
                visLabel(
                    text = bundle.get("menu.webWarning"),
                    font = game.mediumFont,
                    textColor = IN_DEVELOPMENT,
                    align = Align.center
                    // Поля по 48 с обеих сторон: справа поверх плашки лежит кнопка жучка
                    // (отчёт о баге), а одинаковые поля держат текст по центру.
                ) { growX().pad(6f * uiDensity, 48f * uiDensity, 6f * uiDensity, 48f * uiDensity) }
                    .wrap = true
            }
            row()
        }
        visTable(cellInit = { expand() }) {
            visLabel(text = "GENOMEIA", font = game.buttonFont, textColor = STYLE_BEIGE_BLACK)
            row()

            visTextButton(bundle.get("button.empty"), onClick = { browseWorlds() }) { growX() }
            row()

            visTextButton(bundle.get("button.genomes"), onClick = {
                menuViewModel.handle(MenuIntent.OpenGenomes)
            }) { growX() }
            row()

            visTextButton(bundle.get("button.guide"), onClick = {
                menuViewModel.handle(MenuIntent.OpenGuide)
            }) { growX() }
            row()

            // Кампания и редактор уровней ещё в разработке: пометка жёлтым прямо в кнопке, а
            // редактор уровней открывается со страницы кампании, не из главного меню.
            visTextButton(bundle.get("menu.campaign"), onClick = {
                menuViewModel.handle(MenuIntent.OpenCampaign)
            }) { growX() }.apply {
                row()
                add(VisLabel(bundle.get("menu.inDevelopment"), Label.LabelStyle(game.mediumFont, IN_DEVELOPMENT)))
                    .padBottom(4f * uiDensity)
            }
            row()

            visTextButton(bundle.get("button.options"), onClick = {
                menuViewModel.handle(MenuIntent.OpenSettings)
            }) { growX() }
            row()

            visTextButton(bundle.get("about.title"), onClick = {
                menuViewModel.handle(MenuIntent.OpenSupport)
            }) { growX() }
            row()

            visTextButton(bundle.get("button.exit"), onClick = {
                menuViewModel.handle(MenuIntent.Exit)
            }) { growX() }
            row()

            rateBannerShown = RatePrompt.isVisible
            if (!composeRateCorner(rateBannerShown) && rateBannerShown) {
                rateBanner(rateBannerStyle, ::rateGame).growX().padTop(10f * uiDensity).padBottom(6f * uiDensity)
                row()
            }

            val community = CommunityLink.forLanguage(GlobalSettings.currentLanguageTag)
            if (!composeCommunityCorner(community)) {
                communityLink(communityStyle, community) { openCommunity(community) }.padTop(10f * uiDensity).padBottom(6f * uiDensity)
                row()
            }

            visLabel(text = GameVersion.NAME, font = game.mediumFont, textColor = STYLE_BEIGE_BLACK)
            row()
        }
    }

    private fun rateGame() = menuViewModel.handle(MenuIntent.RateGame)

    private fun openCommunity(service: String) = menuViewModel.handle(MenuIntent.OpenCommunity(service))

    /**
     * Ссылка на сообщество — в левом нижнем углу, true; на узком экране (телефон в портрете) угол
     * налез бы на столбец кнопок, тогда false, и compose() ставит её под столбцом. Как
     * [composeRateCorner], пересобирается при смене размера и языка — а с языком меняется и сервис.
     */
    private fun composeCommunityCorner(service: String): Boolean {
        communityCorner.clearChildren()
        val d = uiDensity
        // Столбец меню ~190 dp по центру, кнопка ~200 dp: слева нужно ~95 + 200 + 16 dp с запасом.
        val inCorner = w >= COMMUNITY_CORNER_MIN_WIDTH_DP * d
        if (inCorner) {
            communityCorner.bottom().left().pad(16f * d)
            communityCorner.communityLink(communityStyle, service) { openCommunity(service) }
        }
        return inCorner
    }

    /**
     * Широкий экран — плашка оценки в правом нижнем углу, true. Узкий — false, и compose()
     * ставит её под столбцом: в углу она закрыла бы кнопки. Пересобирается вместе с compose(),
     * то есть и при смене размера, и при смене языка. [show] = false — угол пустой.
     */
    private fun composeRateCorner(show: Boolean): Boolean {
        rateCorner.clearChildren()
        if (!show) return false
        val d = uiDensity
        // Столбец меню ~190 dp по центру: плашке в 300 dp справа нужно ~2·(95 + 300 + 16) dp.
        val inCorner = w >= CORNER_MIN_WIDTH_DP * d && w > h
        if (inCorner) {
            rateCorner.bottom().right().pad(16f * d)
            rateCorner.rateBanner(rateBannerStyle, ::rateGame).width(CORNER_WIDTH_DP * d)
        }
        return inCorner
    }

    /**
     * «Запуск симуляции»: список сохранённых миров, а если их нет — сразу новый мир.
     * Сам список — только окно, команда — то, что в нём выбрали.
     */
    private fun browseWorlds() {
        val worlds = menuViewModel.savedWorlds()
        if (worlds.isEmpty()) {
            menuViewModel.handle(MenuIntent.openWorldEditor())
            return
        }
        MapSelect(
            game = game,
            title = bundle.get("dialog.worlds"),
            worlds = worlds,
            newWorld = bundle.get("button.newWorld"),
            onLoad = { slot -> menuViewModel.handle(MenuIntent.OpenSavedWorld(slot)) },
            onDelete = { slot -> menuViewModel.handle(MenuIntent.DeleteWorld(slot)) },
            onNew = { menuViewModel.handle(MenuIntent.openWorldEditor()) },
            onResize = { h -> onResize = if (h == {}) null else h }
        ).show(stage)
    }

    /**
     * Файлы из лаунчера или перетаскивания: карта открывает мир, остальные — импорт геномов.
     * Геномы импортирует экран «Геномы»: туда и переходим, и файлы отдаём ему — там игрок
     * сразу видит, что получилось.
     */
    override fun onFilesDropped(files: List<FileHandle>) {
        val maps = files.filter { it.extension().equals("map", true) }
        if (maps.isNotEmpty()) {
            // Один жест открывает один мир: несколько переходов подряд скрыли бы ошибки первого.
            menuViewModel.importMapFile(maps.first())
        } else {
            menuViewModel.handle(MenuIntent.OpenGenomes)
            (game.screen as? FileDropTarget)?.onFilesDropped(files)
        }
    }

    /** Перетащенную карту не удалось открыть: иначе файл пропал бы молча. */
    private fun showImportFailed(fileName: String) {
        VisDialog(bundle.get("button.import")).apply {
            isModal = true
            setupTitleSize(game)
            val message = VisLabel(bundle.format("label.importFailed", fileName))
            game.applyCustomFontMedium(message)
            contentTable.add(message).pad(16f * uiDensity)
            closeOnEscape()
            pack()
            centerWindow()
        }.show(stage)
    }

    override fun replay(command: GameCommand): Boolean {
        if (command !is MenuIntent) return false
        menuViewModel.handle(command)
        return true
    }

    override fun dslRender(delta: Float) {
        if (rateBannerShown != RatePrompt.isVisible) recompose()
        menuViewModel.updateFrame(checkNotNull(backgroundOptics))
        menuViewModel.moveCamera(camera, delta)
    }

    override fun dslResize(width: Int, height: Int) {
        camera.viewportWidth = width.toFloat()
        camera.viewportHeight = height.toFloat()
        camera.update()

        font.data.setScale(uiDensity)

        menuViewModel.renderSystem.resize(width, height)
        spriteBatch.projectionMatrix = fontMatrix.setToOrtho2D(0f, 0f, w, h)

        onResize?.invoke()
    }

    override fun hide() {
        super.hide()
        backgroundOptics?.dispose()
        backgroundOptics = null
    }

    override fun dslDispose() {
        backgroundOptics?.dispose()
        backgroundOptics = null
        spriteBatch.dispose()
        font.dispose()
        shapeRenderer.dispose()
    }

    private companion object {
        /** Тот же жёлтый, что у плашки «Экспериментальная версия» в кампании. */
        val IN_DEVELOPMENT = Color(1f, 0.88f, 0.3f, 1f)

        /** Ширина плашки оценки в углу и наименьшая ширина экрана для угла, в dp. */
        const val CORNER_WIDTH_DP = 300f
        const val CORNER_MIN_WIDTH_DP = 830f

        /** Наименьшая ширина экрана для ссылки на сообщество в углу, в dp. */
        const val COMMUNITY_CORNER_MIN_WIDTH_DP = 640f
        /** Фон плашки веб-версии — как у плашки «Экспериментальная версия» в кампании. */
        val WEB_WARNING_BG = Color(0.32f, 0.25f, 0.04f, 0.96f)
    }
}
