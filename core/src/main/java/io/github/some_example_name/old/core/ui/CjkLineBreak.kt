package io.github.some_example_name.old.core.ui

import com.badlogic.gdx.graphics.g2d.BitmapFont.Glyph
import com.badlogic.gdx.graphics.g2d.freetype.FreeTypeFontGenerator.FreeTypeBitmapFontData
import com.badlogic.gdx.utils.Array

/**
 * Данные шрифта с переносом строк между иероглифами и каной (китайский, японский).
 *
 * libGDX переносит строку только по пробелу (BitmapFontData.getWrapIndex). Китайский и японский
 * пишут без пробелов: если в абзаце есть хоть один пробел (латинское слово, «Eye -> Synapse»),
 * перенос уходит к нему и строка обрывается на полпути. Здесь, кроме пробелов, перенос разрешён
 * до и после иероглифа или каны — с простейшими правилами запрета: строка не начинается с
 * закрывающего знака («。，」…») и не кончается открывающим («「（…»).
 *
 * Хангыль сюда не входит: корейский пишет с пробелами между словами и переносит по ним.
 * Вызывается только при вёрстке текста, не в симуляции.
 */
class CjkWrapFontData : FreeTypeBitmapFontData() {

    override fun getWrapIndex(glyphs: Array<Glyph>, start: Int): Int {
        // get(i), а не items[i]: Array без класса внутри держит Object[], и Kotlin-приведение
        // items к Array<Glyph> падает ClassCastException (так упал первый запуск 03.12).
        var i = start - 1
        var ch = glyphs.get(i).id.toChar()
        if (isWhitespace(ch)) return i
        if (isBreakChar(ch)) i--
        while (i > 0) {
            ch = glyphs.get(i).id.toChar()
            if (isWhitespace(ch) || isBreakChar(ch)) return i + 1
            if (canBreakBefore(glyphs.get(i - 1).id.toChar(), ch)) return i
            i--
        }
        return 0
    }

    private companion object {
        /** Знаки, с которых строка не начинается. */
        const val NO_LINE_START = "、。，．：；！？）」』】〉》〕］｝ー…‥・％,.:;!?)]}%" +
            "ぁぃぅぇぉっゃゅょゎァィゥェォッャュョヮヵヶ" // маленькая кана (シ|ュ на снимке 03.12)

        /** Знаки, которыми строка не кончается. */
        const val NO_LINE_END = "（「『【〈《〔［｛([{"

        fun isCjk(c: Char): Boolean =
            c in '一'..'鿿' || c in '㐀'..'䶿' || c in '぀'..'ヿ' ||
                c in '　'..'〿' || c in '＀'..'￯'

        fun canBreakBefore(prev: Char, next: Char): Boolean =
            (isCjk(prev) || isCjk(next)) && NO_LINE_START.indexOf(next) < 0 && NO_LINE_END.indexOf(prev) < 0
    }
}
