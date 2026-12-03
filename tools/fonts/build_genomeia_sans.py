"""
Собирает assets/fonts/GenomeiaSans.ttf — шрифт интерфейса игры на всех языках (docs/fonts.md).

Основа — Rubik (tools/fonts/Rubik-Regular.ttf, до 03.12 лежал в assets). Это переменный шрифт, и FreeType рисует его
начертание по умолчанию — wght 300 («Rubik Light»): ровно его игра показывала до 03.12, его
и фиксируем. Латиница, кириллица и знаки Rubik идут в итог без изменений. Добавлены:
  * иероглифы — из Noto Sans SC: все знаки переводов + 3755 частых иероглифов GB2312
    (уровень 1) + кандзи JIS X 0208 уровня 1, чтобы игрок мог набрать имя генома;
  * кана — из Noto Sans JP; хангыль — из Noto Sans KR (знаки переводов + 2350 слогов KS X 1001);
  * вьетнамские буквы, которых нет в Rubik (ạ ả ơ ư …): буква Rubik + знак, вырезанный из той же
    буквы Noto (контуры Noto-буквы минус контуры её основы) и приставленный к краю буквы Rubik.
    Целая буква из Noto в слове из букв Rubik выглядела бы чужой.
Noto берётся в начертании wght 300 — того же веса, что и Rubik в игре.

Иероглиф у кода один, поэтому японские кандзи нарисованы в китайском начертании (у десятка
знаков вроде 直 骨 写 заметна разница). Отдельный шрифт на язык убрал бы это, но смена языка
в настройках тогда требует пересоздать все BitmapFont, на которые уже ссылаются стили
виджетов, — отвергнуто ради простоты (03.12).

OpenType-таблицы (GSUB/GPOS/GDEF и пр.) выброшены: FreeType в libGDX их не читает (кернинг
берёт только из таблицы kern, которой у Rubik нет), а место они занимают.

Лицензия: Rubik и Noto — SIL OFL 1.1. Склейка — «изменённая версия» по OFL: остаётся под
OFL, носит своё имя (не Rubik и не Noto, у Noto CJK зарезервировано имя «Source») и лежит
рядом с OFL.txt с копирайтами всех источников. С GPL-3 игры совместимо: шрифт — отдельная
часть сборки (как и прежний Rubik).

Запуск (нужен fonttools: pip install fonttools):
  python tools/fonts/build_genomeia_sans.py NotoSansSC.ttf NotoSansJP.ttf NotoSansKR.ttf
Исходники Noto — переменные TTF из github.com/google/fonts (ofl/notosanssc, notosansjp,
notosanskr), ~37 МБ, в репозиторий не кладутся. Пересобирать, когда в переводах появился
знак, которого нет в шрифте: это ловит I18nBundleCompletenessTest.
"""
import os
import re
import sys
import unicodedata

from fontTools.pens.boundsPen import BoundsPen
from fontTools.pens.recordingPen import DecomposingRecordingPen, RecordingPen
from fontTools.pens.transformPen import TransformPen
from fontTools.pens.ttGlyphPen import TTGlyphPen
from fontTools.ttLib import TTFont
from fontTools.varLib import instancer

ROOT = os.path.abspath(os.path.join(os.path.dirname(__file__), '..', '..'))
FONTS = os.path.join(ROOT, 'assets', 'fonts')
I18N = os.path.join(ROOT, 'assets', 'ui', 'i18n')
BASE = os.path.join(os.path.dirname(os.path.abspath(__file__)), 'Rubik-Regular.ttf')  # исходник, в игру не идёт
OUT = os.path.join(FONTS, 'GenomeiaSans.ttf')
FAMILY = 'Genomeia Sans'
WEIGHT = 300  # начертание Rubik по умолчанию — то, что FreeType рисовал в игре

# Знаки, которые генерируются в атлас при старте (MainGame.fontParameter), и самоназвания языков.
EXTRA = '‘’“”…−–—•№←→↑↓≈≤≥·×²'
# Весь вьетнамский алфавит (обе раскладки регистра): игрок набирает и то, чего нет в переводе.
VIETNAMESE = ''.join(unicodedata.normalize('NFC', b + m)
                     for b in 'aăâeêioôơuưyAĂÂEÊIOÔƠUƯY'
                     for m in ('', '̀', '́', '̃', '̉', '̣')) + 'đĐ'
