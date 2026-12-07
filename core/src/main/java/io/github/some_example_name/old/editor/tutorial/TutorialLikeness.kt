package io.github.some_example_name.old.editor.tutorial

import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Организм для сравнения: клетки взрослого тела (тип, роль, положение) и нейросвязи по номерам клеток.
 *
 * [roles] — тип клетки, а у нейрона — тип с ролью формулы ([TutorialLikeness.role]): часы и качание (sin, cos) у
 * рыбки и у игрока делают одно и то же, хотя формулы разные. [types] — просто тип: по нему клетку красят на картинке.
 */
class LikenessBody(
    val types: Array<String>,
    val roles: Array<String>,
    val x: FloatArray,
    val y: FloatArray,
    /** Связь k идёт из клетки [linkFrom][k] в клетку [linkTo][k]. */
    val linkFrom: IntArray,
    val linkTo: IntArray,
) {
    val size: Int get() = types.size
    val links: Int get() = linkFrom.size
}

/**
 * ЗАДАНИЕ СО ЗВЁЗДОЧКОЙ (автор, 06.12.2026): «повтори как можно ближе организм, который был показан в начале», а в
 * конце — на сколько процентов удалось. Сравнение по последней стадии: состав, нейросвязи, форма.
 *
 * Условие автора: другая форма при похожем составе — не 0 %, а хотя бы около трети. Поэтому итог складывается из
 * частей, и форма в нём — меньше половины:
 * - клетки (25 %): совпадение состава по ролям — сумма меньших из двух чисел клеток каждой роли к сумме больших
 *   (взвешенный Жаккар). Такие же клетки в любом порядке — 100 %;
 * - нейросвязи (25 %): так же по парам «роль источника → роль приёмника» (часы → качание, качание → мышца…) и
 *   наполовину — по числу связей;
 * - форма (40 %): тела совмещены центрами, тело игрока поворачивается через 5° и отражается — берётся лучший
 *   вариант (игрок мог вырастить рыбку головой в любую сторону). Для каждой клетки обоих тел — насколько близко
 *   ближайшая клетка другого (1 вплотную, 0 дальше [FALLOFF], линейно), среднее по всем клеткам; наполовину — с
 *   учётом роли ближайшей (мышцы на месте мышц);
 * - размер (10 %): меньшее число клеток к большему.
 *
 * Пример: совсем другая форма с тем же составом и проводкой даёт 25 + 25 + 10 = 60 % минус несовпадения состава плюс
 * сколько-то формы (клетки двух комков одного размера всё равно где-то рядом) — от трети и выше; точная копия — 100 %.
 *
 * Только показ: на обучение, геном и повтор .bug не влияет. Цена — один раз на шаг: 144 положения × (n·m) расстояний,
 * для рыбки (28 клеток) и тела игрока в десятки клеток — около миллиона умножений, миллисекунды.
 */
object TutorialLikeness {

    /** Сходство в процентах: итог и части. */
    class Result(val total: Int, val cells: Int, val links: Int, val shape: Int)

    /** На каком расстоянии клетки уже не «на месте»: два расстояния между соседями (TutorialFish.SPACING). */
    const val FALLOFF = 2f * TutorialFish.SPACING

    private const val W_CELLS = 0.25f
    private const val W_LINKS = 0.25f
    private const val W_SHAPE = 0.40f
    private const val W_SIZE = 0.10f

    /** Шаг поворота тела игрока при подборе положения. */
    private const val ANGLE_STEP_DEG = 5

    /**
     * Роль клетки для сравнения: у нейрона — по формуле (часы, качание, прочее), у остальных — тип. Формулы нет —
     * по умолчанию y = ax + b.
     */
    fun role(type: String, formula: String?): String = if (type != TutorialSteps.NEURON) type else when (formula) {
        TutorialSteps.TIME -> "${TutorialSteps.NEURON}:clock"
        TutorialSteps.SIN, TutorialSteps.COS -> "${TutorialSteps.NEURON}:wave"
        else -> TutorialSteps.NEURON
    }

    fun compare(sample: LikenessBody, body: LikenessBody): Result {
        if (sample.size == 0 || body.size == 0) return Result(0, 0, 0, 0)
        val cells = ruzicka(count(sample.roles.asList()), count(body.roles.asList()))
        val links = links(sample, body)
        val shape = shape(sample, body)
        val size = ratio(sample.size, body.size)
        val total = W_CELLS * cells + W_LINKS * links + W_SHAPE * shape + W_SIZE * size
        return Result(percent(total), percent(cells), percent(links), percent(shape))
    }

