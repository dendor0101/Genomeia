package io.github.some_example_name.physics

/*
 * ТИК ЦЕЛИКОМ НА КАРТЕ (кусок 7, docs/CUDA_PORT.md): что тику на карте нужно сверх выгрузок подшага — пластичность раз в тик
 * (applyPlasticity) и её состояние.
 */

/**
 * Пластичность тика: идёт ли (PLASTIC_RATE > 0), доля течения за тик, порог и выдержка; по связи — не обходится ли она
 * ([conGone]: мёртвое ребро, baked.edgeDead, или — со спящими — связь не в бодрствующем наборе: applyPlasticity тогда идёт
 * по бодрствующим блокам и шву), по треугольнику — не обходится ли он ([triOff], со спящими так же); выдержки.
 */
class PlasticExport(
    val on: Boolean, val k: Float, val yieldStrain: Float, val holdMax: Int,
    val conGone: ByteArray, val triOff: ByteArray, val conHold: ByteArray, val triHold: ByteArray,
    /** Обход со спящими — по бодрствующим наборам (иначе — всех связей): сменился — заливка по кускам берёт её целиком. */
    val byBlocks: Boolean = false,
)

fun BodyState.exportPlastic(): PlasticExport {
    var k = PLASTIC_RATE * DT
    if (k > 1.0f) k = 1.0f
    val m = conCount
    val layout = constraintBlocks
    // Со спящими applyPlasticity обходит связи и треугольники бодрствующих наборов (блоки с бодрствующими частицами и швы).
    val byBlocks = sleep.asleepCount > 0 && layout != null
    val linkOn = BooleanArray(m) { !byBlocks }
    val triOn = BooleanArray(triCount) { !byBlocks }
    if (byBlocks) for (b in 0 until layout!!.buckets) {
        if (!layout.active(b)) continue
        val links = layout.links
        for (slot in links.start[b] until links.start[b] + links.count[b]) { val c = links.items[slot]; if (c in 0 until m) linkOn[c] = true }
        val areas = layout.areas
        for (slot in areas.start[b] until areas.start[b] + areas.count[b]) { val t = areas.items[slot]; if (t in 0 until triCount) triOn[t] = true }
    }
    return PlasticExport(
        on = PLASTIC_RATE > 0.0f, k = k, yieldStrain = PLASTIC_YIELD, holdMax = PLASTIC_HOLD,
        conGone = ByteArray(m) { if (baked.edgeDead[conEdge[it]] || !linkOn[it]) 1 else 0 },
        triOff = ByteArray(triCount) { if (triOn[it]) 0 else 1 },
        // Выдержки растут вместе с массивами связей (applyPlasticity): новые — нули.
        conHold = conHold.copyOf(m), triHold = triHold.copyOf(triCount), byBlocks = byBlocks,
    )
}

/**
 * Удар будит спящего (BodySleep.noteSleepContacts) — что карте нужно, чтобы заметить это и отдать тик Kotlin: идёт ли
 * проверка (есть спящие), по частице — биты (1 — её организм спит, 2 — неподвижная: не будится), пороги в квадрате,
 * посчитанные во float, как у Kotlin.
 */
class SleepWakeExport(val on: Boolean, val bits: ByteArray, val wake2: Float, val ground2: Float)

fun BodyState.exportSleepWake(): SleepWakeExport {
    val s = sleep
    val on = s.asleepCount > 0
    val bits = ByteArray(n)
    if (on) for (i in 0 until n) {
        val o = organismOf[i]
        var b = 0
        if (o >= 0 && s.asleep[o]) b = b or 1
        if (isFixed(i)) b = b or 2
        bits[i] = b.toByte()
    }
    val wake = WAKE_DRIFT_CELLS * linkScale
    val ground = GROUND_WAKE_DRIFT_CELLS * linkScale
    return SleepWakeExport(on, bits, wake * wake, ground * ground)
}

/** Метки неуязвимости делящихся на этот тик (BoundaryContacts.immuneStamp == immuneNow) — в [out] байтами по частице. */
fun BodyState.exportImmune(out: ByteArray) {
    val ct = contacts
    val stamp = ct?.immuneStamp
    val now = ct?.immuneNow ?: -1
    for (i in 0 until n) out[i] = if (stamp != null && i < stamp.size && stamp[i] == now) 1 else 0
}

/** Выдержки пластичности у Kotlin сейчас (для сверки с картой). */
fun BodyState.plasticHolds(): Pair<ByteArray, ByteArray> = conHold.copyOf(conCount) to triHold.copyOf(triCount)

/** Спящих тел нет. */
fun BodyState.noSleepers(): Boolean = sleep.asleepCount == 0