LANGUAGE_NAMES = os.path.join(ROOT, 'core', 'src', 'main', 'java', 'io', 'github', 'some_example_name',
                              'old', 'features', 'settings', 'GameLanguages.kt')

DROP = ['GSUB', 'GPOS', 'GDEF', 'STAT', 'BASE', 'vhea', 'vmtx', 'VORG', 'meta', 'DSIG', 'kern']


def bundle_text():
    """Все значения всех переводов (с раскрытыми \\uXXXX) и самоназвания языков."""
    out = []
    for name in sorted(os.listdir(I18N)):
        if not (name.startswith('MyBundle') and name.endswith('.properties')):
            continue
        for line in open(os.path.join(I18N, name), encoding='utf-8'):
            if not line.lstrip().startswith('#'):
                out.append(line.split('=', 1)[-1])
    out.append(open(LANGUAGE_NAMES, encoding='utf-8').read())
    text = ''.join(out)
    return re.sub(r'\\u([0-9a-fA-F]{4})', lambda m: chr(int(m.group(1), 16)), text)


def decode_rows(codec, rows, cols=range(0xA1, 0xFF)):
    """Знаки двухбайтовой кодировки по рядам (уровни частоты GB2312, JIS X 0208, KS X 1001)."""
    chars = set()
    for hi in rows:
        for lo in cols:
            try:
                chars.add(bytes([hi, lo]).decode(codec))
            except UnicodeDecodeError:
                pass
    return {ord(c) for c in chars}


def static(path):
    font = TTFont(path)
    if 'fvar' in font:
        font = instancer.instantiateVariableFont(font, {'wght': WEIGHT})
    return font


def outline(font, glyph_name):
    """Контуры глифа (составные раскрыты) как список команд пера."""
    pen = DecomposingRecordingPen(font.getGlyphSet())
    font.getGlyphSet()[glyph_name].draw(pen)
    return pen.value


def contours(rec):
    """Список команд пера → список контуров (каждый — свой список команд до closePath)."""
    out, cur = [], []
    for op, args in rec:
        cur.append((op, args))
        if op in ('closePath', 'endPath'):
            out.append(cur)
            cur = []
    return out


def bounds(rec):
    pen = BoundsPen(None)
    _replay(rec, pen)
    return pen.bounds


def _replay(rec, pen):
    for op, args in rec:
        getattr(pen, op)(*args)


def put_glyph(dst, name, rec, advance, lsb=None):
    pen = TTGlyphPen(None)
    _replay(rec, pen)
    glyph = pen.glyph()
    glyph.recalcBounds(dst['glyf'])
    dst['glyf'][name] = glyph
    dst['hmtx'][name] = (advance, glyph.xMin if hasattr(glyph, 'xMin') else 0)
    if name not in dst.getGlyphOrder():
        dst.setGlyphOrder(dst.getGlyphOrder() + [name])


def add_cmap(dst, cp, name):
    for table in dst['cmap'].tables:
        if table.isUnicode() and (cp <= 0xFFFF or table.format == 12):
            table.cmap[cp] = name


def copy_glyphs(dst, src, codepoints, prefix):
    """Глифы src для codepoints → в dst как простые глифы (составные раскрыты), с шириной и cmap."""
    src_cmap = src.getBestCmap()
    n = 0
    for cp in sorted(codepoints):
        name = src_cmap.get(cp)
        if name is None:
            continue
        new = f'{prefix}{cp:04X}'
        put_glyph(dst, new, outline(src, name), src['hmtx'][name][0])
        add_cmap(dst, cp, new)
        n += 1
    return n