    private fun percent(v: Float): Int = (v.coerceIn(0f, 1f) * 100f).roundToInt()

    private fun ratio(a: Int, b: Int): Float = if (a == 0 && b == 0) 1f else minOf(a, b).toFloat() / maxOf(a, b)

    private fun count(keys: List<String>): Map<String, Int> {
        val out = HashMap<String, Int>()
        for (k in keys) out[k] = (out[k] ?: 0) + 1
        return out
    }

    /** Σ min / Σ max по всем ключам: 1 — тот же набор, 0 — ничего общего. */
    private fun ruzicka(a: Map<String, Int>, b: Map<String, Int>): Float {
        var min = 0
        var max = 0
        for (key in a.keys + b.keys) {
            val x = a[key] ?: 0
            val y = b[key] ?: 0
            min += minOf(x, y)
            max += maxOf(x, y)
        }
        return if (max == 0) 1f else min.toFloat() / max
    }

    private fun links(sample: LikenessBody, body: LikenessBody): Float {
        if (sample.links == 0 && body.links == 0) return 1f
        fun pairs(b: LikenessBody) = count(List(b.links) { k -> b.roles[b.linkFrom[k]] + ">" + b.roles[b.linkTo[k]] })
        return 0.5f * ruzicka(pairs(sample), pairs(body)) + 0.5f * ratio(sample.links, body.links)
    }

    /** Лучшее совпадение формы по поворотам (и отражению) тела [body] вокруг его центра. */
    private fun shape(sample: LikenessBody, body: LikenessBody): Float {
        val sx = centered(sample.x)
        val sy = centered(sample.y)
        val bx0 = centered(body.x)
        val by0 = centered(body.y)
        val bx = FloatArray(body.size)
        val by = FloatArray(body.size)
        var best = 0f
        for (mirror in 0..1) {
            var deg = 0
            while (deg < 360) {
                val a = Math.toRadians(deg.toDouble())
                val c = cos(a).toFloat()
                val s = sin(a).toFloat()
                for (i in 0 until body.size) {
                    val px = if (mirror == 1) -bx0[i] else bx0[i]
                    bx[i] = px * c - by0[i] * s
                    by[i] = px * s + by0[i] * c
                }
                // Среднее по клеткам обоих тел, а не среднее двух средних: иначе одна зигота в середине рыбки
                // «покрывалась» рыбкой целиком и получала половину формы.
                val cells = (sample.size + body.size).toFloat()
                val geometry = (cover(sx, sy, sample.roles, bx, by, body.roles, typed = false) +
                    cover(bx, by, body.roles, sx, sy, sample.roles, typed = false)) / cells
                val typed = (cover(sx, sy, sample.roles, bx, by, body.roles, typed = true) +
                    cover(bx, by, body.roles, sx, sy, sample.roles, typed = true)) / cells
                best = maxOf(best, 0.5f * geometry + 0.5f * typed)
                deg += ANGLE_STEP_DEG
            }
        }
        return best
    }

    private fun centered(v: FloatArray): FloatArray {
        val mean = v.sum() / v.size
        return FloatArray(v.size) { v[it] - mean }
    }

    /**
     * Насколько клетки (px, py) покрыты клетками (qx, qy): сумма по клеткам p «близости» ближайшей q — 1 вплотную, 0
     * дальше [FALLOFF]. [typed] — ближайшая только той же роли (нет такой роли — 0).
     */
    private fun cover(
        px: FloatArray, py: FloatArray, pRoles: Array<String>,
        qx: FloatArray, qy: FloatArray, qRoles: Array<String>,
        typed: Boolean
    ): Float {
        var sum = 0f
        for (i in px.indices) {
            var nearest = Float.MAX_VALUE
            for (j in qx.indices) {
                if (typed && pRoles[i] != qRoles[j]) continue
                val dx = px[i] - qx[j]
                val dy = py[i] - qy[j]
                val d = dx * dx + dy * dy
                if (d < nearest) nearest = d
            }
            if (nearest != Float.MAX_VALUE) sum += maxOf(0f, 1f - sqrt(nearest) / FALLOFF)
        }
        return sum
    }
}
