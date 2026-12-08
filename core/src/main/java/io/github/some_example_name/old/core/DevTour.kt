package io.github.some_example_name.old.core

import io.github.some_example_name.old.core.localeOfTag
import com.badlogic.gdx.Application
import com.badlogic.gdx.Gdx
import com.badlogic.gdx.Input
import com.badlogic.gdx.InputMultiplexer
import com.badlogic.gdx.InputProcessor
import com.badlogic.gdx.math.Vector2
import com.badlogic.gdx.scenes.scene2d.Actor
import com.badlogic.gdx.scenes.scene2d.Group
import com.badlogic.gdx.scenes.scene2d.Stage
import com.badlogic.gdx.scenes.scene2d.ui.TextButton
import com.badlogic.gdx.graphics.Pixmap
import com.badlogic.gdx.graphics.PixmapIO
import io.github.some_example_name.old.commands.GoBack
import io.github.some_example_name.old.commands.navigationCommandByName
import java.util.Locale

/**
 * Обход экранов для проверки вёрстки: одна сессия игры сама проходит по экранам, языкам и
 * размерам окна и снимает каждый экран в PNG. Перезапуск игры на каждый снимок стоит ~10 с,
 * обход — полсекунды на снимок, а на телефоне перезапуск ещё и не управляется из командной
 * строки.
 *
 *   -Dgenomeia.tour=GoMenu,GoSettings,GoSimulation>button.menu
 *                                                    экраны; после «>» — ключ перевода кнопки,
 *                                                    которую нажать (подпись или подсказка), —
 *                                                    так снимаются окна поверх экрана
 *   -Dgenomeia.tourDir=shots                         куда класть снимки
 *   -Dgenomeia.tourLangs=en,ru,es,id                 языки (по умолчанию текущий)
 *   -Dgenomeia.tourSizes=1280x720;800x600            размеры окна, только десктоп
 *   -Dgenomeia.tourFrames=40                         кадров на экран до снимка
 *
 * Имя снимка: <ширина>x<высота>_<язык>_<экран>.png. Язык меняется без записи в настройки
 * игрока (UserPreferences.save не вызывается). После обхода игра закрывается.
 * На Android свойства приходят extras интента (AndroidLauncher, только отлаживаемая сборка).
 *
 * Без свойства genomeia.tour — одно чтение System.getProperty на кадр.
 */
object DevTour {
    private class Step(val size: Pair<Int, Int>?, val lang: String?, val screen: String, val click: String?)

    private const val CLICK_FRAME = 8

    private var steps: List<Step>? = null
    private var index = 0
    private var frame = 0
    private var navigated = false

    fun afterRender() {
        val spec = System.getProperty("genomeia.tour") ?: return
        val all = steps ?: plan(spec).also { steps = it }
        if (index >= all.size) return
        val step = all[index]
        if (frame == 0) begin(step, all.getOrNull(index - 1))
        frame++
        val frames = System.getProperty("genomeia.tourFrames")?.toIntOrNull() ?: 40
        // Нажатие рано, снимок в конце: окна VisUI появляются плавно (fadeIn ~0.4 с).
        if (step.click != null && frame == CLICK_FRAME) click(step.click)
        if (frame < frames) return
        shoot(step)
        if (navigated) DIGameGlobalContainer.navigationCommandsManager.performCommand(GoBack)
        navigated = false
        frame = 0
        index++
        if (index >= all.size) {
            Gdx.app.log("DevTour", "Обход закончен: ${all.size} снимков")
            Gdx.app.exit()
        }
    }

    private fun plan(spec: String): List<Step> {
        val screens = spec.split(',').map { it.trim() }.filter { it.isNotEmpty() }
        val langs = System.getProperty("genomeia.tourLangs")?.split(',')?.map { it.trim() }
            ?.filter { it.isNotEmpty() } ?: listOf(null)
        val sizes = if (Gdx.app.type == Application.ApplicationType.Desktop) {
            System.getProperty("genomeia.tourSizes")?.split(';')?.mapNotNull { s ->
                val wh = s.trim().split('x')
                val w = wh.getOrNull(0)?.toIntOrNull()
                val h = wh.getOrNull(1)?.toIntOrNull()
                if (w != null && h != null) w to h else null
            } ?: listOf(null)
        } else listOf(null)
        return sizes.flatMap { size ->
            langs.flatMap { lang ->
                screens.map { Step(size, lang, it.substringBefore('>'), it.substringAfter('>', "").ifEmpty { null }) }
            }
        }
    }

