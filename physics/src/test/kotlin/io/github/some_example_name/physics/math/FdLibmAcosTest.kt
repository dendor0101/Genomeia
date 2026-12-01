package io.github.some_example_name.physics

import org.junit.Test
import java.util.SplittableRandom

/**
 * Перенос acos (`FdLibm.kt`, `strictAcos`) против `StrictMath.acos` — побитово (01.12.2026). Углы покоя берут acos от
 * float из [−1, 1], поэтому главная выборка — float этого отрезка через каждые 61 по битам (≈ 35 млн чисел с обоими
 * знаками) и сплошь окрестности 0.5 (смена ветки) и 1; плюс случайные double всех порядков и особые значения (NaN, ±∞,
 * |x| > 1, порог 2^-57 ветки |x| < 0.5). Неверная константа или ветка даёт разницу уже на выборке.
 */
class FdLibmAcosTest {
    private fun same(x: Double) {
        val want = StrictMath.acos(x)
        val got = strictAcos(x)
        if (want.toRawBits() != got.toRawBits() && !(want.isNaN() && got.isNaN()))
            throw AssertionError("x=$x (${java.lang.Double.toHexString(x)}): StrictMath=${java.lang.Double.toHexString(want)} " +
                "перенос=${java.lang.Double.toHexString(got)}")
    }

    private fun sameFloat(bits: Int) {
        val f = Float.fromBits(bits).toDouble()
        same(f); same(-f)
    }

    @Test
    fun floatsOfUnitInterval() {
        var bits = 0
        while (bits <= 0x3F800000) { sameFloat(bits); bits += 61 }
        for (b in 0x3EFFFF00..0x3F000100) sameFloat(b)   // у 0.5: смена ветки
        for (b in 0x3F7FFF00..0x3F800000) sameFloat(b)   // у 1
    }

    @Test
    fun doublesAndEdges() {
        val rnd = SplittableRandom(7)
        repeat(1_000_000) { k ->
            same(when (k % 3) {
                0 -> rnd.nextDouble() * 2.0 - 1.0
                1 -> Math.scalb(rnd.nextDouble() - 0.5, rnd.nextInt(-80, 2))
                else -> java.lang.Double.longBitsToDouble(rnd.nextLong())
            })
        }
        val tiny = java.lang.Double.longBitsToDouble(0x3c60000000000000L)   // 2^-57: порог ветки |x| < 0.5
        for (x in doubleArrayOf(0.0, -0.0, 1.0, -1.0, 0.5, -0.5, Math.nextUp(0.5), Math.nextDown(0.5), -Math.nextUp(0.5),
            -Math.nextDown(0.5), Math.nextDown(1.0), -Math.nextDown(1.0), Math.nextUp(1.0), -Math.nextUp(1.0), tiny,
            Math.nextUp(tiny), Math.nextDown(tiny), -tiny, Double.MIN_VALUE, -Double.MIN_VALUE, 2.0, -2.0, Double.NaN,
            Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY, Double.MAX_VALUE, -Double.MAX_VALUE)) same(x)
    }
}
