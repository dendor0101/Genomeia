package io.github.some_example_name.physics

/*
 * ТИК ЦЕЛИКОМ НА КАРТЕ (кусок 7, CUDA_PORT.md): что тику на карте нужно сверх выгрузок подшага — пластичность раз в тик
 * (applyPlasticity) и её состояние.
 */

/**
 * Пластичность тика: идёт ли (PLASTIC_RATE > 0; спящих нет — со сном она идёт по бодрствующим блокам, на карте этого нет),
 * доля течения за тик, порог и выдержка; по связи — мёртво ли её ребро (baked.edgeDead), выдержки связей и треугольников.
 */
class PlasticExport(
    val on: Boolean, val k: Float, val yieldStrain: Float, val holdMax: Int,
    val conGone: ByteArray, val conHold: ByteArray, val triHold: ByteArray,
)

fun BodyState.exportPlastic(): PlasticExport {
    var k = PLASTIC_RATE * DT
    if (k > 1.0f) k = 1.0f
    val m = conCount
    return PlasticExport(
        on = PLASTIC_RATE > 0.0f, k = k, yieldStrain = PLASTIC_YIELD, holdMax = PLASTIC_HOLD,
        conGone = ByteArray(m) { if (baked.edgeDead[conEdge[it]]) 1 else 0 },
        // Выдержки растут вместе с массивами связей (applyPlasticity): новые — нули.
        conHold = conHold.copyOf(m), triHold = triHold.copyOf(triCount),
    )
}

/** Выдержки пластичности у Kotlin сейчас (для сверки с картой). */
fun BodyState.plasticHolds(): Pair<ByteArray, ByteArray> = conHold.copyOf(conCount) to triHold.copyOf(triCount)

/** Спящих тел нет: тик на карте сна не знает (спящие блоки он бы считал, а Kotlin пропускает). */
fun BodyState.noSleepers(): Boolean = sleep.asleepCount == 0
