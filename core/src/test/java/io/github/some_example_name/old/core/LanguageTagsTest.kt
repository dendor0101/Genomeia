package io.github.some_example_name.old.core

import java.util.Locale
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * localeOfTag заменил Locale.forLanguageTag (его нет в вебе): на тегах, которые пишет сама игра
 * (языки настроек и языки систем игроков), результат обязан совпадать.
 */
class LanguageTagsTest {
    @Test
    fun sameAsForLanguageTagOnGameTags() {
        val tags = listOf("en", "ru", "uk", "de", "fr", "es", "pl", "pt", "tr", "id", "in", "it", "vi", "sah", "ja", "ko", "zh",
            "en-US", "ru-RU", "pt-BR", "es-419", "es-ES", "id-ID", "EN-us", "")
        for (tag in tags) assertEquals(Locale.forLanguageTag(tag), localeOfTag(tag), "тег '$tag'")
    }

    @Test
    fun scriptIsDropped() {
        assertEquals(Locale("zh", "CN"), localeOfTag("zh-Hans-CN"))
        assertEquals(Locale("sr"), localeOfTag("sr-Latn"))
    }
}
