package io.github.some_example_name.old.core.utils

/**
 * java.util.Random побитово, но своим кодом — чтобы числа были одни и те же на всех платформах.
 *
 * ЗАЧЕМ
 * -----
 * В вебе java.util.Random подменяет библиотека TeaVM, и там nextInt(bound) — другой алгоритм:
 * маска по старшему биту и отбрасывание лишнего вместо next(31) с умножением или остатком.
 * Сид тот же, а выбор клетки — другой, и повтор .bug в браузере разошёлся бы с ПК. Здесь —
 * ровно формулы JDK (Random.setSeed, next, nextInt(int), nextFloat), поэтому на ПК и Android
 * числа те же, что давал java.util.Random, и прежние .bug повторяются как раньше.
 *
 * Только арифметика long/int: в Kotlin/JVM, ART и TeaVM она одна и та же.
 */
class PortableRandom(seed: Long = 0L) {
    private var seed = 0L

    init {
        setSeed(seed)
    }

    fun setSeed(seed: Long) {
        this.seed = (seed xor MULTIPLIER) and MASK
    }

    private fun next(bits: Int): Int {
        seed = (seed * MULTIPLIER + ADDEND) and MASK
        return (seed ushr (48 - bits)).toInt()
    }

    /** Как java.util.Random.nextInt(bound): число из [0, bound). */
    fun nextInt(bound: Int): Int {
        require(bound > 0) { "bound должен быть положительным: $bound" }
        var r = next(31)
        val m = bound - 1
        if (bound and m == 0) {
            r = ((bound * r.toLong()) shr 31).toInt()
        } else {
            var u = r
            while (true) {
                r = u % bound
                if (u - r + m >= 0) break
                u = next(31)
            }
        }
        return r
    }

    /** Как java.util.Random.nextFloat(): число из [0, 1) с шагом 2^-24. */
    fun nextFloat(): Float = next(24) / (1 shl 24).toFloat()

    private companion object {
        const val MULTIPLIER = 0x5DEECE66DL
        const val ADDEND = 0xBL
        const val MASK = (1L shl 48) - 1
    }
}
