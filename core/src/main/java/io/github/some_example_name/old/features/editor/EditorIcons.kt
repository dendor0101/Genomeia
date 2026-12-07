package io.github.some_example_name.old.features.editor

import com.badlogic.gdx.graphics.Color
import com.badlogic.gdx.graphics.Pixmap
import com.badlogic.gdx.graphics.Texture
import com.badlogic.gdx.graphics.g2d.TextureRegion
import com.badlogic.gdx.utils.Disposable
import io.github.some_example_name.old.core.ui.STYLE_BEIGE
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Значки кнопок редактора генома, нарисованные кодом (как HudIcons экрана симуляции): ради четырёх значков ассеты не
 * нужны, а нарисованный крупно и уменьшенный с мипмапами значок одинаково чёткий на любой плотности экрана.
 *
 * Просьба автора 06.12.2026:
 * - «Отменить» и «Вернуть» — загнутые стрелки, как в любых программах; цвет им даёт кнопка (красный и зелёный).
 * - «Последнее действие» — клетка в круговых стрелках: «то же ещё раз».
 * - «Нейро-связи» — схема: от одной клетки к другой тянется цветная связь со стрелкой. Цветной значок: кнопка его не
 *   перекрашивает (makeTintedIconButton с белым).
 *
 * Рисуется с покрытием 4×4 (как карандаш HudIcons.drawEdit): толстые дуги и косые линии без лесенки. Считается раз при
 * сборке экрана, ~0.25 МБ на значок во время рисования. Живут, пока жив экран; освобождает [dispose].
 */
class EditorIcons : Disposable {

    private val textures = ArrayList<Texture>()

    /** Загнутая стрелка влево-вниз (↶). Белая: цвет — от кнопки. */
    val undo: TextureRegion = icon { drawUndo(it, mirror = false) }

    /** Загнутая стрелка вправо-вниз (↷). */
    val redo: TextureRegion = icon { drawUndo(it, mirror = true) }

    /** Клетка в двух круговых стрелках. Белая. */
    val repeat: TextureRegion = icon(::drawRepeat)

    /** Две клетки и цветная связь со стрелкой между ними. Цветная. */
    val neural: TextureRegion = icon(::drawNeural)

    private fun icon(draw: (Canvas) -> Unit): TextureRegion {
        val canvas = Canvas()
        draw(canvas)
        val p = canvas.downsample()
        val texture = Texture(p, true).apply {
            setFilter(Texture.TextureFilter.MipMapLinearLinear, Texture.TextureFilter.Linear)
        }
        p.dispose()
        textures += texture
        return TextureRegion(texture)
    }

    override fun dispose() {
        textures.forEach { it.dispose() }
        textures.clear()
    }

    /**
     * Холст в 4 раза крупнее значка: координаты — в пикселях значка (0..[SIZE], y вниз), фигуры — заливкой. Углы дуг — как
     * в математике (0° — вправо, 90° — вверх).
     */
    private class Canvas {
        val hi = Pixmap(SIZE * SCALE, SIZE * SCALE, Pixmap.Format.RGBA8888).apply {
            blending = Pixmap.Blending.None
            setColor(0f, 0f, 0f, 0f)
            fill()
        }

        fun color(c: Color) = hi.setColor(c)

        fun disk(x: Float, y: Float, r: Float) =
            hi.fillCircle((x * SCALE).toInt(), (y * SCALE).toInt(), (r * SCALE).toInt())

        fun triangle(x1: Float, y1: Float, x2: Float, y2: Float, x3: Float, y3: Float) = hi.fillTriangle(
            (x1 * SCALE).toInt(), (y1 * SCALE).toInt(), (x2 * SCALE).toInt(), (y2 * SCALE).toInt(),
            (x3 * SCALE).toInt(), (y3 * SCALE).toInt()
        )

        /** Толстая линия: кружки толщиной [width] вдоль отрезка. */
        fun line(x1: Float, y1: Float, x2: Float, y2: Float, width: Float) {
            val dx = x2 - x1; val dy = y2 - y1
            val steps = (sqrt(dx * dx + dy * dy) * 2f).toInt().coerceAtLeast(1)
            for (i in 0..steps) disk(x1 + dx * i / steps, y1 + dy * i / steps, width / 2f)
        }

        /** Толстая дуга от угла [from] до [to] (градусы, против часовой при from < to). */
        fun arc(cx: Float, cy: Float, r: Float, from: Float, to: Float, width: Float) {
            val steps = (Math.abs(to - from) * 2f).toInt().coerceAtLeast(1)
            for (i in 0..steps) {
                val a = Math.toRadians((from + (to - from) * i / steps).toDouble())
                disk(cx + r * cos(a).toFloat(), cy - r * sin(a).toFloat(), width / 2f)
            }
        }

        /**
         * Наконечник на конце дуги в угле [at], смотрит по ходу дуги ([ccw] — против часовой): основание шириной [base]
         * поперёк дуги, остриё на [length] вперёд.
         */
        fun arrowOnArc(cx: Float, cy: Float, r: Float, at: Float, ccw: Boolean, base: Float, length: Float) {
            val a = Math.toRadians(at.toDouble())
            val px = cx + r * cos(a).toFloat(); val py = cy - r * sin(a).toFloat()
            // Касательная по ходу дуги в координатах холста (y вниз).
            var tx = -sin(a).toFloat(); var ty = -cos(a).toFloat()
            if (!ccw) { tx = -tx; ty = -ty }
            arrow(px, py, tx, ty, base, length)
        }

