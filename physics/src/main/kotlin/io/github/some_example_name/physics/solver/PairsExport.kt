package io.github.some_example_name.physics

/**
 * ШИРОКАЯ ФАЗА КАСАНИЙ ДЛЯ КАРТЫ (опыт с CUDA, CUDA_PORT.md, кусок 5и): состояние BoundaryContacts.updateCandidates до
 * обновления списка пар и что читают поиск соседей и отсев. Привязка вершины контура — её место и длина пути подшага на
 * момент привязки, след — ячейки этого пути в подвижной сетке; неподвижные вершины — в своей сетке. Сетки выгружаются
 * записями «ячейка → вершина»: порядок записей в ячейке на итог не влияет (список пар потом упорядочивается по ключу).
 */
class ContactPairsExport(
    /** Вершины контура в их порядке (BoundaryContacts.verts). */
    val verts: IntArray,
    /** Список пар обновляется в этом подшаге: не пропуск (skipCandidatesNow) или широкая фаза недействительна. */
    val update: Boolean,
    /** Полная перестройка: перекладываются все подвижные, подвижная сетка — с нуля. */
    val full: Boolean,
    /** Неподвижная сетка собирается заново (в полной перестройке, когда она недействительна). */
    val staticRebuild: Boolean,
    /** Привязки (bpX, bpY, bpSweep) по частице. */
    val bpX: FloatArray, val bpY: FloatArray, val bpSweep: FloatArray,
    /** Подвижные вершины контура по возрастанию номера (их перебирает отсев уехавших). */
    val movers: IntArray,
    /** Записи подвижной и неподвижной сеток: ключ ячейки и вершина. */
    val gridKey: LongArray, val gridV: IntArray, val staticKey: LongArray, val staticV: IntArray,
    /** Список пар до обновления (меньший номер, больший). */
    val pairA: IntArray, val pairB: IntArray,
    /** Ткань: смежность [adjStart[i], adjEnd[i]) в adj, группы касаний (null — нет), пары покоя, касающиеся в покое. */
    val adjStart: IntArray, val adjEnd: IntArray, val adj: IntArray, val cellGroup: IntArray?,
    val restStart: IntArray, val restOther: IntArray, val restTouch: ByteArray, val restTouchOn: Boolean,
    /** Радиус касания по частице. */
    val contactRadius: FloatArray,
    /** Сторона ячейки и запас широкой фазы. */
    val cellSize: Float, val bpMargin: Float,
    /** Перестройка всегда полная (запаса нет): цепочке тика на карте (кусок 7) — после первого обновления тоже. */
    val alwaysFull: Boolean = false,
    /**
     * Данные широкой фазы ведёт карта (кусок 30, BodyState.deviceKeepsBroadphase): привязки, подвижные, записи сеток и
     * пары здесь пустые — карта оставляет свои, а признаки полной перестройки берёт отсюда.
     */
    val keep: Boolean = false,
)

/**
 * Состояние широкой фазы для карты: звать в ловушке beforePairs (до обновления списка пар). [keep] — данные широкой фазы
 * ведёт карта (кусок 30): привязки, подвижные, сетки и пары не выгружаются, только признаки и то, что читают поиск и отсев.
 */
