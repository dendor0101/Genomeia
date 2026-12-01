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
    // Пометки событий (markPending, шаг 1 нового закона Kotlin) карта не разбирает: при них её обновление — целиком, обе
    // сетки (закон широкой фазы карты, BoundaryContacts.deviceLawWhole).
    val pending = ct.hasPending
    val full = !ct.bpValid || !ct.staticValid || pending || ct.bpMargin <= 0.0f || ct.optionBpMargin < 0.0f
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
    val (sk, sv) = if (ct.staticValid && !pending && !keep) ct.staticEntries() else LongArray(0) to IntArray(0)
    val rp = ct.rest
    val state = ct.restState
    val g = ct.group
    return ContactPairsExport(
        verts = ct.verts.copyOf(ct.vertCount),
        update = !ct.skipCandidatesNow || !ct.bpValid || !ct.staticValid || pending,
        full = full,
        alwaysFull = ct.bpMargin <= 0.0f || ct.optionBpMargin < 0.0f,
        staticRebuild = !ct.staticValid || pending,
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

/**
 * Широкая фаза для заливки по кускам (30.11; её данные держит карта — keep, кусок 30): массивы по частице, строки смежности и
 * пар покоя — у [prev] (новое тело — выросшие, [g]), заново — задетые частицы [r] и их строки (r.adjRecords, r.restRecords,
 * contactRanges); вершины контура и признаки — заново (это контур, а не мир). Байты те же, что у exportContactPairs(keep =
 * true): прежде она копировала по событию весь мир (смежность, пары покоя, радиусы — у миллиона частиц десятки мегабайт), и
 * заливка посреди тика (вариант Б) стоила на миллионе ~34 мс на остановку.
 */
fun BodyState.exportContactPairsPatch(prev: ContactPairsExport, r: RefreshRanges, g: ExportGrowth = ExportGrowth()): ContactPairsExport {
    val ct = contacts ?: error("нет касаний")
    // Сторож «областей тика (островов) на карте нет» — у выгрузки целиком (проход по контуру, ~0.3 мс у миллиона): по
    // кускам его нет, а мир с карты острова и не берёт (deviceTickRefusal). Пометки событий — перестройка целиком, как у
    // выгрузки целиком.
    val pending = ct.hasPending
    val full = !ct.bpValid || !ct.staticValid || pending || ct.bpMargin <= 0.0f || ct.optionBpMargin < 0.0f
    val rp = ct.rest
    val state = ct.restState
    val grp = ct.group
    val adjStart = g.i(prev.adjStart, n + 1); val adjEnd = g.i(prev.adjEnd, n); val adj = g.i(prev.adj, ct.adj.size)
    val cellGroup = if (grp == null) null else g.i(prev.cellGroup ?: IntArray(0), n)
    val restStart = g.i(prev.restStart, n + 1); val restOther = g.i(prev.restOther, rp.other.size)
    val restTouch = g.b(prev.restTouch, state.size)
    val radius = g.f(prev.contactRadius, n)
    val sa = ct.adjStart; val se = ct.adjEnd; val rs = rp.start
    r.particles.forEach { a, b ->
        val to = minOf(b, n)
        for (i in a until to) {
            adjStart[i] = sa[minOf(i, sa.size - 1)]
            adjEnd[i] = if (i < se.size) se[i] else sa[minOf(i, sa.size - 1)]
            restStart[i] = rs[minOf(i, rs.size - 1)]
            radius[i] = ct.contactRadiusOf(i)
            if (cellGroup != null) cellGroup[i] = if (i < grp!!.size) grp[i] else 0
        }
        // Конец отрезка — начало следующей частицы (у последней — конец строк).
        adjStart[to] = sa[minOf(to, sa.size - 1)]; restStart[to] = rs[minOf(to, rs.size - 1)]
    }
    r.adjRecords.forEach { a, b -> val to = minOf(b, adj.size, ct.adj.size); if (to > a) System.arraycopy(ct.adj, a, adj, a, to - a) }
    r.restRecords.forEach { a, b ->
        for (s in a until minOf(b, restOther.size, rp.other.size)) restOther[s] = rp.other[s]
        for (s in a until minOf(b, restTouch.size, state.size)) restTouch[s] = if (state[s].toInt() == BoundaryContacts.REST_TOUCH) 1 else 0
    }
    return ContactPairsExport(
        verts = ct.verts.copyOf(ct.vertCount),
        update = !ct.skipCandidatesNow || !ct.bpValid || !ct.staticValid || pending,
        full = full,
        alwaysFull = ct.bpMargin <= 0.0f || ct.optionBpMargin < 0.0f,
        staticRebuild = !ct.staticValid || pending,
        bpX = FloatArray(0), bpY = FloatArray(0), bpSweep = FloatArray(0),
        movers = IntArray(0), gridKey = LongArray(0), gridV = IntArray(0), staticKey = LongArray(0), staticV = IntArray(0),
        pairA = IntArray(0), pairB = IntArray(0),
        adjStart = adjStart, adjEnd = adjEnd, adj = adj, cellGroup = cellGroup,
        restStart = restStart, restOther = restOther, restTouch = restTouch, restTouchOn = ct.restTouchN > 0,
        contactRadius = radius, cellSize = ct.cellSize, bpMargin = ct.bpMargin,
        keep = true,
    )
}

/** Можно ли выгрузку широкой фазы [prev] дополнить по кускам: та же раскладка строк (группы касаний есть или нет так же). */
fun BodyState.pairsPatchable(prev: ContactPairsExport): Boolean {
    val ct = contacts ?: return false
    return (ct.group == null) == (prev.cellGroup == null) && prev.adj.size <= ct.adj.size &&
        prev.restOther.size <= ct.rest.other.size && prev.restTouch.size <= ct.restState.size && prev.contactRadius.size <= n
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
