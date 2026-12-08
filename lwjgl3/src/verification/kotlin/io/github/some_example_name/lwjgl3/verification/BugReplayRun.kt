package io.github.some_example_name.lwjgl3.verification

import com.badlogic.gdx.ApplicationListener
import com.badlogic.gdx.Gdx
import com.badlogic.gdx.backends.lwjgl3.Lwjgl3Application
import com.badlogic.gdx.backends.lwjgl3.Lwjgl3ApplicationConfiguration
import io.github.some_example_name.lwjgl3.DesktopFileProvider
import io.github.some_example_name.old.bug.BugReplay
import io.github.some_example_name.old.bug.ReplaySaves
import io.github.some_example_name.old.core.PlatformTuning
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
    val bug = File(args.firstOrNull() ?: error("укажите .bug")).absoluteFile
    check(bug.isFile) { "нет файла $bug" }
    // Ключ записи мира разбирается до запуска: опечатка должна остановить прогон сразу, а не после часа повтора.
    ReplaySaves.parse(System.getProperty(ReplaySaves.PROPERTY))
    println("Повтор: $bug")
    System.setProperty("genomeia.replay", bug.path)
    System.getProperty("bugReplayRun.workers")?.toIntOrNull()?.let { PlatformTuning.performanceCoreCount = it }

    val config = Lwjgl3ApplicationConfiguration().apply {
        setTitle("Genomeia — повтор ${bug.name}")
        setWindowedMode(900, 700)
        setInitialVisible(false)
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
    override fun render() {
        game.render()
        val result = BugReplay.result ?: return
        println(if (result) "PASS: повтор сошёлся с записью" else "FAIL: повтор не дал ожидаемого — см. итог выше")
        runExitCode = if (result) 0 else 1
        Gdx.app.exit()
    }
}
