package io.github.some_example_name.old.game

import io.github.some_example_name.old.core.FormFactor
import io.github.some_example_name.old.core.ui.uiDensity
import io.github.some_example_name.old.core.ui.BOLD_CHARS
import io.github.some_example_name.old.core.ui.CjkWrapFontData
import io.github.some_example_name.old.core.ui.addBoldGlyphs
import com.badlogic.gdx.Application
import com.badlogic.gdx.Game
import com.badlogic.gdx.Gdx
import com.badlogic.gdx.Input
import com.badlogic.gdx.audio.Music
import com.badlogic.gdx.audio.Sound
import com.badlogic.gdx.graphics.Color
import com.badlogic.gdx.graphics.Pixmap
import com.badlogic.gdx.graphics.g2d.BitmapFont
import com.badlogic.gdx.graphics.g2d.PixmapPacker
import com.badlogic.gdx.graphics.g2d.freetype.FreeTypeFontGenerator
import com.badlogic.gdx.graphics.Texture.TextureFilter
import com.badlogic.gdx.scenes.scene2d.ui.Label
import com.badlogic.gdx.scenes.scene2d.ui.SelectBox
import com.kotcrab.vis.ui.VisUI
import com.kotcrab.vis.ui.widget.ScrollableTextArea
import com.kotcrab.vis.ui.widget.VisCheckBox
import com.kotcrab.vis.ui.widget.VisCheckBox.VisCheckBoxStyle
import com.kotcrab.vis.ui.widget.VisLabel
import com.kotcrab.vis.ui.widget.VisRadioButton
import com.kotcrab.vis.ui.widget.VisSelectBox
import com.kotcrab.vis.ui.widget.VisTextButton
import com.kotcrab.vis.ui.widget.VisTextButton.VisTextButtonStyle
import com.kotcrab.vis.ui.widget.VisTextField
import com.kotcrab.vis.ui.widget.VisValidatableTextField
import io.github.some_example_name.old.bug.BugOverlay
import io.github.some_example_name.old.bug.BugReplay
import io.github.some_example_name.old.bug.BugSession
import io.github.some_example_name.old.bug.ReplayTarget
import io.github.some_example_name.old.commands.GoMenu
import io.github.some_example_name.old.commands.GoReplace
import io.github.some_example_name.old.features.simulation.SimulationIntent
import io.github.some_example_name.old.features.simulation.SimulationScreen
import io.github.some_example_name.old.core.DIGameGlobalContainer
import io.github.some_example_name.old.journal.SessionJournal
import io.github.some_example_name.old.core.DevStartup
import io.github.some_example_name.old.editor.di.DIGenomeEditorContainer
import io.github.some_example_name.old.core.DISimulationContainer
import io.github.some_example_name.old.features.settings.GlobalSettings.MUSIC_VOLUME
import io.github.some_example_name.old.features.settings.UserPreferences
import io.github.some_example_name.old.core.FileDropTarget
import io.github.some_example_name.old.core.FileProvider
import io.github.some_example_name.old.core.LateAssets
import io.github.some_example_name.old.features.menu.MenuScreen
import io.github.some_example_name.old.features.menu.RatePrompt
import io.github.some_example_name.old.journal.SessionAttachments
import io.github.some_example_name.old.systems.genomics.library.GenomeLibrary
import kotlin.math.max

interface KeyBoardListener {
    fun showNativeInput(default: String, callback: (Float) -> Unit)
}
var openKeyBoardListenerGlobal: KeyBoardListener? = null