    private fun begin(step: Step, previous: Step?) {
        if (step.size != null && step.size != previous?.size) {
            Gdx.graphics.setWindowedMode(step.size.first, step.size.second)
        }
        if (step.lang != null && step.lang != previous?.lang) {
            DIGameGlobalContainer.setLanguage(localeOfTag(step.lang))
            // Стартовое меню уже показано: перестроить его на новом языке.
            DIGameGlobalContainer.onLanguageChanged?.invoke()
        }
        // GoMenu тоже переходом, а не стартовым меню: onLanguageChanged — одно поле, его
        // перехватывает последний созданный экран, и стартовое меню осталось бы на прошлом языке.
        run {
            val command = navigationCommandByName(step.screen)
            if (command != null) {
                DIGameGlobalContainer.navigationCommandsManager.performCommand(command)
                navigated = true
            } else {
                Gdx.app.error("DevTour", "Неизвестный экран: ${step.screen}")
            }
        }
    }

    /**
     * Нажать кнопку по ключу перевода: ищет на сценах текущего ввода кнопку с такой подписью
     * или подсказкой (hint ставит имя) и жмёт в её середину тем же путём, что палец игрока.
     */
    private fun click(key: String) {
        val text = runCatching { DIGameGlobalContainer.bundle.get(key) }.getOrDefault(key)
        val input = Gdx.input.inputProcessor ?: return
        if (key == "@center") {
            // Середина экрана: в редакторе генома там зигота — её нажатие открывает окно клетки.
            input.touchDown(Gdx.graphics.width / 2, Gdx.graphics.height / 2, 0, Input.Buttons.LEFT)
            input.touchUp(Gdx.graphics.width / 2, Gdx.graphics.height / 2, 0, Input.Buttons.LEFT)
            return
        }
        // Ввод игры вложен: слой кнопки-жука (BugOverlay) оборачивает мультиплексор экрана.
        val stages = ArrayList<Stage>()
        fun collect(processor: InputProcessor) {
            when (processor) {
                is Stage -> stages += processor
                is InputMultiplexer -> processor.processors.forEach { collect(it) }
            }
        }
        collect(input)
        for (stage in stages) {
            val actor = find(stage.root, text) ?: continue
            val center = actor.localToStageCoordinates(Vector2(actor.width / 2f, actor.height / 2f))
            val screen = stage.stageToScreenCoordinates(center)
            input.touchDown(screen.x.toInt(), screen.y.toInt(), 0, Input.Buttons.LEFT)
            input.touchUp(screen.x.toInt(), screen.y.toInt(), 0, Input.Buttons.LEFT)
            Gdx.app.log("DevTour", "Нажата кнопка: $key")
            return
        }
        Gdx.app.error("DevTour", "Кнопка не найдена: $key ($text)")
    }

    private fun find(actor: Actor, text: String): Actor? {
        if (actor.isVisible && (actor.name == text || (actor is TextButton && actor.text.toString() == text))) return actor
        if (actor is Group) for (child in actor.children) find(child, text)?.let { return it }
        return null
    }

    private fun shoot(step: Step) {
        val dir = System.getProperty("genomeia.tourDir") ?: "tour"
        val w = Gdx.graphics.backBufferWidth
        val h = Gdx.graphics.backBufferHeight
        val lang = step.lang ?: DIGameGlobalContainer.currentLocale.language
        val shot = if (step.click != null) "${step.screen}-${step.click}" else step.screen
        val name = "${w}x${h}_${lang}_$shot.png"
        val pixmap = Pixmap.createFromFrameBuffer(0, 0, w, h)
        try {
            val file = if (dir.startsWith("/") || (dir.length > 1 && dir[1] == ':')) {
                Gdx.files.absolute("$dir/$name")
            } else Gdx.files.local("$dir/$name")
            PixmapIO.writePNG(file, pixmap, -1, true)
            Gdx.app.log("DevTour", "Снимок: ${file.path()}")
        } finally {
            pixmap.dispose()
        }
    }
}
