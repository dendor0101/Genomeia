package io.github.some_example_name.old.ui

import io.github.some_example_name.old.features.settings.GameLanguages
import java.io.File
import java.util.Properties
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Каждый перевод из GameLanguages обязан быть полным: I18NBundle на потерянный ключ не падает,
 * а молча берёт английский (или показывает «???key???»), и игрок видит смесь языков.
 *
 * Сверяем с английским корневым файлом: тот же набор ключей, те же подстановки {0},
 * то же число переносов строк, нет прямого апострофа в строке с подстановкой (MessageFormat
 * съедает его вместе с {0}). И шрифт: каждая буква перевода есть в fonts/GenomeiaSans.ttf,
 * иначе на её месте пустой квадрат.
 */
class I18nBundleCompletenessTest {

    /** Тесты :core запускаются из каталога core. */
    private val assets = File("../assets")

    private fun load(file: File) = Properties().apply { file.reader(Charsets.UTF_8).use(::load) }

    private val english by lazy { load(File(assets, GameLanguages.ALL.first { it.tag == "en" }.bundleFile)) }

    private fun placeholders(s: String) = Regex("""\{\d+\}""").findAll(s).map { it.value }.sorted().toList()

    @Test
    fun `в списке языков ровно те файлы переводов, что лежат в assets`() {
        val listed = GameLanguages.ALL.map { File(it.bundleFile).name }.toSet()
        val onDisk = File(assets, "ui/i18n").listFiles { f -> f.name.startsWith("MyBundle") && f.extension == "properties" }
            .orEmpty().map { it.name }.toSet()
        assertEquals(onDisk, listed, "файл перевода без строки в GameLanguages или строка без файла")
        assertEquals(GameLanguages.ALL.size, GameLanguages.ALL.map { it.tag }.toSet().size, "тег языка дважды")
    }

    @Test
    fun `в каждом переводе все ключи английского и только они`() {
        val problems = mutableListOf<String>()
        for (lang in GameLanguages.ALL) {
            val props = load(File(assets, lang.bundleFile))
            val missing = english.stringPropertyNames() - props.stringPropertyNames()
            val extra = props.stringPropertyNames() - english.stringPropertyNames()
            if (missing.isNotEmpty()) problems += "${lang.tag}: нет ${missing.sorted().joinToString()}"
            if (extra.isNotEmpty()) problems += "${lang.tag}: лишние ${extra.sorted().joinToString()}"
            for (key in english.stringPropertyNames().intersect(props.stringPropertyNames())) {
                val en = english.getProperty(key)
                val tr = props.getProperty(key)
                if (placeholders(en) != placeholders(tr)) problems += "${lang.tag}: $key — подстановки ${placeholders(en)} ≠ ${placeholders(tr)}"
                if (en.count { it == '\n' } != tr.count { it == '\n' }) problems += "${lang.tag}: $key — другое число переносов строк"
                if ('{' in tr && '\'' in tr) problems += "${lang.tag}: $key — прямой апостроф рядом с подстановкой, нужен ’"
                if (en.isNotBlank() && tr.isBlank()) problems += "${lang.tag}: $key — пустой перевод"
            }
        }
        assertTrue(problems.isEmpty(), problems.joinToString("\n"))
    }

    @Test
    fun `каждая буква переводов есть в шрифте игры`() {
        // java.awt здесь только в тесте на ПК: сама игра шрифт читает через FreeType.
        val font = java.awt.Font.createFont(java.awt.Font.TRUETYPE_FONT, File(assets, "fonts/GenomeiaSans.ttf"))
        val problems = mutableListOf<String>()
        for (lang in GameLanguages.ALL) {
            val props = load(File(assets, lang.bundleFile))
            val text = props.stringPropertyNames().joinToString("") { props.getProperty(it) } + lang.nativeName
            val absent = text.codePoints().toArray().filter { !Character.isWhitespace(it) && !font.canDisplay(it) }
                .distinct().sorted()
            if (absent.isNotEmpty()) {
                problems += "${lang.tag}: нет в шрифте ${absent.joinToString(" ") { "U+%04X %s".format(it, String(Character.toChars(it))) }}"
            }
        }
        assertTrue(problems.isEmpty(), problems.joinToString("\n"))
    }
}
