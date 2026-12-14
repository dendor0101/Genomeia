package io.github.some_example_name.lwjgl3.verification

import com.badlogic.gdx.ApplicationListener
import com.badlogic.gdx.Gdx
import com.badlogic.gdx.graphics.Pixmap
import com.badlogic.gdx.graphics.PixmapIO
import com.badlogic.gdx.files.FileHandle
import com.badlogic.gdx.backends.lwjgl3.Lwjgl3Application
import com.badlogic.gdx.backends.lwjgl3.Lwjgl3ApplicationConfiguration
import io.github.some_example_name.lwjgl3.DesktopFileProvider
import io.github.some_example_name.old.bug.BugReplay
import io.github.some_example_name.old.bug.ReplaySaves
import io.github.some_example_name.old.core.PlatformTuning
import io.github.some_example_name.old.core.DISimulationContainer
import io.github.some_example_name.old.features.settings.GlobalSettings
import io.github.some_example_name.old.features.simulation.SimulationIntent
import io.github.some_example_name.old.features.simulation.SimulationScreen
import io.github.some_example_name.render.RenderMode
import io.github.some_example_name.old.game.MyGame
import java.io.File
import kotlin.system.exitProcess

/**
 * Повтор присланного .bug без окна и без предела по времени — для разбора: bugReplayCheck гонит свою короткую запись и
 * сдаётся через 300 с, а отчёт игрока — это десятки тысяч тиков.
 *
 *   gradlew :lwjgl3:bugReplayRun -PbugFile=путь/к/отчёту.bug [-PsaveAt=эпоха:тик[,эпоха:тик]] [-Pworkers=N]
 *
 * -PsaveAt — записать мир на этом тике и остановить повтор (ReplaySaves): файл `<отчёт>-e<эпоха>-t<тик>.map` ляжет рядом
 * с .bug, его открывают как любой мир. Код выхода 0 — всё, что повтор успел применить и сверить, сошлось, и мир записан.
 * Физика мира — там же, где была у игрока (журнал PhysicsDeviceUsed): карта ставится, если она есть, как у игры на ПК;
 * -Dgenomeia.gpuPhysics=0 — только процессор.
 */
fun main(args: Array<String>) {
    io.github.some_example_name.lwjgl3.DesktopPlatform.install()
    val bug = File(args.firstOrNull() ?: error("укажите .bug")).absoluteFile
    check(bug.isFile) { "нет файла $bug" }
    // Ключ записи мира разбирается до запуска: опечатка должна остановить прогон сразу, а не после часа повтора.
    ReplaySaves.parse(System.getProperty(ReplaySaves.PROPERTY))
    println("Повтор: $bug")
    System.setProperty("genomeia.replay", bug.path)
    // В старых журналах начальный режим не записан. Если он известен по снимку,
    // выбираем его только в локальной копии, до создания мира.
    if (java.lang.Boolean.getBoolean("bugReplayRun.optics")) GlobalSettings.RENDER_MODE = RenderMode.TISSUE_MAP.preferenceId
    System.getProperty("bugReplayRun.workers")?.toIntOrNull()?.let { PlatformTuning.performanceCoreCount = it }

    val config = Lwjgl3ApplicationConfiguration().apply {
        setTitle("Genomeia — повтор ${bug.name}")
        setWindowedMode(Integer.getInteger("bugReplayRun.width", 900), Integer.getInteger("bugReplayRun.height", 700))
        setInitialVisible(false)
        // Windows ограничивает окно с рамкой высотой монитора, растягивая
        // пропорции телефонных повторов (например, 1080×2256 → 1080×1421).
        setDecorated(false)
        setResizable(false)
        // Повтор не читает и не меняет профиль разработчика.
        setPreferencesConfig(File(bug.parentFile, ".replay-preferences").absolutePath, com.badlogic.gdx.Files.FileType.Absolute)
        useVsync(false)
        setOpenGLEmulation(Lwjgl3ApplicationConfiguration.GLEmulation.GL30, 3, 3)
    }
    if (System.getProperty("genomeia.gpuPhysics") != "0") {
        println("Физика мира на карте: " + if (io.github.some_example_name.lwjgl3.DesktopPhysics.installNow()) "можно" else "карты нет — процессор")
    }
    Lwjgl3Application(RunReplayer(MyGame(DesktopFileProvider())), config)
    exitProcess(runExitCode)
}

private var runExitCode = 1

private class RunReplayer(private val game: MyGame) : ApplicationListener by game {
    // -DbugReplayRun.frames=каталог. Кадры локального повтора без панели REPLAY.
    private val frames = System.getProperty("bugReplayRun.frames")?.let { File(it) }
    private val previous = ArrayDeque<Pixmap>()

    override fun create() {
        game.create()
        // Скрытое окно держит мышь в (0, 0). На телефонах после выбора
        // источника нейросвязи нет линии к курсору (fe9320be).
        if (frames != null && BugReplay.recordedPlatform in listOf("Android", "iOS")) {
            PlatformTuning.touchUiOverride = true
            println("Съёмка повтора: сенсорный интерфейс")
        }
    }

    override fun render() {
        if (frames == null) game.render() else {
            BugReplay.update(separateLastCommands = true)
            game.screen.render(Gdx.graphics.deltaTime)
            if (BugReplay.nearEndForCapture()) {
                val pixels = Pixmap.createFromFrameBuffer(0, 0, Gdx.graphics.backBufferWidth, Gdx.graphics.backBufferHeight)
                if (previous.size == 3) previous.removeFirst().dispose()
                previous.addLast(pixels)
                if (BugReplay.result != null) {
                    frames.mkdirs()
                    previous.forEachIndexed { index, frame ->
                        writeFrame(frame, File(frames, "frame-${previous.size - index}.png"))
                    }
                    previous.forEach { it.dispose() }
                    previous.clear()
                    val simulation = game.screen as? SimulationScreen
                    if (simulation != null) println("Режим последнего кадра: " + DISimulationContainer.renderSystem.mode)
                    if (simulation != null && (BugReplay.result == true || java.lang.Boolean.getBoolean("bugReplayRun.inspectMismatch"))
                        && java.lang.Boolean.getBoolean("bugReplayRun.compare")) {
                        // Только после сверки и остановки мира. Кадр сравнения не часть повтора.
                        val mode = if (DISimulationContainer.renderSystem.mode == RenderMode.DEBUG)
                            RenderMode.TISSUE_MAP else RenderMode.DEBUG
                        simulation.replay(SimulationIntent.SetRenderMode(mode))
                        repeat(2) { simulation.render(0f) }
                        val other = Pixmap.createFromFrameBuffer(0, 0, Gdx.graphics.backBufferWidth, Gdx.graphics.backBufferHeight)
                        try { writeFrame(other, File(frames, "compare-$mode.png")) } finally { other.dispose() }
                    }
                }
            }
        }
        val result = BugReplay.result ?: return
        println(if (result) "PASS: повтор сошёлся с записью" else "FAIL: повтор не дал ожидаемого — см. итог выше")
        runExitCode = if (result) 0 else 1
        Gdx.app.exit()
    }

    private fun writeFrame(frame: Pixmap, target: File) {
        // Альфа фона в OpenGL часто 0. Снимок воспроизводит вид на непрозрачном экране.
        val bytes = frame.pixels
        for (i in 3 until bytes.capacity() step 4) bytes.put(i, (-1).toByte())
        PixmapIO.writePNG(FileHandle(target), frame, 3, true)
    }
}
