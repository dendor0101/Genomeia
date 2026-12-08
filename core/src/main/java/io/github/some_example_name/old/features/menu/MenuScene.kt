package io.github.some_example_name.old.features.menu

import com.badlogic.gdx.Gdx
import com.badlogic.gdx.graphics.OrthographicCamera
import io.github.some_example_name.old.core.SingleThreadWorld

/**
 * Готовая сцена фона главного меню: мир, где организмы уже выросли (ассет [ASSET]).
 *
 * Раньше меню сажало зиготы и растило их у игрока на глазах: первые минуты фон почти пуст, а
 * тело, выросшее без опоры, ложилось как придётся. Сцену заранее выращивает инструмент
 * разработчика (`gradlew :lwjgl3:menuSceneBake`, описание — docs/menu-scene/scene.txt) и пишет
 * тем же форматом, что миры игрока (MapSave). Файл ~0.5 МБ: мир 72×72, капля воды в камне, восемь
 * организмов (физика 180 КБ, частицы — в основном камень — 120 КБ, геномы 65 КБ). Загрузка — при
 * каждом входе в меню, вместо прежней генерации рельефа и посадки.
 *
 * Файл привязан к формату сохранения: после смены MapSave.FORMAT_VERSION, полей сущностей или
 * снимка физики старая сцена не прочитается. Тогда меню не падает, а откатывается к посадке
 * зигот (MenuViewModel.plantZygotes) и пишет ошибку в лог — сцену надо пересобрать.
 *
 * Сцена меню не в журнале и не повторяется (как и прежде): отчёт о баге её не касается.
 */
internal object MenuScene {
    const val ASSET = "menu/scene.map"

    /**
     * Центр композиции и сколько клеток мира видно по КОРОТКОЙ стороне экрана. По короткой
     * стороне, а не по ширине в пикселях: прежний зум 0.02 на пиксель показывал на 4K вдвое
     * больше мира, чем на 1080p, а на телефоне стоймя — узкую щель. Круг окуляра микроскопа
     * тоже меряется короткой стороной (EyepieceFootprint.fieldEdge), так что сцена в круге
     * одинакова на любом экране; длинная сторона показывает больше по краям.
     */
    private const val CENTER_X = 36f
    private const val CENTER_Y = 36f
    private const val SHORT_SIDE = 40f

    /**
     * Сколько клеток мира видно по ДЛИННОЙ стороне, не больше: на 21:9 или телефоне стоймя
     * короткая сторона в [SHORT_SIDE] вывела бы длинную за край мира (72) — там пустое стекло.
     * Такой экран чуть приближает сцену.
     */
    private const val LONG_SIDE_MAX = 70f

    /**
     * Только для разработки: другая сцена и вид («x,y,сторона») без пересборки игры —
     * так смотрятся черновики сцены (gradlew :lwjgl3:run -Dgenomeia.menuScene=… -Dgenomeia.menuView=…).
     * Читается один раз; на Android свойств нет.
     */
    private val devScene: String? = System.getProperty("genomeia.menuScene")
    private val devView: FloatArray? = System.getProperty("genomeia.menuView")
        ?.split(',')?.map { it.trim().toFloat() }?.toFloatArray()?.takeIf { it.size == 3 }

    val centerX get() = devView?.get(0) ?: CENTER_X
    val centerY get() = devView?.get(1) ?: CENTER_Y
    private val shortSide get() = devView?.get(2) ?: SHORT_SIDE

    /** Зум камеры меню: по короткой стороне видно [shortSide] клеток мира, по длинной — не больше [LONG_SIDE_MAX]. */
    fun fit(camera: OrthographicCamera) {
        val short = minOf(camera.viewportWidth, camera.viewportHeight)
        val long = maxOf(camera.viewportWidth, camera.viewportHeight)
        if (short > 0f) camera.zoom = minOf(shortSide / short, LONG_SIDE_MAX / long)
    }

    /** Загрузить сцену в [world]; false — файла нет или он не читается (см. описание объекта). */
    fun load(world: SingleThreadWorld): Boolean {
        val file = devScene?.let { Gdx.files.absolute(it) } ?: Gdx.files.internal(ASSET)
        if (!file.exists()) {
            Gdx.app.error(TAG, "нет сцены меню ${file.path()} — сажаем зиготы")
            return false
        }
        return try {
            world.mapSave.loadFile(file)
            true
        } catch (e: Exception) {
            Gdx.app.error(TAG, "сцена меню ${file.path()} не читается — пересоберите (gradlew :lwjgl3:menuSceneBake); сажаем зиготы", e)
            world.simulationSystem.dispose()
            false
        }
    }

    private const val TAG = "MenuScene"
}