//Entry point
class MyGame(
    val multiPlatformFileProvider: FileProvider,
    val openKeyBoardListener: KeyBoardListener? = null
) : Game() {

    lateinit var pikSounds: List<Sound>
    private val trackFiles = listOf(
        "ost/track1.ogg",
        "ost/track2.ogg",
        "ost/track3.ogg",
        "ost/track4.ogg",
        "ost/track5.ogg",
        "ost/track6.ogg"
    )
    private val FIRST_LAUNCH_TRACK = "ost/track5.ogg" // Purple void

    lateinit var currentMusic: Music
    private val trackQueue = mutableListOf<String>()

    lateinit var titleFont: BitmapFont
    lateinit var extraLargeFont: BitmapFont
    lateinit var largeFont: BitmapFont
    lateinit var buttonFont: BitmapFont
    lateinit var mediumFont: BitmapFont
    lateinit var smallFont: BitmapFont

    /** Живёт, пока живы шрифты: они досоздают знаки из него (incremental). */
    private lateinit var fontGenerator: FreeTypeFontGenerator

    /** Атлас largeFont вместе с жирными стрелками (addBoldGlyphs): шрифт им не владеет, освобождаем сами. */
    private lateinit var largeFontPacker: PixmapPacker

    /**
     * Размеры шрифтов заданы в dp; крупные заголовки на телефоне имеют отдельный размер.
     *
     * GenomeiaSans — Rubik с добавленными иероглифами, каной, хангылем и вьетнамскими буквами
     * (docs/fonts.md). Заранее генерируются латиница, кириллица и типографские знаки, как до 03.12:
     * игрок на этих языках получает тот же атлас. Остальные знаки шрифт досоздаёт при первом
     * появлении на экране (incremental) — иероглифы заранее были бы тысячами знаков в шести
     * размерах, десятки мегабайт атласа и секунды старта.
     *
     * Цена: атлас incremental-шрифта — страница maxTextureSize (1024²), а не подогнанная под набор
     * знаков. На телефоне (плотность ~2.5–3) страницы и так выходили 1024², на ПК с плотностью 1
     * мелкие шрифты были 512² — до ~16 МБ видеопамяти больше. Первое появление нового иероглифа —
     * растеризация одного знака и заливка страницы атласа в текстуру.
     */
    private fun createFonts() {
        val generator = FreeTypeFontGenerator(Gdx.files.internal("fonts/GenomeiaSans.ttf"))
        fontGenerator = generator
        val minGenSize = 15
        // Android или браузер на телефоне (FormFactor): в вебе тип приложения всегда WebGL.
        val mobile = FormFactor.isAndroidLike
        // Не ниже 1 — как у отступов и кнопок (uiDensity), иначе шрифт и рамка в разном масштабе.
        val fontDensity = uiDensity

        // Свой объект параметров на каждый шрифт: incremental-шрифт хранит ссылку на него и досоздаёт
        // знаки по нему, общий объект отдал бы мелкому шрифту размер заголовка.
        fun font(desiredSize: Int, border: Boolean = false, packer: PixmapPacker? = null): BitmapFont {
            val font = generator.generateFont(fontParameter(max(minGenSize, desiredSize), border, packer), CjkWrapFontData())
            if (desiredSize < minGenSize) font.data.setScale(desiredSize.toFloat() / minGenSize.toFloat())
            return font
        }

        mediumFont = font((16 * fontDensity).toInt())
        smallFont = font(((if (mobile) 12 else 8) * fontDensity).toInt())

        // Свой упаковщик атласа: в него же ложатся жирные стрелки (почему — addBoldGlyphs).
        // Как у генератора для incremental: страница maxTextureSize, прозрачный белый вокруг знаков.
        val pageSize = FreeTypeFontGenerator.getMaxTextureSize()
        largeFontPacker = PixmapPacker(pageSize, pageSize, Pixmap.Format.RGBA8888, 1, false, PixmapPacker.GuillotineStrategy())
            .apply { transparentColor = Color(1f, 1f, 1f, 0f) }
        val desiredLargeSize = ((if (mobile) 18 else 24) * fontDensity).toInt()
        largeFont = font(desiredLargeSize, packer = largeFontPacker)
        // Жирные стрелки для текста обучения (core/ui/BoldGlyphs.kt): тот же размер, ложный жирный, как у buttonFont.
        val boldParameter = fontParameter(max(minGenSize, desiredLargeSize), border = true, packer = largeFontPacker).apply {
            characters = BOLD_CHARS
            incremental = false
        }
        largeFont.addBoldGlyphs(generator.generateFont(boldParameter), largeFontPacker, boldParameter)

        // Button font — generated at 2x size so scaling down in buttons stays sharp
        buttonFont = font(((if (mobile) 16 else 18) * fontDensity).toInt(), border = true)
        extraLargeFont = font(((if (mobile) 24 else 40) * fontDensity).toInt())
        // Title font — large display size for the main menu logo
        titleFont = font((64 * fontDensity).toInt())
    }

    private fun fontParameter(size: Int, border: Boolean, packer: PixmapPacker? = null) =
        FreeTypeFontGenerator.FreeTypeFontParameter().apply {
            this.size = size
            genMipMaps = true
            minFilter = TextureFilter.MipMapLinearLinear
            magFilter = TextureFilter.Linear
            incremental = true
            this.packer = packer
            if (border) {
                borderWidth = 1.2f
                borderColor = Color.WHITE
            }
            // Типографские знаки — из переводов: без них на месте ’ … − — “ ” → был пустой квадрат
            // (проверка вёрстки 28.11: bug.neverAsk, bug.autoSending, cell.muscle.description).
            characters = FreeTypeFontGenerator.DEFAULT_CHARS +
                "абвгдеёжзийклмнопрстуфхцчшщъыьэюяАБВГДЕЁЖЗИЙКЛМНОПРСТУФХЦЧШЩЪЫЬЭЮЯ" +
                "‘’“”…−–—•№←→↑↓≈≤≥·"
        }

    override fun create() {
        VisUI.load()  // Загружаем дефолтный VisUI
        // До контейнеров: журнал, лог, краш-хэндлер и, если есть .bug в bug-replay, песочница.
        BugSession.start()
        // Звук и язык игрока: до первого экрана и до музыки, чтобы они стартовали с сохранёнными.
        UserPreferences.load()
        // Плашка оценки решается один раз на запуск, по времени игры прошлых запусков.
        RatePrompt.onLaunch()
        DIGameGlobalContainer.fileProvider = multiPlatformFileProvider
        DIGameGlobalContainer.game = this
        DISimulationContainer
        DIGenomeEditorContainer
        // Перенос старых JSON и запекание старых .genome — до первого экрана и снимка
        // геномов для .bug. После контейнеров: запекание идёт в мире редактора.
        // При повторе бага папка геномов — снимок из .bug, уже прошедший этот шаг у игрока.
        if (!BugReplay.isActive) {
            GenomeLibrary.prepare(DIGenomeEditorContainer.genomeBaker)
            SessionAttachments.captureGenomes()
        }

        Gdx.input.setCatchKey(Input.Keys.BACK, true)

        createFonts()

        openKeyBoardListenerGlobal = openKeyBoardListener
        shuffleTracks()
        // Самый первый запуск начинается с Purple void (выбор автора 04.12), остальные пять
        // идут за ним в случайном порядке, дальше очередь перемешивается как всегда.
        if (UserPreferences.takeFirstLaunchTrack()) {
            trackQueue.remove(FIRST_LAUNCH_TRACK)
            trackQueue.add(0, FIRST_LAUNCH_TRACK)
        }
        playNextTrack()
        trackFiles.forEach(LateAssets::request)
        BugSession.afterContainers()
        setScreen(MenuScreen())
        BugSession.afterFirstScreen()

        pikSounds = listOf<Sound>(
            Gdx.audio.newSound(Gdx.files.internal("sounds/pik1.mp3")),
            Gdx.audio.newSound(Gdx.files.internal("sounds/pik2.mp3")),
            Gdx.audio.newSound(Gdx.files.internal("sounds/pik3.mp3")),
            Gdx.audio.newSound(Gdx.files.internal("sounds/pik4.mp3")),
            Gdx.audio.newSound(Gdx.files.internal("sounds/pik5.mp3"))
        )
    }

    override fun render() {
        // Повтор бага подаёт команды до кадра экрана — как живой ввод, который тоже
        // приходит до render().
        BugReplay.update()
        super.render()
        BugOverlay.render()
        DevStartup.afterRender()
        RatePrompt.onFrame(Gdx.graphics.deltaTime)
    }

    override fun pause() {
        super.pause()
        // Android может убить свёрнутую игру без dispose: секунды игры сохраняем здесь.
        RatePrompt.flush()
    }

    override fun resize(width: Int, height: Int) {
        super.resize(width, height)
        BugOverlay.resize(width, height)
    }

    /**
     * Файлы перетащили в окно игры (ПК; зовёт лаунчер в потоке игры). Принимает их текущий
     * экран, если умеет ([FileDropTarget]). При повторе бага — нет: всё, что тогда сделал
     * игрок, приходит из записи.
     */
    fun filesDropped(paths: List<String>) {
        if (BugReplay.isActive) return
        val target = screen as? FileDropTarget
        if (target == null) {
            Gdx.app.log("FileDrop", "экран ${screen?.let { it::class.simpleName }} не принимает файлы: $paths")
            return
        }
        target.onFilesDropped(paths.map { Gdx.files.absolute(it) })
    }

    /** Лаунчер вызывает после create; переход в меню тоже записывается командой. */
    fun openFiles(paths: List<String>) {
        if (BugReplay.isActive || paths.isEmpty()) return
        if (screen is SimulationScreen) {
            (screen as ReplayTarget).replay(
                SimulationIntent.SetPaused(true)
            )
            // Навигация запишется на последнем завершённом тике. Иначе до dispose мир
            // успевал дописать хэши, до которых повтор с другим числом воркеров не доходил.
            DISimulationContainer.simulationSystem.betweenTicks { }
        }
        if (screen !is MenuScreen) {
            DIGameGlobalContainer.navigationCommandsManager.performCommand(
                GoReplace(GoMenu)
            )
        }
        filesDropped(paths)
    }

    private fun shuffleTracks() {
        trackQueue.clear()
        trackQueue.addAll(trackFiles.shuffled())
    }

    private fun playNextTrack() {
        if (trackQueue.isEmpty()) shuffleTracks()

        // В вебе до старта скачан только FIRST_LAUNCH_TRACK, остальные докачиваются (LateAssets):
        // ещё не скачанный трек пропускается в очереди, пока не будет готов. На ПК и телефоне готовы все.
        val ready = trackQueue.indexOfFirst(LateAssets::isReady)
        if (ready < 0) trackQueue.add(0, FIRST_LAUNCH_TRACK)
        val nextTrack = trackQueue.removeAt(maxOf(ready, 0))
        currentMusic = Gdx.audio.newMusic(Gdx.files.internal(nextTrack))
        currentMusic.volume = MUSIC_VOLUME / 100f
        currentMusic.isLooping = false

        currentMusic.setOnCompletionListener {
            currentMusic.dispose()
            playNextTrack()
        }

        currentMusic.play()
    }

    override fun dispose() {
        SessionJournal.flush()
        RatePrompt.flush()
        BugOverlay.dispose()
        currentMusic.dispose()
        screen.dispose()
        // Рендер один на всю игру и переживает смену экранов, поэтому освобождать его
        // может только тот, кто им владеет, и только здесь. Раньше это не делал никто:
        // RenderSystem.dispose() был пустым TODO именно потому, что дёрнуть общий
        // ShaderManager из одного экрана значило бы оставить два других без шейдеров.
        DIGameGlobalContainer.worldRenderer.dispose()
        titleFont.dispose()
        largeFont.dispose()
        buttonFont.dispose()
        mediumFont.dispose()
        smallFont.dispose()
        // Страницы общего атласа largeFont и жирных стрелок: шрифт ими не владеет (packer задан снаружи).
        largeFont.regions.forEach { it.texture.dispose() }
        largeFontPacker.dispose()
        fontGenerator.dispose()
        pikSounds.forEach {
            it.dispose()
        }
        VisUI.dispose()
        super.dispose()
        Gdx.app.exit()
    }
}

