package io.github.some_example_name.old.core.ui

import com.badlogic.gdx.graphics.g2d.BitmapFont

/**
 * Жирные знаки внутри обычного текста (отзыв тестера 02.12.2026: стрелки кнопок времени «<» и «>» в тексте обучения
 * терялись в кавычках — их пишут без кавычек и жирным).
 *
 * Label libGDX рисует строку одним шрифтом, а жирного начертания Rubik в игре нет. Поэтому жирные варианты
 * нескольких знаков ([BOLD_CHARS]) генерируются ложным жирным (обводка цветом самого знака, как у buttonFont) и
 * добавляются в обычный шрифт под кодами из личной области Юникода: знак c → [BOLD_BASE] + c. Текст отмечает жирное
 * так: `**<<**`, а [boldMarkup] заменяет знаки внутри звёздочек на эти коды. Знак, для которого жирного глифа нет,
 * остаётся обычным: перевод с другим знаком внутри звёздочек не ломается.
 */

/** Знаки, у которых есть жирный вариант. */
const val BOLD_CHARS = "<>"

/** Начало личной области Юникода под жирные варианты: знак c → BOLD_BASE + c. */
const val BOLD_BASE = 0xE000

/**
 * Добавить в шрифт жирные варианты знаков из [bold] (тот же размер, ложный жирный). Страницы [bold] переходят к
 * этому шрифту: освобождаются вместе с ним, сам [bold] освобождать не нужно.
 */
fun BitmapFont.addBoldGlyphs(bold: BitmapFont, chars: String = BOLD_CHARS) {
    val pageOffset = regions.size
    regions.addAll(bold.regions)
    for (c in chars) {
        val g = bold.data.getGlyph(c) ?: continue
        val copy = BitmapFont.Glyph().apply {
            id = BOLD_BASE + c.code
            srcX = g.srcX; srcY = g.srcY; width = g.width; height = g.height
            u = g.u; v = g.v; u2 = g.u2; v2 = g.v2
            xoffset = g.xoffset; yoffset = g.yoffset; xadvance = g.xadvance
            fixedWidth = g.fixedWidth
            page = g.page + pageOffset
        }
        data.setGlyph(copy.id, copy)
    }
}

/** Текст с `**…**` → знаки внутри звёздочек заменены жирными вариантами ([addBoldGlyphs]), звёздочки убраны. */
fun boldMarkup(text: String): String {
    if (!text.contains("**")) return text
    val out = StringBuilder(text.length)
    var bold = false
    var i = 0
    while (i < text.length) {
        if (text.startsWith("**", i)) {
            bold = !bold
            i += 2
            continue
        }
        val c = text[i]
        out.append(if (bold && BOLD_CHARS.indexOf(c) >= 0) (BOLD_BASE + c.code).toChar() else c)
        i++
    }
    return out.toString()
}
