package io.github.some_example_name.old.core

import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Проверка имени файла без исключения (диалог сохранения генома) и с исключением (имена из журнала повтора) — одна и та
 * же. Отчёт e76c18c23bc3, 07.12.2026: геном «???» ронял игру при сохранении, потому что диалог пропускал имя, которое
 * GameFilePaths потом отвергал исключением.
 */
class GameFileNameTest {
    private val bad = listOf("???", "a?b", "a/b", "a\\b", "a:b", "a*b", "a\"b", "a<b", "a>b", "a|b", "a\tb",
        "имя.", "имя ", "CON", "con", "Nul", "COM1", "LPT9", "", ".", "..")
    private val good = listOf("Рыбка", "Рыбка 2", "fish_v3", "Медуза (новая)", "con2", "CONSOLE", "a.b", "日本")

    @Test
    fun badNamesAreRejectedBothWays() {
        for (name in bad) {
            assertFalse(GameFilePaths.isValidFileName(name), "пропущено: «$name»")
            assertFailsWith<ReplayFileException>("без исключения: «$name»") { GameFilePaths.fileName(name) }
        }
    }

    @Test
    fun goodNamesPassBothWays() {
        for (name in good) {
            assertTrue(GameFilePaths.isValidFileName(name), "отвергнуто: «$name»")
            GameFilePaths.fileName(name)
        }
    }

    @Test
    fun genomeNameIsCheckedWithItsExtension() {
        // «CON» с расширением всё равно имя устройства Windows; пустое имя — это файл «.genome» без имени.
        assertFalse(GameFiles.isValidGenomeName("CON"))
        assertFalse(GameFiles.isValidGenomeName(""))
        assertFalse(GameFiles.isValidGenomeName("???"))
        assertTrue(GameFiles.isValidGenomeName("Рыбка"))
        // Поле ввода не принимает ни одного знака, который отвергла бы проверка.
        for (c in GameFilePaths.FORBIDDEN_CHARS) assertTrue(GameFilePaths.isForbiddenChar(c), "знак $c")
    }
}