fun MyGame.applyCustomFont(button: VisTextButton) {
    val newStyle = VisTextButtonStyle(button.style as VisTextButtonStyle)
    newStyle.font = if (FormFactor.isAndroidLike) this.mediumFont else this.largeFont
    button.style = newStyle
}

fun MyGame.applyCustomFont(scrollableTextArea: ScrollableTextArea) {
    val newStyle = VisTextField.VisTextFieldStyle(scrollableTextArea.style)
    newStyle.font = if (FormFactor.isAndroidLike) this.mediumFont else this.largeFont
    scrollableTextArea.style = newStyle
}

fun MyGame.applyCustomFont(selectBox: VisSelectBox<String>) {
    val newStyle = SelectBox.SelectBoxStyle(selectBox.style as SelectBox.SelectBoxStyle)
    val font = if (FormFactor.isAndroidLike) this.mediumFont else this.largeFont
    newStyle.font = font
    newStyle.listStyle.font = font
    selectBox.style = newStyle
    selectBox.invalidateHierarchy()
}

fun MyGame.applyCustomFont(button: VisTextField) {
    val newStyle = VisTextField.VisTextFieldStyle(button.style as VisTextField.VisTextFieldStyle)
    newStyle.font = if (FormFactor.isAndroidLike) this.mediumFont else this.largeFont
    button.style = newStyle
}

