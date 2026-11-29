package io.github.some_example_name.physics

/**
 * ЁМКОСТЬ С ЗАПАСОМ (задача «без пересборок мира», 28.11.2026).
 *
 * Новое тело раньше копировало каждый массив мира точно под новый размер: ~60 массивов по частицам, связи,
 * треугольники, рёбра, контакты. Замер 28.11 (EventCostBench, вызов «новое тело»): S24 на 100k частиц — 88 мс, из них
 * 19 массивы частиц, 16 рёбра, 13 списки связей, 20 контакты; A21s на 30k — 68 мс. Это проход по всему миру ради
 * одного организма. С запасом массив растёт в полтора раза и изредка, а новое тело пишет только своё место.
 *
 * Запас не входит в состояние мира: всё, что пишет снимок, хэш или сверку, берёт живую длину (n, conCount, ...), а
 * места за ней — значения по умолчанию, пока их не займёт новое тело.
 */
internal fun grownCapacity(have: Int, need: Int): Int = if (need <= have) have else maxOf(need, have + (have ushr 1), 64)

internal fun FloatArray.atLeast(cap: Int): FloatArray = if (size >= cap) this else copyOf(cap)
internal fun IntArray.atLeast(cap: Int): IntArray = if (size >= cap) this else copyOf(cap)
internal fun BooleanArray.atLeast(cap: Int): BooleanArray = if (size >= cap) this else copyOf(cap)
internal fun ByteArray.atLeast(cap: Int): ByteArray = if (size >= cap) this else copyOf(cap)
internal fun LongArray.atLeast(cap: Int): LongArray = if (size >= cap) this else copyOf(cap)

/** Длина массива с запасом в снимке и сверке: пустой (не заведён) — 0, иначе живая [live]. */
internal fun liveLength(size: Int, live: Int): Int = if (size == 0) 0 else live
