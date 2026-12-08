package io.github.some_example_name.old.features.settings

import io.github.some_example_name.old.core.localeOfTag
import java.util.Locale

/**
 * Язык интерфейса: тег (он же суффикс файла `MyBundle_<tag>.properties` и значение команды
 * SetLanguage) и самоназвание — так язык подписан в списке настроек.
 *
 * Самоназвание задано строкой, а не берётся из `Locale.getDisplayName(locale)`: на вебе
 * (TeaVM) и части Android таблиц названий языков нет, и в списке выходило «zh» вместо
 * «简体中文». Игрок ищет свой язык глазами, поэтому подпись — на этом самом языке.
 */
class GameLanguage(val tag: String, val nativeName: String) {
    // localeOfTag, а не Locale.forLanguageTag: его нет в браузерной библиотеке TeaVM
    // (LanguageTagsTest сверяет, что на тегах игры результат тот же).
    val locale: Locale get() = localeOfTag(tag)

    /** Имя файла перевода внутри assets. Английский — корневой файл без суффикса. */
    val bundleFile: String get() = if (tag == "en") "$BUNDLE.properties" else "${BUNDLE}_$tag.properties"

    companion object {
        const val BUNDLE = "ui/i18n/MyBundle"
    }
}

object GameLanguages {
    /**
     * Все переведённые языки, в порядке списка настроек: сначала давние переводы, затем
     * латиница по алфавиту самоназваний, затем кириллица, затем иероглифы и хангыль.
     *
     * Хинди, бенгальский, арабский и урду сюда не входят, хотя по числу говорящих выше многих
     * из списка: libGDX не собирает лигатуры деванагари/бенгали и не пишет справа налево —
     * текст выйдет рассыпанным (решение автора 03.12, нужна отдельная вёрстка текста).
     *
     * Новый язык: файл `MyBundle_<tag>.properties` со всеми ключами английского (сверяет
     * I18nBundleCompletenessTest) и строка здесь. Буквы вне латиницы/кириллицы — в шрифт
     * `fonts/GenomeiaSans.ttf` (docs/fonts.md).
     */
    val ALL: List<GameLanguage> = listOf(
        GameLanguage("en", "English"),
        GameLanguage("ru", "Русский"),
        GameLanguage("es", "Español"),
        GameLanguage("id", "Bahasa Indonesia"),
        GameLanguage("de", "Deutsch"),
        GameLanguage("fr", "Français"),
        GameLanguage("it", "Italiano"),
        GameLanguage("pl", "Polski"),
        GameLanguage("pt", "Português (Brasil)"),
        GameLanguage("vi", "Tiếng Việt"),
        GameLanguage("tr", "Türkçe"),
        // Якутский (04.12, по просьбе автора): кириллица с ҕ ҥ ө һ ү, они есть в Rubik.
        // Научные слова — русские заимствования, как и в живом якутском.
        GameLanguage("sah", "Саха тыла"),
        GameLanguage("ja", "日本語"),
        GameLanguage("ko", "한국어"),
        GameLanguage("zh", "简体中文"),
    )
}