def add_vietnamese(dst, noto, chars):
    """
    Буквы chars, которых нет в dst: основа — буква dst (самая длинная готовая часть разложения:
    для ấ — â, для ợ — o), знаки — контуры Noto-буквы минус контуры Noto-основы. Каждый знак
    сдвигается так, чтобы его привязка к основе была как в Noto: точка снизу — к низу и центру,
    рожок ơ/ư — к правому верху, знаки сверху — к верху и центру.
    """
    noto_cmap = noto.getBestCmap()
    made = []
    # Сначала буквы с меньшим числом знаков: ơ раньше ớ, чтобы ớ строилась на уже готовой ơ.
    for ch in sorted(chars, key=lambda c: len(unicodedata.normalize('NFD', c))):
        dst_cmap = dst.getBestCmap()
        nfd = unicodedata.normalize('NFD', ch)
        if nfd[1:] == '̛' and ord(nfd[0]) in dst_cmap and ord(ch) in noto_cmap:
            add_horn_letter(dst, noto, ch, nfd[0])
            made.append(ch)
            continue
        if ord(ch) not in noto_cmap:
            continue
        bases = [b for b in (unicodedata.normalize('NFC', nfd[:k]) for k in range(len(nfd) - 1, 0, -1))
                 if len(b) == 1 and ord(b) in dst_cmap and ord(b) in noto_cmap]
        if not bases:
            continue
        nx_cs = contours(outline(noto, noto_cmap[ord(ch)]))
        # Основа — самая длинная готовая часть, у которой контуры в Noto-букве целы. У ấ в Noto
        # крышечка и ударение — один контур, поэтому основой выходит a, а знак — оба разом.
        found = None
        for base in bases:
            # Знак сверху над i ставится на i без точки (ỉ): у Rubik берём ı, у Noto (там ı нет)
            # общая часть i и ỉ — одна ножка, она и задаёт рамку.
            draw_base = 'ı' if base == 'i' and '̣' not in nfd and 0x131 in dst_cmap else base
            base_cs = contours(outline(noto, noto_cmap[ord(base)]))
            common = [c for c in base_cs if c in nx_cs]
            if common and (draw_base != base or len(common) == len(base_cs)):
                found = base, draw_base, common, [c for c in nx_cs if c not in base_cs]
                break
        if found is None:
            # Знак слит с контуром буквы — целая буква Noto, подогнанная под рамку основы Rubik.
            add_horn_letter(dst, noto, ch, bases[-1])
            made.append(ch + '*')
            continue
        base, draw_base, common, marks = found
        nbx0, nby0, nbx1, nby1 = bounds([cmd for c in common for cmd in c])
        rb = outline(dst, dst_cmap[ord(draw_base)])
        rbx0, rby0, rbx1, rby1 = bounds(rb)
        rec = list(rb)
        for c in marks:
            x0, y0, x1, y1 = bounds(c)
            if y1 <= nby0 + 1:                      # под буквой: точка
                dx = (rbx0 + rbx1) / 2 - (nbx0 + nbx1) / 2
                dy = rby0 - nby0
            elif x0 >= (nbx0 + nbx1) / 2 and y0 < nby1:  # справа на уровне буквы: рожок
                dx, dy = rbx1 - nbx1, rby1 - nby1
            else:                                   # над буквой: крючок, ударения
                dx = (rbx0 + rbx1) / 2 - (nbx0 + nbx1) / 2
                dy = rby1 - nby1
            pen = RecordingPen()
            _replay(c, TransformPen(pen, (1, 0, 0, 1, round(dx), round(dy))))
            rec += pen.value
        adv = dst['hmtx'][dst_cmap[ord(draw_base)]][0]
        # Рожок вылезает за букву: ширина растёт на столько же, на сколько в Noto.
        adv += max(0, noto['hmtx'][noto_cmap[ord(ch)]][0] - noto['hmtx'][noto_cmap[ord(base)]][0])
        name = f'vi{ord(ch):04X}'
        put_glyph(dst, name, rec, adv)
        add_cmap(dst, ord(ch), name)
        made.append(ch)
    return made


def add_horn_letter(dst, noto, ch, base):
    """
    ơ ư Ơ Ư: в Noto рожок слит с контуром буквы — вырезать его нельзя. Берём букву Noto целиком
    и растягиваем так, чтобы её основа (o/u) легла ровно в рамку той же буквы Rubik. У простых
    o и u разница начертаний почти не видна, а рожок получает правильное место.
    """
    noto_cmap = noto.getBestCmap()
    dst_cmap = dst.getBestCmap()
    nbx0, nby0, nbx1, nby1 = bounds(outline(noto, noto_cmap[ord(base)]))
    rbx0, rby0, rbx1, rby1 = bounds(outline(dst, dst_cmap[ord(base)]))
    sx = (rbx1 - rbx0) / (nbx1 - nbx0)
    sy = (rby1 - rby0) / (nby1 - nby0)
    pen = RecordingPen()
    _replay(outline(noto, noto_cmap[ord(ch)]), TransformPen(pen, (sx, 0, 0, sy, rbx0 - nbx0 * sx, rby0 - nby0 * sy)))
    rec = [(op, tuple((round(x), round(y)) for x, y in args)) for op, args in pen.value]
    adv = dst['hmtx'][dst_cmap[ord(base)]][0]
    adv += round(max(0, noto['hmtx'][noto_cmap[ord(ch)]][0] - noto['hmtx'][noto_cmap[ord(base)]][0]) * sx)
    name = f'vi{ord(ch):04X}'
    put_glyph(dst, name, rec, adv)
    add_cmap(dst, ord(ch), name)


