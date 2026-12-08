package io.github.some_example_name.old.features.guide

import java.util.Locale
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Подпись графика формул без %e (его нет в Formatter веба) обязана на ПК давать тот же
 * текст, что прежний String.format("%.2e").
 */
class FormulaGraphFormatTest {

    @Test
    fun `совпадает с процент e на числах графика`() {
        val values = ArrayList<Float>()
        // Края порядков и переносы «9.995 → 10.0».
        for (base in floatArrayOf(1e4f, 1e5f, 1e6f, 1e7f, 1e12f, 3.4e38f)) {
            values += base
            values += -base
            values += base * 9.99f
            values += base * 9.996f
            values += base * 1.005f
            values += base * 2.5f
        }
        // Псевдослучайные значения на всём диапазоне подписи (сид постоянный).
        var s = 12345L
        repeat(20000) {
            s = s * 6364136223846793005L + 1442695040888963407L
            val mant = ((s ushr 33) % 1_000_000L).toFloat() / 100_000f + 1f
            val exp = ((s ushr 20) % 12L).toInt() + 4
            val v = mant * Math.pow(10.0, exp.toDouble()).toFloat()
            if (v.isFinite()) values += if (s < 0) -v else v
        }
        // Бесконечность format() отдаёт отдельной веткой, до formatScientific.
        for (v in values) {
            if (!v.isFinite()) continue
            assertEquals(String.format(Locale.ROOT, "%.2e", v), formatScientific(v), "v=$v")
        }
    }
}