fun MyGame.applyCustomFont(button: VisValidatableTextField) {
    val newStyle = VisTextField.VisTextFieldStyle(button.style as VisTextField.VisTextFieldStyle)
    newStyle.font = if (FormFactor.isAndroidLike) this.mediumFont else this.largeFont
    button.style = newStyle
}

fun MyGame.applyCustomFont(label: VisLabel) {
    val newStyle = Label.LabelStyle(label.style)
    newStyle.font = if (FormFactor.isAndroidLike) this.largeFont else this.extraLargeFont
    label.style = newStyle
}

fun MyGame.applyCustomFontMedium(label: VisLabel) {
    val newStyle = Label.LabelStyle(label.style)
    newStyle.font = if (FormFactor.isAndroidLike) this.mediumFont else this.largeFont
    label.style = newStyle
}

fun MyGame.applyCustomFontSmall(label: VisLabel) {
    val newStyle = Label.LabelStyle(label.style)
    newStyle.font = if (FormFactor.isAndroidLike) this.smallFont else this.mediumFont
    label.style = newStyle
}

fun MyGame.applyCustomFontMedium(label: Label) {
    val newStyle = Label.LabelStyle(label.style)
    newStyle.font = if (FormFactor.isAndroidLike) this.mediumFont else this.largeFont
    label.style = newStyle
}

fun MyGame.applyCustomFontLarge(label: Label) {
    val newStyle = Label.LabelStyle(label.style)
    newStyle.font = if (FormFactor.isAndroidLike) this.largeFont else this.extraLargeFont
    label.style = newStyle
}

fun MyGame.applyCustomFont(radioButton: VisRadioButton) {
    val newStyle = VisCheckBoxStyle(radioButton.style as VisCheckBoxStyle)
    newStyle.font = if (FormFactor.isAndroidLike) this.largeFont else this.extraLargeFont
    radioButton.style = newStyle
}


fun MyGame.applyCustomFont(radioButton: VisCheckBox) {
    val newStyle = VisCheckBoxStyle(radioButton.style as VisCheckBoxStyle)
    newStyle.font = if (FormFactor.isAndroidLike) this.largeFont else this.extraLargeFont
    radioButton.style = newStyle
}
