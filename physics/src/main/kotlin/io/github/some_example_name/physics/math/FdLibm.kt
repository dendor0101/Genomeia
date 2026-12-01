package io.github.some_example_name.physics

/**
 * `acos` ПОБИТОВО как `StrictMath.acos`: перенос fdlibm 5.3 (`e_acos.c`) буква в букву — тот же, что `java.lang.FdLibm`
 * в JDK и `strict_acos` в Rust (`physics-native/core/src/jmath.rs`); константы записаны ровно как в исходнике fdlibm.
 *
 * Зачем (01.12.2026): на Android `StrictMath.acos` — нативный вызов (JNI) в fdlibm, а на ПК (JDK 21) — тот же алгоритм
 * на Java. Цена одного вызова (стенд AcosProbe, лучший из 50 проходов по 8192 косинусам углов треугольников): A21s —
 * StrictMath 513 нс, перенос 120 нс; S24 — 123 и 12 нс; ПК — 8.6 и 7.2 нс. Углы покоя — три acos на треугольник; у нового
 * тела в 947 клеток они были самой дорогой частью вызова на A21s. С переносом углы: A21s 3.37 → 1.48 мс (вызов
 * 18.2 → 16.4 мс), S24 0.43 → 0.15 мс (вызов 3.18 → 2.93 мс).
 *
 * Ответы те же, что у `StrictMath.acos`: на ПК — все float из [−1, 1] (2 130 706 434 числа, разниц 0), на S24 и A21s —
 * 2.1 млн из них; тест `FdLibmAcosTest` — выборка float этого отрезка, случайные double всех порядков и края. Внутри
 * только `+ − × ÷` и `Math.sqrt` — по IEEE 754 побитово на всех платформах; умножение со сложением не сливается (FMA нет
 * ни в JVM, ни в ART — иначе сверка на телефонах разошлась бы).
 *
 * ====================================================
 * Copyright (C) 1993 by Sun Microsystems, Inc. All rights reserved.
 *
 * Developed at SunSoft, a Sun Microsystems, Inc. business.
 * Permission to use, copy, modify, and distribute this
 * software is freely granted, provided that this notice
 * is preserved.
 * ====================================================
 */
internal fun strictAcos(x: Double): Double {
    val bits = x.toRawBits()
    val hx = (bits ushr 32).toInt()
    val ix = hx and 0x7fffffff
    if (ix >= 0x3ff00000) {                         // |x| >= 1
        if (((ix - 0x3ff00000) or bits.toInt()) == 0) { // |x| == 1
            return if (hx > 0) 0.0 else ACOS_PI + 2.0 * ACOS_PIO2_LO
        }
        return (x - x) / (x - x)                    // |x| > 1 или NaN: NaN
    }
    if (ix < 0x3fe00000) {                          // |x| < 0.5
        if (ix <= 0x3c600000) return ACOS_PIO2_HI + ACOS_PIO2_LO   // |x| < 2^-57
        val z = x * x
        val p = z * (ACOS_PS0 + z * (ACOS_PS1 + z * (ACOS_PS2 + z * (ACOS_PS3 + z * (ACOS_PS4 + z * ACOS_PS5)))))
        val q = ACOS_ONE + z * (ACOS_QS1 + z * (ACOS_QS2 + z * (ACOS_QS3 + z * ACOS_QS4)))
        val r = p / q
        return ACOS_PIO2_HI - (x - (ACOS_PIO2_LO - x * r))
    } else if (hx < 0) {                            // x < -0.5
        val z = (ACOS_ONE + x) * 0.5
        val p = z * (ACOS_PS0 + z * (ACOS_PS1 + z * (ACOS_PS2 + z * (ACOS_PS3 + z * (ACOS_PS4 + z * ACOS_PS5)))))
        val q = ACOS_ONE + z * (ACOS_QS1 + z * (ACOS_QS2 + z * (ACOS_QS3 + z * ACOS_QS4)))
        val s = Math.sqrt(z)
        val r = p / q
        val w = r * s - ACOS_PIO2_LO
        return ACOS_PI - 2.0 * (s + w)
    } else {                                        // x > 0.5
        val z = (ACOS_ONE - x) * 0.5
        val s = Math.sqrt(z)
        val df = Double.fromBits(s.toRawBits() and -0x100000000L)  // __LO(df) = 0
        val c = (z - df * df) / (s + df)
        val p = z * (ACOS_PS0 + z * (ACOS_PS1 + z * (ACOS_PS2 + z * (ACOS_PS3 + z * (ACOS_PS4 + z * ACOS_PS5)))))
        val q = ACOS_ONE + z * (ACOS_QS1 + z * (ACOS_QS2 + z * (ACOS_QS3 + z * ACOS_QS4)))
        val r = p / q
        val w = r * s + c
        return 2.0 * (df + w)
    }
}

private const val ACOS_ONE = 1.00000000000000000000e+00      // 0x3FF00000, 0x00000000
private const val ACOS_PI = 3.14159265358979311600e+00       // 0x400921FB, 0x54442D18
private const val ACOS_PIO2_HI = 1.57079632679489655800e+00  // 0x3FF921FB, 0x54442D18
private const val ACOS_PIO2_LO = 6.12323399573676603587e-17  // 0x3C91A626, 0x33145C07
private const val ACOS_PS0 = 1.66666666666666657415e-01      // 0x3FC55555, 0x55555555
private const val ACOS_PS1 = -3.25565818622400915405e-01     // 0xBFD4D612, 0x03EB6F7D
private const val ACOS_PS2 = 2.01212532134862925881e-01      // 0x3FC9C155, 0x0E884455
private const val ACOS_PS3 = -4.00555345006794114027e-02     // 0xBFA48228, 0xB5688F3B
private const val ACOS_PS4 = 7.91534994289814532176e-04      // 0x3F49EFE0, 0x7501B288
private const val ACOS_PS5 = 3.47933107596021167570e-05      // 0x3F023DE1, 0x0DFDF709
private const val ACOS_QS1 = -2.40339491173441421878e+00     // 0xC0033A27, 0x1C8A2D4B
private const val ACOS_QS2 = 2.02094576023350569471e+00      // 0x40002AE5, 0x9C598AC8
private const val ACOS_QS3 = -6.88283971605453293030e-01     // 0xBFE6066C, 0x1B8D0159
private const val ACOS_QS4 = 7.70381505559019352791e-02      // 0x3FB3B8C5, 0xB12E9282