def rename(font, copyrights):
    """OFL 1.1: изменённая версия не носит имён исходников. Полные копирайты — в OFL.txt рядом."""
    name = font['name']
    values = {
        0: ' '.join(copyrights) + ' Genomeia Sans is a modified version of Rubik and Noto Sans CJK.',
        1: FAMILY,
        2: 'Regular',
        3: f'{FAMILY} Regular; Genomeia',
        4: f'{FAMILY} Regular',
        5: 'Version 1.000',
        6: 'GenomeiaSans-Regular',
        13: 'This Font Software is licensed under the SIL Open Font License, Version 1.1.',
        14: 'https://openfontlicense.org',
    }
    name.names = [r for r in name.names if r.nameID in values]
    for nid, value in values.items():
        name.setName(value, nid, 3, 1, 0x409)


def main(sc_path, jp_path, kr_path):
    wanted = {ord(c) for c in bundle_text() + EXTRA + VIETNAMESE if not c.isspace()}

    font = static(BASE)
    for t in DROP:
        if t in font:
            del font[t]
    copyrights = [font['name'].getDebugName(0).strip().rstrip('.') + '.']

    def is_han(cp):
        return 0x4E00 <= cp <= 0x9FFF or 0x3400 <= cp <= 0x4DBF or 0xF900 <= cp <= 0xFAFF

    hanzi = decode_rows('gb2312', range(0xB0, 0xD8))     # GB2312 уровень 1
    kanji = decode_rows('euc_jp', range(0xB0, 0xD0))     # JIS X 0208 уровень 1
    hangul = decode_rows('euc_kr', range(0xB0, 0xC9))    # KS X 1001, 2350 слогов
    kana = set(range(0x3041, 0x3097)) | set(range(0x30A1, 0x3100))
    cjk_punct = set(range(0x3000, 0x3020)) | set(range(0xFF01, 0xFF5F))

    have = set(font.getBestCmap())
    sc = static(sc_path)
    copyrights.append(sc['name'].getDebugName(0).strip().rstrip('.') + '.')
    viet = sorted({chr(c) for c in wanted - have if unicodedata.normalize('NFD', chr(c)) != chr(c)})
    made = add_vietnamese(font, sc, viet)
    print('вьетнамские буквы:', ''.join(made))

    have = set(font.getBestCmap())
    plan = [
        ('sc', sc, ({c for c in wanted if is_han(c)} | hanzi | kanji | cjk_punct)),
        ('jp', jp_path, kana | {c for c in wanted if 0x3040 <= c <= 0x30FF}),
        ('kr', kr_path, hangul | {c for c in wanted if 0xAC00 <= c <= 0xD7A3 or 0x3130 <= c <= 0x318F}),
    ]
    for tag, src, cps in plan:
        if isinstance(src, str):
            src = static(src)
        # Остальные недостающие буквы переводов — из первого Noto, где они есть.
        need = (cps | wanted) - have
        n = copy_glyphs(font, src, need, f'{tag}')
        have = set(font.getBestCmap())
        print(f'{tag}: +{n} глифов')

    missing = sorted(wanted - have)
    if missing:
        raise SystemExit('нет ни в одном шрифте: ' + ' '.join(f'U+{c:04X} {chr(c)}' for c in missing))

    rename(font, copyrights)
    font['post'].formatType = 3.0  # без имён глифов: −сотни КБ, FreeType имена не нужны
    font.save(OUT)
    print(f'{OUT}: {len(font.getGlyphOrder())} глифов, {os.path.getsize(OUT) / 1e6:.2f} МБ')


if __name__ == '__main__':
    if len(sys.argv) != 4:
        raise SystemExit(__doc__)
    main(*sys.argv[1:])