fun BodyState.exportContactPairs(keep: Boolean = false): ContactPairsExport {
    val ct = contacts ?: error("нет касаний")
    for (a in 0 until ct.vertCount) check(ct.inScopeOf(ct.verts[a])) { "области тика (острова) на карту не перенесены" }
    fun take(a: FloatArray) = if (keep) FloatArray(0) else FloatArray(n) { if (it < a.size) a[it] else 0.0f }
    val full = !ct.bpValid || !ct.staticValid || ct.bpMargin <= 0.0f || ct.optionBpMargin < 0.0f
    // Полная перестройка подвижных, их сетки и старых пар не читает (подвижные — заново по обратной массе, старые пары
    // отброшены). А сами они могут быть от мира до уплотнения: номера частиц больше нынешнего числа (устройство тика
    // заливает мир после уплотнения в конце тика). Поэтому при полной — пустые; их и не собирают (кусок 30: записи сеток
    // по всем кускам — проход по всему контуру на каждую заливку).
    val moving = !full && !keep
    var gk = LongArray(0); var gv = IntArray(0)
    var c = 0
    if (moving) {
        var live = 0
        for (s in 0 until ct.shardCount) live += ct.shard(s).live
        gk = LongArray(live); gv = IntArray(live)
        for (s in 0 until ct.shardCount) {
            val g = ct.shard(s)
            val tv = IntArray(g.live); val tk = LongArray(g.live)
            val m = g.liveEntries(tv, tk)
            System.arraycopy(tv, 0, gv, c, m); System.arraycopy(tk, 0, gk, c, m); c += m
        }
    }
    // Неподвижная сетка при её пересборке собирается с нуля — по той же причине пустая.
    val (sk, sv) = if (ct.staticValid && !keep) ct.staticEntries() else LongArray(0) to IntArray(0)
    val rp = ct.rest
    val state = ct.restState
    val g = ct.group
    return ContactPairsExport(
        verts = ct.verts.copyOf(ct.vertCount),
        update = !ct.skipCandidatesNow || !ct.bpValid || !ct.staticValid,
        full = full,
        alwaysFull = ct.bpMargin <= 0.0f || ct.optionBpMargin < 0.0f,
        staticRebuild = !ct.staticValid,
        bpX = take(ct.bpX), bpY = take(ct.bpY), bpSweep = take(ct.bpSweep),
        movers = if (moving) ct.movers.copyOf(ct.moverCount) else IntArray(0),
        gridKey = if (moving) gk.copyOf(c) else LongArray(0), gridV = if (moving) gv.copyOf(c) else IntArray(0),
        staticKey = sk, staticV = sv,
        pairA = if (moving) ct.pairA.copyOf(ct.pairN) else IntArray(0), pairB = if (moving) ct.pairB.copyOf(ct.pairN) else IntArray(0),
        adjStart = IntArray(n + 1) { ct.adjStart[minOf(it, ct.adjStart.size - 1)] },
        adjEnd = IntArray(n) { if (it < ct.adjEnd.size) ct.adjEnd[it] else ct.adjStart[minOf(it, ct.adjStart.size - 1)] },
        adj = ct.adj.copyOf(),
        cellGroup = g?.let { IntArray(n) { i -> if (i < it.size) it[i] else 0 } },
        restStart = IntArray(n + 1) { rp.start[minOf(it, rp.start.size - 1)] }, restOther = rp.other.copyOf(),
        restTouch = ByteArray(state.size) { if (state[it].toInt() == BoundaryContacts.REST_TOUCH) 1 else 0 },
        restTouchOn = ct.restTouchN > 0,
        contactRadius = FloatArray(n) { ct.contactRadiusOf(it) },
        cellSize = ct.cellSize, bpMargin = ct.bpMargin,
        keep = keep,
    )
}

/** Итог широкой фазы у Kotlin (после обновления): список пар, привязки, подвижные вершины, записи обеих сеток. */
class ContactPairsSnapshot(
    val pairA: IntArray, val pairB: IntArray, val bpX: FloatArray, val bpY: FloatArray, val bpSweep: FloatArray,
    val movers: IntArray, val gridKey: LongArray, val gridV: IntArray, val staticKey: LongArray, val staticV: IntArray,
)

fun BodyState.contactPairsSnapshot(): ContactPairsSnapshot {
    val x = exportContactPairs()
    return ContactPairsSnapshot(x.pairA, x.pairB, x.bpX, x.bpY, x.bpSweep, x.movers, x.gridKey, x.gridV, x.staticKey, x.staticV)
}
