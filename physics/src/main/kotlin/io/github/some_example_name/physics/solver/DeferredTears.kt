package io.github.some_example_name.physics

/**
 * ЭТАЛОН ВАРИАНТА Б ДЛЯ СВЕРКИ КАРТЫ (только проверки; docs/CUDA_PORT.md «Вариант Б», решение автора 29.11). Закон карты для
 * событий пределов длины посреди тика: в миг события гаснут связи ребра и его треугольники, а остальное (отметка разрыва,
 * гибель ребра у Kotlin — деление организма, пределы соседних связей, кольца мышц, — контур) — в конце подшага события
 * ([applyDeviceTears], тот же учёт, что после подшага карты). Закон Kotlin — всё сразу. Здесь закон карты в Kotlin: с ним
 * сверка «карта = Kotlin» на тиках с событиями снова побитовая (CudaDeviceCheck, вариант Б), а разница законов меряется
 * отдельно — против мира Kotlin без отложенного учёта.
 *
 * BodyState.deferredTears = null (всегда, кроме сверки) — закон Kotlin: в пути нарушения предела лишь проверка на null, в
 * подшаге — одна проверка на null.
 */
class DeferredTears {
    /** События подшага: (связь shl 3) or вид (DEVICE_EV_*), в порядке прохода. */
    private var events = IntArray(64)
    private var count = 0
    /** Треугольники, погашенные в миг события (baked.triAlive): перед учётом им возвращают жизнь — его гибель их и гасит. */
    private var tris = IntArray(64)
    private var triCount = 0

    /** Событий, отложенных с начала (для отчёта сверки). */
    var deferred = 0L; private set

    // Гибель касанием и пробой подшага (кусок 2): клетки — множеством по возрастанию номера, рёбра — в порядке списка касаний.
    private var kills = IntArray(16)
    private var killCount = 0
    private var pierceA = IntArray(16); private var pierceB = IntArray(16)
    private var pierceCount = 0

    /**
     * Гибель и пробой подшага из касаний [ct] (finishContactStage) — в конец подшага, как у карты: подшаг идёт с клетками
     * живыми и рёбрами целыми. Список пробоя у касаний чистится (его разобрали), заявки на гибель касания чистят сами.
     */
    internal fun deferContacts(ct: BoundaryContacts) {
        val kn = ct.killN; val kl = ct.killList
        for (k in 0 until kn) {
            if (killCount == kills.size) kills = kills.copyOf(2 * killCount)
            kills[killCount++] = kl[k]
            deferred++
        }
        for (k in 0 until ct.pierceN) {
            if (pierceCount == pierceA.size) { pierceA = pierceA.copyOf(2 * pierceCount); pierceB = pierceB.copyOf(2 * pierceCount) }
            pierceA[pierceCount] = ct.pierceA[k]; pierceB[pierceCount] = ct.pierceB[k]; pierceCount++
            deferred++
        }
        ct.clearPierce()
    }

    internal fun add(c: Int, kind: Int) {
        if (count == events.size) events = events.copyOf(2 * count)
        events[count++] = (c shl 3) or kind
        deferred++
    }

    internal fun addTri(t: Int) {
        if (triCount == tris.size) tris = tris.copyOf(2 * triCount)
        tris[triCount++] = t
    }

    /**
     * Журнал событий по подшагам (только сверка): «подшаг:разрывы|гибель|пробой» — как CudaTickDevice.bLog у карты. null — не
     * вести.
     */
    var log: MutableList<String>? = null

    /**
     * Конец подшага [step], в порядке учёта карты (CudaTickDevice.eventsB): разрывы пределов (треугольники снова живы,
     * события — по возрастанию связи), затем гибель касанием (по возрастанию клетки, без повторов), затем пробой.
     */
    internal fun flush(st: BodyState, step: Int) {
        if (count == 0 && killCount == 0 && pierceCount == 0) return
        java.util.Arrays.sort(events, 0, count)
        java.util.Arrays.sort(kills, 0, killCount)
        var m = 0
        for (k in 0 until killCount) if (m == 0 || kills[m - 1] != kills[k]) kills[m++] = kills[k]
        killCount = 0
        log?.add("$step:" + (0 until count).joinToString(",") { events[it].toString() } + "|" +
            (0 until m).joinToString(",") { kills[it].toString() } + "|" + (if (pierceCount > 0) "p" else ""))
        if (count > 0) {
            for (k in 0 until triCount) st.baked.triAlive[tris[k]] = true
            triCount = 0
            val n = count
            count = 0
            st.applyDeviceTears(events, n)
        }
        if (m > 0) st.applyDeviceKills(kills, m)
        if (pierceCount > 0) {
            val n = pierceCount
            pierceCount = 0
            st.applyDevicePierce(pierceA, pierceB, n)
        }
        // Широкая фаза — законом карты: после событий её ближайшее обновление пар — целиком (BoundaryContacts.deviceLawWhole).
        st.contacts?.deviceLawWhole()
    }
}

/**
 * Отложить событие предела длины [c] вида [kind] (эталон варианта Б): связи ребра и его треугольники гаснут сразу (как
 * edgeEvent в block.cuh: тот же обход цепочки связей ребра и его треугольников), отметка «порвана» — без гибели. false —
 * отложенного учёта нет: событие — по закону Kotlin.
 */
internal fun BodyState.deferTear(c: Int, kind: Int): Boolean {
    val d = deferredTears ?: return false
    d.add(c, kind)
    if (kind == DEVICE_EV_MARK) return true
    val e = conEdge[c]
    var l = conOfEdge[e]
    while (l >= 0) { conDead[l] = true; l = conNextForEdge[l] }
    val b = baked
    for (s in b.edgeTriStart[e] until b.edgeTriStart[e + 1]) {
        val t = b.edgeTris[s]
        if (b.triAlive[t]) { b.triAlive[t] = false; d.addTri(t) }
    }
    return true
}
