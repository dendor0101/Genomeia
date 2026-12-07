package io.github.some_example_name.old.features.menu

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Какое сообщество показывает меню: русский и якутский — Telegram, любой другой язык — Discord.
 * Тег настройки при первом запуске — язык системы целиком («ru-RU»), поэтому и он здесь.
 */
class CommunityLinkTest {
    @Test
    fun telegramForRussianAndYakut() {
        for (tag in listOf("ru", "ru-RU", "sah", "sah-RU")) {
            assertEquals(CommunityLink.TELEGRAM, CommunityLink.forLanguage(tag), tag)
        }
    }

    @Test
    fun discordForOtherLanguages() {
        for (tag in listOf("en", "en-US", "uk", "be", "kk", "de", "zh", "ja", "")) {
            assertEquals(CommunityLink.DISCORD, CommunityLink.forLanguage(tag), tag)
        }
    }

    @Test
    fun bothServicesHaveLinks() {
        assertNotNull(CommunityLink.url(CommunityLink.TELEGRAM))
        assertNotNull(CommunityLink.url(CommunityLink.DISCORD))
    }

    /** Меню строится первым экраном: без файла логотипа игра упала бы на старте, до любого действия. */
    @Test
    fun logosAreInAssets() {
        for (service in listOf(CommunityLink.TELEGRAM, CommunityLink.DISCORD)) {
            val file = File("../assets", CommunityLink.iconFile(service))
            assertTrue(file.isFile, "нет логотипа $file")
        }
    }
}
