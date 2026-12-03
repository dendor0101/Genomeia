package io.github.some_example_name.old.features.menu

import com.badlogic.gdx.files.FileHandle
import io.github.some_example_name.old.systems.maps.MapSave
import java.io.File
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * Готовая сцена фона меню (MenuScene.ASSET) лежит в ассетах и записана ТЕКУЩИМ форматом мира.
 *
 * Сцену пишет инструмент (gradlew :lwjgl3:menuSceneBake), а читает MapSave. Поднял
 * MapSave.FORMAT_VERSION — старая сцена не прочитается, и меню молча откатится к посадке зигот
 * (MenuScene.load). Этот тест краснеет раньше: пересоберите сцену. Смену полей сущностей без
 * смены версии он не ловит — её видно по ошибке «сцена меню … не читается» в логе.
 */
class MenuSceneAssetTest {

    /** Тесты :core запускаются из каталога core. */
    private val assets = File("../assets")

    @Test
    fun `сцена меню в ассетах и читается этой версией формата`() {
        val file = File(assets, MenuScene.ASSET)
        assertTrue(file.isFile, "нет ${file.absolutePath} — gradlew :lwjgl3:menuSceneBake")
        assertTrue(MenuScene.ASSET in File(assets, "assets.txt").readLines().map { it.trim() }, "${MenuScene.ASSET} нет в assets.txt")
        // Формат, CRC всех записей, обязательные части мира — та же проверка, что у импорта карты.
        MapSave.validateImport(FileHandle(file))
    }
}
