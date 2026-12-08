package io.github.some_example_name.old.core

import io.github.some_example_name.old.core.utils.PortableRandom
import java.util.Random
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * PortableRandom обязан давать ровно числа java.util.Random: им заменён генератор отладочного
 * стресса (SimulationSystem.debugRandom), и прежние .bug со стрессом должны повторяться как раньше.
 * Границы — и степени двойки (ветка умножения), и прочие (остаток с отбрасыванием), и почти
 * Int.MAX_VALUE, где отбрасывание случается чаще всего.
 */
class PortableRandomTest {
    @Test
    fun sameNumbersAsJavaUtilRandom() {
        val bounds = intArrayOf(1, 2, 3, 7, 8, 10, 64, 100, 1000, 1 shl 20, 1_000_003, Int.MAX_VALUE / 2 + 7, Int.MAX_VALUE)
        for (seed in longArrayOf(0L, 1L, -1L, 42L, 0x5DEECE66DL, Long.MIN_VALUE, Long.MAX_VALUE, 123456789123L)) {
            val jdk = Random(seed)
            val ours = PortableRandom(seed)
            repeat(2000) { k ->
                val bound = bounds[k % bounds.size]
                assertEquals(jdk.nextInt(bound), ours.nextInt(bound), "seed $seed, шаг $k, bound $bound")
                assertEquals(jdk.nextFloat().toRawBits(), ours.nextFloat().toRawBits(), "seed $seed, шаг $k, nextFloat")
            }
            jdk.setSeed(seed xor 77L)
            ours.setSeed(seed xor 77L)
            repeat(100) { assertEquals(jdk.nextInt(1000), ours.nextInt(1000), "после setSeed, seed $seed") }
        }
    }
}
