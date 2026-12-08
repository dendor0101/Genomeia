package io.github.some_example_name.old.core

import java.util.Locale

/**
 * Язык по тегу вида "ru", "pt-BR", "es-419" — замена Locale.forLanguageTag, которого нет в
 * браузерной библиотеке TeaVM (сборка веба на нём падала).
 *
 * Для тегов, которые пишет сама игра (Locale.toLanguageTag языка из списка настроек или
 * языка системы: язык и, может быть, регион), результат тот же, что у forLanguageTag:
 * Locale(язык, регион) с тем же приведением регистра. Письменность ("zh-Hans-CN") и
 * расширения отбрасываются: файлов перевода под них нет, I18NBundle всё равно возьмёт
 * язык и регион. "und" — пустой язык, как у forLanguageTag.
 */
fun localeOfTag(tag: String): Locale {
    val parts = tag.replace('_', '-').split('-')
    val language = parts[0].let { if (it.equals("und", ignoreCase = true)) "" else it }
    var region = ""
    for (k in 1 until parts.size) {
        val part = parts[k]
        val isRegion = (part.length == 2 && part.all { it.isLetter() }) || (part.length == 3 && part.all { it.isDigit() })
        if (isRegion) {
            region = part
            break
        }
        // Письменность (4 буквы) пропускаем, всё прочее — уже вариант или расширение.
        if (!(part.length == 4 && part.all { it.isLetter() })) break
    }
    return Locale(language, region)
}