        /** Наконечник из точки (px, py) по направлению (tx, ty) — единичному. */
        fun arrow(px: Float, py: Float, tx: Float, ty: Float, base: Float, length: Float) {
            val nx = -ty; val ny = tx
            triangle(px + nx * base / 2f, py + ny * base / 2f, px - nx * base / 2f, py - ny * base / 2f, px + tx * length, py + ty * length)
        }

        /** Кольцо: стенка [width] цветом [c]; середина прозрачная (при Blending.None прозрачный цвет стирает). */
        fun ring(x: Float, y: Float, r: Float, width: Float, c: Color) {
            color(c); disk(x, y, r)
            hi.setColor(0f, 0f, 0f, 0f); disk(x, y, r - width)
        }

        /**
         * Уменьшение 4×4 → 1: цвет — среднее, взвешенное по прозрачности (без тёмного ореола на краях), прозрачность —
         * среднее.
         */
        fun downsample(): Pixmap {
            val out = Pixmap(SIZE, SIZE, Pixmap.Format.RGBA8888)
            out.blending = Pixmap.Blending.None
            for (y in 0 until SIZE) for (x in 0 until SIZE) {
                var r = 0L; var g = 0L; var b = 0L; var a = 0L
                for (dy in 0 until SCALE) for (dx in 0 until SCALE) {
                    val c = hi.getPixel(x * SCALE + dx, y * SCALE + dy)
                    val ca = (c and 255).toLong()
                    r += ((c ushr 24) and 255) * ca; g += ((c ushr 16) and 255) * ca; b += ((c ushr 8) and 255) * ca; a += ca
                }
                val n = SCALE * SCALE
                val rgba = if (a == 0L) 0xFFFFFF00.toInt() else
                    ((r / a).toInt() shl 24) or ((g / a).toInt() shl 16) or ((b / a).toInt() shl 8) or (a / n).toInt()
                out.drawPixel(x, y, rgba)
            }
            hi.dispose()
            return out
        }
    }

    private companion object {
        const val SIZE = 128
        const val SCALE = 4

        val WHITE: Color = Color.WHITE

        /** Связь на значке — бирюзовая, как нейросвязь редактора по умолчанию, чуть мягче чистого CYAN. */
        val LINK = Color(0.30f, 0.92f, 0.95f, 1f)

        /** ↶ (или ↷ при [mirror]): дуга сверху от правого края к левому, наконечник вниз. */
        fun drawUndo(c: Canvas, mirror: Boolean) {
            c.color(WHITE)
            val cx = if (mirror) 128f - 70f else 70f
            val cy = 66f
            val r = 34f
            // Справа дуга заходит чуть ниже середины — стрелка выглядит загнутой, а не полукругом.
            if (!mirror) {
                c.arc(cx, cy, r, -25f, 172f, 13f)
                c.arrowOnArc(cx, cy, r, 172f, ccw = true, base = 40f, length = 26f)
            } else {
                c.arc(cx, cy, r, 8f, 205f, 13f)
                c.arrowOnArc(cx, cy, r, 8f, ccw = false, base = 40f, length = 26f)
            }
        }

        /** Клетка (кольцо с ядром) в двух круговых стрелках по часовой. */
        fun drawRepeat(c: Canvas) {
            c.ring(64f, 64f, 20f, 7f, WHITE)
            c.color(WHITE); c.disk(64f, 64f, 7f)
            val r = 46f
            c.arc(64f, 64f, r, 200f, 330f, 9f)
            c.arrowOnArc(64f, 64f, r, 200f, ccw = false, base = 26f, length = 18f)
            c.arc(64f, 64f, r, 20f, 150f, 9f)
            c.arrowOnArc(64f, 64f, r, 20f, ccw = false, base = 26f, length = 18f)
        }

        /** Две клетки цвета кнопок и связь между ними — цветная линия со стрелкой к приёмнику. */
        fun drawNeural(c: Canvas) {
            val ax = 32f; val ay = 94f; val bx = 96f; val by = 34f; val cell = 21f
            val dx = bx - ax; val dy = by - ay
            val len = sqrt(dx * dx + dy * dy)
            val ux = dx / len; val uy = dy / len
            // Связь от края источника до наконечника у края приёмника.
            val sx = ax + ux * (cell + 2f); val sy = ay + uy * (cell + 2f)
            val tipX = bx - ux * (cell + 3f); val tipY = by - uy * (cell + 3f)
            val headLength = 24f
            c.color(LINK)
            c.line(sx, sy, tipX - ux * headLength * 0.6f, tipY - uy * headLength * 0.6f, 11f)
            c.arrow(tipX - ux * headLength, tipY - uy * headLength, ux, uy, base = 30f, length = headLength)
            c.ring(ax, ay, cell, 8f, STYLE_BEIGE)
            c.color(STYLE_BEIGE); c.disk(ax, ay, 7f)
            c.ring(bx, by, cell, 8f, STYLE_BEIGE)
            c.color(STYLE_BEIGE); c.disk(bx, by, 7f)
        }
    }
}
