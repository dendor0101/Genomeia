package io.github.some_example_name.physics

/*
 * ЗАЛИВКА ПО КУСКАМ (задание автора 29.11: события на карте — инкрементально и локально; docs/CUDA_PORT.md).
 *
 * Значения выгрузки мира для карты по отрезкам: частицы, связи, треугольники, номера треугольников, места изгибов, створок
 * и рёбер контура. Одна правда для выгрузки целиком (exportSubstep зовёт эти же функции на весь мир) и для устройства,
 * которое после события выгружает заново только задетые тела ([exportSubstepPatch]): числа на местах — те же.
 */

/** Отрезки номеров [from, to), записанные как пришлось; при обходе ([forEach]) — по возрастанию, соседние и перекрытые слиты. */
class IndexRuns {
    @PublishedApi internal var a = IntArray(32)
    @PublishedApi internal var n = 0

    fun add(from: Int, to: Int) {
        if (to <= from) return
        if (2 * n + 2 > a.size) a = a.copyOf(2 * a.size)
        a[2 * n] = from; a[2 * n + 1] = to; n++
    }

    val isEmpty: Boolean get() = n == 0

    fun clear() { n = 0 }

    /** Отрезки по возрастанию, слитые; [body] (from, to). */
    inline fun forEach(body: (Int, Int) -> Unit) {
        if (n == 0) return
        sort()
        var from = a[0]; var to = a[1]
        for (k in 1 until n) {
            val f = a[2 * k]; val t = a[2 * k + 1]
            if (f <= to) { if (t > to) to = t } else { body(from, to); from = f; to = t }
        }
        body(from, to)
    }

    /** Сколько номеров в отрезках (с повторами, если отрезки перекрыты). */
    val total: Long get() { var s = 0L; for (k in 0 until n) s += a[2 * k + 1] - a[2 * k]; return s }

    @PublishedApi internal fun sort() {
        // Вставками: отрезков за заливку — единицы-сотни, и почти всегда они уже по порядку. Сортировка ключом «от, до» в
        // одном long на миллионе ничего не дала (30.11, две пары замеров: новое тело и остановка варианта Б — в шуме).
        for (k in 1 until n) {
            val f = a[2 * k]; val t = a[2 * k + 1]
            var j = k - 1
            while (j >= 0 && a[2 * j] > f) { a[2 * j + 2] = a[2 * j]; a[2 * j + 3] = a[2 * j + 1]; j-- }
            a[2 * j + 2] = f; a[2 * j + 3] = t
        }
    }
}

/**
 * Что выгрузить заново при заливке по кускам: отрезки частиц, связей, треугольников (рабочих и по постоянному номеру) и места
 * изгибов, створок и рёбер контура (места наборов, сменивших версию; номера мест — какие пришлось).
 */
class RefreshRanges {
    val particles = IndexRuns(); val links = IndexRuns(); val triangles = IndexRuns(); val triangleIds = IndexRuns()
    val bends = IndexRuns(); val flaps = IndexRuns(); val edges = IndexRuns()
    /** Записи пар покоя и рёбер контура касаний — строки задетых частиц (contactRanges). */
    val restRecords = IndexRuns(); val bndRecords = IndexRuns()
    /** Записи смежности касаний (широкая фаза) — строки задетых частиц (contactRanges). */
    val adjRecords = IndexRuns()
    /** Пусто: массив состояния, который карта ведёт сама (заливка по кускам его не трогает). */
    val none = IndexRuns()
    fun clear() {
        particles.clear(); links.clear(); triangles.clear(); triangleIds.clear(); bends.clear(); flaps.clear(); edges.clear()
        restRecords.clear(); bndRecords.clear(); adjRecords.clear()
    }
}

/**
 * Строки касаний задетых частиц [r]: записи пар покоя и рёбер контура (у строк постоянная ёмкость — отрезки подряд). Записи
 * нового тела дописаны в конец (BodyAppend) — их хвост за прежними [restBefore] и [bndBefore] записями тоже отрезок.
 */
fun BodyState.contactRanges(r: RefreshRanges, restBefore: Int = -1, bndBefore: Int = -1) {
    val ct = contacts ?: return
    val rs = ct.restPairs.start; val bs = ct.bndStart; val sa = ct.adjStart
    r.particles.forEach { a, b ->
        if (rs.isNotEmpty()) r.restRecords.add(rs[minOf(a, rs.size - 1)], rs[minOf(b, rs.size - 1)])
        if (bs.size > b) r.bndRecords.add(bs[a], bs[b])
        // Строки смежности — с постоянной ёмкостью у частицы (LocalSurface.start): отрезок частиц — отрезок записей.
        if (sa.isNotEmpty()) r.adjRecords.add(sa[minOf(a, sa.size - 1)], sa[minOf(b, sa.size - 1)])
    }
    if (restBefore >= 0) r.restRecords.add(restBefore, ct.restPairs.other.size)
    if (bndBefore >= 0) r.bndRecords.add(bndBefore, ct.bndOther.size)
}

/**
 * Касания цепочки (exportContacts с chain) для заливки по кускам: массивы по частице — у [prev] (новое тело — выросшие, [g]),
 * заново — отрезки частиц [r]; давление и неуязвимость — прежние объекты (давление карта обнуляет в начале тика,
 * неуязвимость пишет каждый тик); список касаний цепочке не нужен (она собирает касания сама); малое и числа — заново.
 */
fun BodyState.exportContactsPatch(prev: ContactExport, r: RefreshRanges, g: ExportGrowth = ExportGrowth()): ContactExport {
    val ct = contacts ?: error("нет касаний")
    val org = ct.organismOf
    val radius = g.f(prev.contactRadius, n); val orgKey = g.i(prev.orgKey, n)
    r.particles.forEach { a, b ->
        for (i in a until minOf(b, radius.size)) radius[i] = ct.contactRadiusOf(i)
        for (i in a until minOf(b, orgKey.size)) orgKey[i] = org?.get(i) ?: i
    }
    return chainContacts(g.b(prev.immune, n), radius, orgKey,
        if (prev.pressure.isEmpty()) prev.pressure else g.f(prev.pressure, n),
        if (prev.pressureN.isEmpty()) prev.pressureN else g.i(prev.pressureN, n))
}

/**
 * Подготовка касаний цепочки (exportContactPrepare с chain) для заливки по кускам: массивы по частице и строки пар покоя и
 * рёбер контура — у [prev], заново — отрезки [r] (contactRanges); вершины контура, подвижные и малое — заново (вершин — по
 * контуру мира: их порядок меняет каждое обновление контура, сверка заливки отсеивает несменившееся). [resync] — после тика
 * Kotlin (exportSubstepPatch): границы отсева пробоя, которые ведёт карта, — целиком из Kotlin. Новое тело — массивы растут
 * ([g]); строки и записи нового тела — в [r] (contactRanges с прежними числами записей).
 */
fun BodyState.exportContactPreparePatch(prev: ContactPrepareExport, r: RefreshRanges, resync: Boolean = false,
                                        g: ExportGrowth = ExportGrowth()): ContactPrepareExport {
    val ct = contacts ?: error("нет касаний")
    val rp = ct.restPairs
    val state = ct.restState
    val pierce = prev.bndStart.isNotEmpty()
    val restStart = g.i(prev.restStart, n + 1)
    val restOther = g.i(prev.restOther, rp.other.size); val restDist = g.f(prev.restDist, rp.dist.size)
    val restSpacing = g.b(prev.restSpacing, state.size)
    val bndStart = if (pierce) g.i(prev.bndStart, n + 1) else prev.bndStart
    val bndEnd = if (pierce) g.i(prev.bndEnd, n) else prev.bndEnd
    val bndOther = if (pierce) g.i(prev.bndOther, ct.bndOther.size) else prev.bndOther
    val bndOpp = if (pierce) g.i(prev.bndOpp, ct.bndOpp.size) else prev.bndOpp
    val reach = g.f(prev.pierceReach, n); val move = g.f(prev.pierceMove, n)
    val cellGroup = prev.cellGroup?.let { g.i(it, n) }; val noContact = prev.noContact?.let { g.b(it, n) }
    // Kotlin с 01.12.2026 считает границы по требованию (BoundaryContacts.moverReach): массивы заполняет выгрузка.
    if (pierce) ct.exportPierceBounds(px, py, prevX, prevY)
    val pr = ct.pierceReach; val pm = ct.pierceMove
    // Границы отсева ведёт карта: после тика Kotlin — его числа целиком; у новых частиц — его числа (хвост).
    copyPadded(pr, reach, if (resync) 0 else prev.pierceReach.size, minOf(n, reach.size))
    copyPadded(pm, move, if (resync) 0 else prev.pierceMove.size, minOf(n, move.size))
    r.particles.forEach { a, b ->
        for (i in a until minOf(b + 1, restStart.size)) restStart[i] = rp.start[minOf(i, rp.start.size - 1)]
        if (pierce) {
            for (i in a until minOf(b + 1, bndStart.size)) bndStart[i] = ct.bndStart[i]
            for (i in a until minOf(b, bndEnd.size)) bndEnd[i] = if (i < ct.bndEnd.size) ct.bndEnd[i] else ct.bndStart[i]
        }
        val gs = ct.group
        if (cellGroup != null && gs != null) for (i in a until minOf(b, cellGroup.size)) cellGroup[i] = if (i < gs.size) gs[i] else 0
        val ncs = ct.noContact
        if (noContact != null && ncs != null) for (i in a until minOf(b, noContact.size)) noContact[i] = if (i < ncs.size && ncs[i]) 1 else 0
    }
    r.restRecords.forEach { a, b ->
        for (s in a until minOf(b, restOther.size)) restOther[s] = rp.other[s]
        for (s in a until minOf(b, restDist.size)) restDist[s] = rp.dist[s]
        for (s in a until minOf(b, restSpacing.size)) restSpacing[s] = if (state[s].toInt() == BoundaryContacts.REST_SPACING) 1 else 0
    }
    if (pierce) r.bndRecords.forEach { a, b ->
        for (s in a until minOf(b, bndOther.size)) bndOther[s] = ct.bndOther[s]
        for (s in a until minOf(b, bndOpp.size)) bndOpp[s] = ct.bndOpp[s]
    }
    return chainPrepare(restStart, restOther, restDist, restSpacing, bndStart, bndEnd, bndOther, bndOpp, reach, move,
        cellGroup, noContact)
}

/**
 * Пластичность для заливки по кускам (exportPlastic): по связи и треугольнику — у [prev], заново — отрезки связей и
 * треугольников задетых тел [r]. Обходится ли связь со спящими — по её набору (DenseBlockIndex.owner): набор бодрствует; так
 * же у exportPlastic по спискам бодрствующих наборов. Выдержки — те же числа, что у карты (их приносит приём итога); [resync] —
 * после тика Kotlin (exportSubstepPatch): выдержки посчитал он — целиком.
 */
fun BodyState.exportPlasticPatch(prev: PlasticExport, r: RefreshRanges, resync: Boolean = false,
                                 g: ExportGrowth = ExportGrowth()): PlasticExport {
    val m = conCount; val t = triCount
    val layout = constraintBlocks
    val byBlocks = sleep.asleepCount > 0 && layout != null
    // Новое тело — массивы растут ([g]); его связи и треугольники — отрезки [r] (хвосты кладёт exportSubstepPatch).
    val conGone = g.b(prev.conGone, m); val triOff = g.b(prev.triOff, t)
    val holdC = g.b(prev.conHold, m); val holdT = g.b(prev.triHold, t)
    if (resync) {
        val hc = minOf(m, holdC.size); val hcs = minOf(hc, conHold.size)
        System.arraycopy(conHold, 0, holdC, 0, hcs); java.util.Arrays.fill(holdC, hcs, hc, 0)
        val ht = minOf(t, holdT.size); val hts = minOf(ht, triHold.size)
        System.arraycopy(triHold, 0, holdT, 0, hts); java.util.Arrays.fill(holdT, hts, ht, 0)
    }
    r.links.forEach { a, b ->
        for (c in a until minOf(b, m)) {
            val on = !byBlocks || layout!!.links.owner[c].let { o -> o >= 0 && layout.active(o) }
            conGone[c] = if (baked.edgeDead[conEdge[c]] || !on) 1 else 0
            holdC[c] = if (c < conHold.size) conHold[c] else 0
        }
    }
    r.triangles.forEach { a, b ->
        for (k in a until minOf(b, t)) {
            val on = !byBlocks || layout!!.areas.owner[k].let { o -> o >= 0 && layout.active(o) }
            triOff[k] = if (on) 0 else 1
            holdT[k] = if (k < triHold.size) triHold[k] else 0
        }
    }
    var k = PLASTIC_RATE * DT
    if (k > 1.0f) k = 1.0f
    return PlasticExport(on = PLASTIC_RATE > 0.0f, k = k, yieldStrain = PLASTIC_YIELD, holdMax = PLASTIC_HOLD,
        conGone = conGone, triOff = triOff, conHold = holdC, triHold = holdT, byBlocks = byBlocks)
}

/**
 * Пластичность можно выгрузить по кускам поверх [prev]: связей и треугольников не меньше (больше — новое тело), и обход тот
 * же (по бодрствующим наборам или всех): уснул первый или проснулся последний — пропуск меняется и у связей вне наборов
 * (например, у снятой мёртвой связи с живым ребром), не только у задетых тел.
 */
fun BodyState.plasticPatchable(prev: PlasticExport): Boolean = prev.conGone.size <= conCount && prev.triOff.size <= triCount &&
    prev.byBlocks == (sleep.asleepCount > 0 && constraintBlocks != null)

/**
 * Удар будит спящего (exportSleepWake) для заливки по кускам: биты — у [prev] (новое тело — выросшие, [g]), заново — отрезки
 * частиц [r]. Включилась или выключилась проверка (уснул первый, проснулся последний) — заново целиком: без спящих биты нулевые.
 */
fun BodyState.exportSleepWakePatch(prev: SleepWakeExport, r: RefreshRanges, g: ExportGrowth = ExportGrowth()): SleepWakeExport {
    val s = sleep
    val on = s.asleepCount > 0
    if (on != prev.on || prev.bits.size > n) return exportSleepWake()
    val bits = g.b(prev.bits, n)
    if (on) r.particles.forEach { a, b ->
        for (i in a until minOf(b, n)) {
            val o = organismOf[i]
            var bit = 0
            if (o >= 0 && s.asleep[o]) bit = bit or 1
            if (isFixed(i)) bit = bit or 2
            bits[i] = bit.toByte()
        }
    }
    val wake = WAKE_DRIFT_CELLS * linkScale
    val ground = GROUND_WAKE_DRIFT_CELLS * linkScale
    return SleepWakeExport(on, bits, wake * wake, ground * ground)
}

/**
 * Касания и их подготовку можно выгрузить по кускам поверх [c] и [p]: частиц, записей пар покоя и рёбер контура не меньше
 * (больше — новое тело: массивы растут), поиск пробоя, давление, группы касаний и «без касаний» — те же (есть или нет).
 */
fun BodyState.contactsPatchable(c: ContactExport, p: ContactPrepareExport): Boolean {
    val ct = contacts ?: return false
    val rp = ct.restPairs
    return c.contactRadius.size <= n && p.restStart.size <= n + 1 && p.restOther.size <= rp.other.size &&
        p.restDist.size <= rp.dist.size && p.restSpacing.size <= ct.restState.size &&
        (if (ct.pierceSearchOn) p.bndStart.isNotEmpty() && p.bndStart.size <= n + 1 && p.bndOther.size <= ct.bndOther.size &&
            p.bndOpp.size <= ct.bndOpp.size
         else p.bndStart.isEmpty()) &&
        c.pressure.isEmpty() == (ct.pressure == null) &&
        (p.cellGroup != null) == (ct.group != null) && (p.noContact != null) == (ct.noContact != null)
}

/** Частицы [[from], [to]) — в массивы выгрузки [e] (у частиц, скоростей, среды и учёта импульса). Перед — prepareAwakeSpans. */
fun BodyState.fillParticles(e: SubstepExport, from: Int, to: Int) {
    if (to <= from) return
    val k = to - from
    System.arraycopy(px, from, e.px, from, k); System.arraycopy(py, from, e.py, from, k)
    System.arraycopy(prevX, from, e.prevX, from, k); System.arraycopy(prevY, from, e.prevY, from, k)
    System.arraycopy(vx, from, e.vx, from, k); System.arraycopy(vy, from, e.vy, from, k)
    System.arraycopy(invMass, from, e.invMass, from, k); System.arraycopy(radius, from, e.radius, from, k)
    for (i in from until to) e.inContact[i] = if (inContact[i]) 1 else 0
    System.arraycopy(boneOf, from, e.boneOf, from, k)
    val cr = contacts
    for (i in from until to) e.contactRadius[i] = cr?.contactRadiusOf(i) ?: 0.0f
    copyPadded(matchWeight, e.matchWeight, from, to)
    copyPadded(contactRamp, e.contactRamp, from, to)
    copyPadded(body.x, e.bodyX, from, to); copyPadded(body.y, e.bodyY, from, to)
    // скорости и среда подшага: бодрствующие — по диапазонам сна
    val v = e.vel
    java.util.Arrays.fill(v.awake, from, to, 0)
    val s = sleep
    for (q in 0 until s.spanCount) {
        val a = maxOf(from, s.spanStart[q]); val b = minOf(to, s.spanEnd[q])
        if (a < b) java.util.Arrays.fill(v.awake, a, b, 1)
    }
    fillPadded(dragScale, v.dragScale, from, to, 1.0f)
    fillPadded(cellGrip, v.cellGrip, from, to, 0.0f)
    fillPadded(cellHomeCompliance, v.cellHomeCompliance, from, to, 0.0f)
    fillPadded(cellHomeX, v.cellHomeX, from, to, 0.0f); fillPadded(cellHomeY, v.cellHomeY, from, to, 0.0f)
    val tm = tickMomentum
    copyPadded(tm.beforeX, v.beforeX, from, to); copyPadded(tm.beforeY, v.beforeY, from, to)
    copyPadded(tm.targetX, v.targetX, from, to); copyPadded(tm.targetY, v.targetY, from, to); copyPadded(tm.targetL, v.targetL, from, to)
    // среда раз в тик
    val g = e.drag
    copyPadded(organismOf, g.organismOf, from, to)
    fillPadded(tickJitterX, g.tickJitterX, from, to, 0.0f); fillPadded(tickJitterY, g.tickJitterY, from, to, 0.0f)
    fillPadded(sleepAnchorX, g.sleepAnchorX, from, to, 0.0f); fillPadded(sleepAnchorY, g.sleepAnchorY, from, to, 0.0f)
    // учёт импульса: вне групп — мёртвые клетки. Корни групп (parent) — не по кускам: у бодрствующих их ставит начало тика
    // (momentum_begin), а у спящих их не читает ни одно ядро (слияние касанием идёт только между частицами с массой).
    for (i in from until to) e.momentum.outside[i] = if (cellDead[i]) 1 else 0
}

/**
 * ПОСЛЕ ТИКА KOTLIN (resync, 29.11): только то, что карта ведёт сама, — частицы [[from], [to]): положения, скорости, касание
 * пола, мягкий старт касаний, учёт импульса (снимок скоростей и цели), среда (дрожь тика, место покоя). Топология и материал
 * идут по журналу ([fillParticles]); прежде resync переписывал целиком и их (на миллионе частиц — проходы по 25 массивам, с
 * вызовом на каждую частицу у радиуса касания). Те же массивы устройство заливает в resync целиком (CudaSubstep.upload).
 */
fun BodyState.fillParticleState(e: SubstepExport, from: Int, to: Int) {
    if (to <= from) return
    val k = to - from
    System.arraycopy(px, from, e.px, from, k); System.arraycopy(py, from, e.py, from, k)
    System.arraycopy(prevX, from, e.prevX, from, k); System.arraycopy(prevY, from, e.prevY, from, k)
    System.arraycopy(vx, from, e.vx, from, k); System.arraycopy(vy, from, e.vy, from, k)
    for (i in from until to) e.inContact[i] = if (inContact[i]) 1 else 0
    copyPadded(contactRamp, e.contactRamp, from, minOf(to, e.contactRamp.size))
    val v = e.vel; val tm = tickMomentum
    copyPadded(tm.beforeX, v.beforeX, from, to); copyPadded(tm.beforeY, v.beforeY, from, to)
    copyPadded(tm.targetX, v.targetX, from, to); copyPadded(tm.targetY, v.targetY, from, to); copyPadded(tm.targetL, v.targetL, from, to)
    val g = e.drag
    fillPadded(tickJitterX, g.tickJitterX, from, to, 0.0f); fillPadded(tickJitterY, g.tickJitterY, from, to, 0.0f)
    fillPadded(sleepAnchorX, g.sleepAnchorX, from, to, 0.0f); fillPadded(sleepAnchorY, g.sleepAnchorY, from, to, 0.0f)
}

/**
 * После тика Kotlin (resync): связи и треугольники — только то, что карта ведёт сама: длины и площади покоя (пластичность,
 * дорастание), множители клеток, мягкость, волокно, цели дорастания, волокно треугольников. Массивы со своей длиной — целиком.
 */
fun BodyState.fillConstraintState(e: SubstepExport) {
    val m = minOf(conCount, e.conRest.size)
    System.arraycopy(conRest, 0, e.conRest, 0, m)
    if (conCellScale.size >= e.conA.size) System.arraycopy(conCellScale, 0, e.conCellScale, 0, m) else java.util.Arrays.fill(e.conCellScale, 0, m, 1.0f)
    if (conSoftness.size >= e.conA.size) System.arraycopy(conSoftness, 0, e.conSoftness, 0, m) else java.util.Arrays.fill(e.conSoftness, 0, m, 1.0f)
    if (e.conFiberC2.isNotEmpty()) copyPadded(conFiberC2, e.conFiberC2, 0, e.conFiberC2.size)
    copyPadded(conGrowTarget, e.conGrowTarget, 0, e.conGrowTarget.size)
    val t = minOf(triCount, e.triRest2.size)
    System.arraycopy(triRestArea2, 0, e.triRest2, 0, t)
    copyPadded(triCellScale, e.triCellScale, 0, e.triCellScale.size); copyPadded(triSoftness, e.triSoftness, 0, e.triSoftness.size)
    val f = e.triFiberById; val src = triFiberById
    for (id in 0 until minOf(f.size, src.size)) f[id] = if (src[id]) 1 else 0
}

/**
 * Удержание учёта импульса по частице (TickMomentum.blocked) — сам массив, без копии: заливка берёт из него отрезки. Прежде
 * заливка брала его через momentumSnapshot — семь копий массивов по частице на каждую заливку.
 */
fun BodyState.momentumBlocked(): BooleanArray = tickMomentum.blocked

/** Связи [[from], [to]) — в массивы выгрузки [e]. Длина массивов связей у [e] — число связей выгрузки. */
fun BodyState.fillLinks(e: SubstepExport, from: Int, to: Int) {
    if (to <= from) return
    val k = to - from
    System.arraycopy(conA, from, e.conA, from, k); System.arraycopy(conB, from, e.conB, from, k)
    System.arraycopy(conRest, from, e.conRest, from, k); System.arraycopy(conMuscle, from, e.conMuscle, from, k)
    val m = e.conA.size
    val scaleOn = conCellScale.size >= m; val softOn = conSoftness.size >= m
    for (c in from until to) {
        e.conDead[c] = if (conDead[c]) 1 else 0
        e.conBoundary[c] = if (c < conBoundary.size && conBoundary[c]) 1 else 0
        e.conCellScale[c] = if (scaleOn) conCellScale[c] else 1.0f
        e.conSoftness[c] = if (softOn) conSoftness[c] else 1.0f
        e.conTendon[c] = if (c < conTendon.size && conTendon[c]) 1 else 0
    }
    // Массивы по номеру записи со своей длиной (окно коротких массивов): в пределах своей длины, как copyOf выгрузки.
    if (e.conFiberC2.isNotEmpty()) copyPadded(conFiberC2, e.conFiberC2, from, minOf(to, e.conFiberC2.size))
    copyPadded(conGrowTarget, e.conGrowTarget, from, minOf(to, e.conGrowTarget.size))
}

/** Треугольники (рабочие номера) [[from], [to]) — в массивы выгрузки [e]. */
fun BodyState.fillTriangles(e: SubstepExport, from: Int, to: Int) {
    if (to <= from) return
    val k = to - from
    System.arraycopy(triA, from, e.triA, from, k); System.arraycopy(triB, from, e.triB, from, k)
    System.arraycopy(triC, from, e.triC, from, k); System.arraycopy(triRestArea2, from, e.triRest2, from, k)
    System.arraycopy(triMuscle, from, e.triMuscle, from, k); System.arraycopy(triId, from, e.triId, from, k)
    copyPadded(triCellScale, e.triCellScale, from, to); copyPadded(triSoftness, e.triSoftness, from, to)
}

/** Треугольники по постоянному номеру [[from], [to]): живость и волокно. */
fun BodyState.fillTriangleIds(e: SubstepExport, from: Int, to: Int) {
    val alive = baked.triAlive
    for (id in from until minOf(to, e.triAliveById.size)) e.triAliveById[id] = if (alive[id]) 1 else 0
    for (id in from until minOf(to, e.triFiberById.size)) e.triFiberById[id] = if (triFiberById[id]) 1 else 0
}

/**
 * Места изгибов [[from], [to]): концы и длина покоя. Места за числом изгибов мира (bendCount) — запас массива выгрузки: их не
 * читает ни один план, там нули, как у copyOf с запасом.
 */
fun BodyState.fillBendSlots(e: SubstepExport, from: Int, to: Int) {
    for (k in from until minOf(to, e.bendA.size)) {
        val live = k < bendCount
        e.bendA[k] = if (live) bendA[k] else 0; e.bendB[k] = if (live) bendB[k] else 0; e.bendRest[k] = if (live) bendRest[k] else 0.0f
    }
}

/** Места створок [[from], [to]) — так же. */
fun BodyState.fillFlapSlots(e: SubstepExport, from: Int, to: Int) {
    for (k in from until minOf(to, e.flapA.size)) {
        val live = k < flapCount
        e.flapA[k] = if (live) flapA[k] else 0; e.flapB[k] = if (live) flapB[k] else 0
        e.flapV[k] = if (live) flapV[k] else 0; e.flapRest[k] = if (live) flapRest[k] else 0.0f
    }
}

/** Места рёбер контура [[from], [to]): концы (среда) и внутренняя вершина с ориентацией — так же. */
fun BodyState.fillEdgeSlots(e: SubstepExport, from: Int, to: Int) {
    val ori = localBoundary.orientation
    for (k in from until minOf(to, e.drag.boundA.size)) {
        val live = k < boundCount
        e.drag.boundA[k] = if (live) boundA[k] else 0; e.drag.boundB[k] = if (live) boundB[k] else 0
        e.orient.boundOpp[k] = if (live) boundOpp[k] else 0; e.orient.orientation[k] = if (live && k < ori.size) ori[k] else 0
    }
}

/** Отрезки [r] слитыми парами (from, to) по возрастанию; null — отрезков не знаем (выгрузка целиком). */
internal fun dirtyArray(r: IndexRuns?): IntArray? {
    if (r == null) return null
    var a = IntArray(16); var k = 0
    r.forEach { from, to -> if (k + 2 > a.size) a = a.copyOf(2 * a.size); a[k++] = from; a[k++] = to }
    return a.copyOf(k)
}

/** Запас мест у списков изгибов, створок и рёбер контура в выгрузке: их число меняет каждый разрыв и рождение. */
fun slotRoom(count: Int): Int = count + count / 4 + 16

/**
 * Можно ли выгрузить мир по кускам поверх [prev] (exportSubstepPatch): частиц, связей, треугольников и массивов со своей
 * длиной не меньше, чем у [prev] (больше — новое тело, 29.11: массивы растут копией с хвостом, ExportGrowth; места изгибов,
 * створок и рёбер контура — тоже). Меньше — уплотнение: выгрузка целиком. Раскладку наборов сверяет устройство.
 */
fun BodyState.patchableOnto(prev: SubstepExport): Boolean =
    n >= prev.n && conCount >= prev.conA.size && triCount >= prev.triA.size &&
        baked.triAlive.size >= prev.triAliveById.size && triFiberById.size >= prev.triFiberById.size &&
        (if (fibersOn) conFiberC2.size >= prev.conFiberC2.size else prev.conFiberC2.isEmpty()) &&
        conGrowTarget.size >= prev.conGrowTarget.size && contactRamp.size >= prev.contactRamp.size &&
        body.x.size >= prev.bodyX.size && maxOf(triCount, triCellScale.size) >= prev.triCellScale.size &&
        maxOf(triCount, triSoftness.size) >= prev.triSoftness.size

/**
 * РОСТ МАССИВОВ ВЫГРУЗКИ ПОД НОВОЕ ТЕЛО (заливка по кускам, задание автора 29.11). Массив прежней выгрузки, которому мало
 * места, — его копия с хвостом (copyOf), и пара «новый → прежний» в [map]: прежняя часть на карте та же, и устройство
 * заливает отрезки и хвост, а не весь массив (UploadPool). Без прежней выгрузки — новый массив (выгрузка целиком). Хвост по
 * частицам, связям, треугольникам и номерам треугольников заполняют отрезки (их добавляет exportSubstepPatch), места —
 * планы новых наборов, у массивов со своей длиной ([own]) — сам рост: числа Kotlin.
 */
class ExportGrowth(val map: java.util.IdentityHashMap<Any, Any>? = null) {
    fun f(prev: FloatArray?, size: Int): FloatArray =
        if (prev == null) FloatArray(size) else if (prev.size >= size) prev else prev.copyOf(size).also { map?.put(it, prev) }
    fun i(prev: IntArray?, size: Int): IntArray =
        if (prev == null) IntArray(size) else if (prev.size >= size) prev else prev.copyOf(size).also { map?.put(it, prev) }
    fun b(prev: ByteArray?, size: Int): ByteArray =
        if (prev == null) ByteArray(size) else if (prev.size >= size) prev else prev.copyOf(size).also { map?.put(it, prev) }
    fun d(prev: DoubleArray?, size: Int): DoubleArray =
        if (prev == null) DoubleArray(size) else if (prev.size >= size) prev else prev.copyOf(size).also { map?.put(it, prev) }

    /** Места изгибов, створок и рёбер контура: [count] не поместилось в [prev] — новые места с запасом (slotRoom), нули. */
    fun slotsI(prev: IntArray?, count: Int): IntArray =
        if (prev == null) IntArray(slotRoom(count)) else if (prev.size >= count) prev else prev.copyOf(slotRoom(count)).also { map?.put(it, prev) }
    fun slotsF(prev: FloatArray?, count: Int): FloatArray =
        if (prev == null) FloatArray(slotRoom(count)) else if (prev.size >= count) prev else prev.copyOf(slotRoom(count)).also { map?.put(it, prev) }
    fun slotsB(prev: ByteArray?, count: Int): ByteArray =
        if (prev == null) ByteArray(slotRoom(count)) else if (prev.size >= count) prev else prev.copyOf(slotRoom(count)).also { map?.put(it, prev) }

    /** Массив со своей длиной (окно коротких массивов): длина [size], хвост за прежней длиной — числа [src] (за его длиной — нули). */
    fun own(prev: FloatArray, src: FloatArray, size: Int = src.size): FloatArray {
        if (prev.size >= size) return prev
        val g = prev.copyOf(size)
        val upTo = minOf(size, src.size)
        if (upTo > prev.size) System.arraycopy(src, prev.size, g, prev.size, upTo - prev.size)
        map?.put(g, prev)
        return g
    }
}

/**
 * Рёбра для гибели на карте (вариант Б, block.cuh edgeEvent): треугольники ребра — [edgeTriangleStarts] (по ребру, ещё одно
 * в конце) и [edgeTriangles] (постоянные номера треугольников, BakedTopology.kill). Ребро связи и связи ребра — conEdge,
 * conOfEdge и conNextForEdge самого BodyState. Массивы — сами, без копии: заливка сверяет их с прошлой.
 */
fun BodyState.edgeTriangleStarts(): IntArray = baked.edgeTriStart
fun BodyState.edgeTriangles(): IntArray = baked.edgeTris

/** Число изгибов, створок и рёбер контура: сократилось — места за новым числом заливка по кускам обнуляет. */
fun BodyState.slotCounts(): IntArray = intArrayOf(bendCount, flapCount, boundCount)

/** Версии списков пределов длины по наборам (их bucketVersion) — для заливки по кускам. */
fun BodyState.limitVersions(): IntArray = (constraintBlocks ?: error("нет раскладки блоков")).limits.bucketVersion

/** Список пределов длины набора [b] — тот же, что у exportSubstep. */
fun BodyState.limitList(b: Int): IntArray {
    val l = (constraintBlocks ?: error("нет раскладки блоков")).limits
    return l.dense(b).copyOf(l.denseCount[b])
}

/** Сон организмов сейчас — в [out] (длиной не меньше числа организмов); возвращает число организмов. */
fun BodyState.sleepFlagsInto(out: BooleanArray): Int {
    val s = sleep.asleep
    for (o in 0 until organismCount) out[o] = sleep.asleepCount > 0 && o < s.size && s[o]
    return organismCount
}

/** Частицы организма [o]: (первая shl 32) or за последней (арена организма, BodySleep.first/last). */
fun BodyState.organismSpan(o: Int): Long {
    val s = sleep
    if (o >= s.first.size || s.last[o] < s.first[o]) return -1L
    return (s.first[o].toLong() shl 32) or (s.last[o] + 1).toLong()
}

/**
 * Связи тела частиц [[p0], [p1]) — отрезок рабочего списка: списки идут по телам (новое тело дописывается в конец, упаковка
 * сохраняет порядок), а связи тела — между его частицами. Возвращает (первая shl 32) or за последней; −1 — список не по
 * телам (тогда устройство заливает мир целиком).
 */
fun BodyState.linkRangeOf(p0: Int, p1: Int): Long = rangeByFirst(conA, conB, conCount, p0, p1)

/** Треугольники тела частиц [[p0], [p1]) — так же, по первой вершине; третья вершина — тоже в теле. */
fun BodyState.triRangeOf(p0: Int, p1: Int): Long {
    val r = rangeByFirst(triA, triB, triCount, p0, p1)
    if (r < 0) return r
    for (t in (r ushr 32).toInt() until r.toInt()) if (triC[t] < p0 || triC[t] >= p1) return -1L
    return r
}

/** Постоянные номера треугольников рабочих [[t0], [t1]): наименьший и за наибольшим. */
fun BodyState.triIdRangeOf(t0: Int, t1: Int): Long {
    if (t1 <= t0) return 0L
    var lo = Int.MAX_VALUE; var hi = -1
    for (t in t0 until t1) { val id = triId[t]; if (id < lo) lo = id; if (id > hi) hi = id }
    return (lo.toLong() shl 32) or (hi + 1).toLong()
}

private fun rangeByFirst(a: IntArray, b: IntArray, count: Int, p0: Int, p1: Int): Long {
    // Первая запись, у которой первый конец не меньше p0, и первая — не меньше p1 (по телам первые концы не убывают).
    fun lower(p: Int): Int { var lo = 0; var hi = count; while (lo < hi) { val mid = (lo + hi) ushr 1; if (a[mid] < p) lo = mid + 1 else hi = mid }; return lo }
    val from = lower(p0); val to = lower(p1)
    // Проверка, что список и правда по телам: все концы отрезка — в теле, и соседи снаружи — вне его.
    for (c in from until to) if (a[c] < p0 || a[c] >= p1 || b[c] < p0 || b[c] >= p1) return -1L
    if (from > 0 && a[from - 1] >= p0) return -1L
    if (to < count && a[to] < p1) return -1L
    return (from.toLong() shl 32) or to.toLong()
}

private fun copyPadded(src: FloatArray, dst: FloatArray, from: Int, to: Int) {
    val end = minOf(to, dst.size)
    var i = from
    val upTo = minOf(end, src.size)
    if (upTo > i) { System.arraycopy(src, i, dst, i, upTo - i); i = upTo }
    if (end > i) java.util.Arrays.fill(dst, i, end, 0.0f)
}

private fun copyPadded(src: DoubleArray, dst: DoubleArray, from: Int, to: Int) {
    val end = minOf(to, dst.size)
    var i = from
    val upTo = minOf(end, src.size)
    if (upTo > i) { System.arraycopy(src, i, dst, i, upTo - i); i = upTo }
    if (end > i) java.util.Arrays.fill(dst, i, end, 0.0)
}

private fun copyPadded(src: IntArray, dst: IntArray, from: Int, to: Int) {
    val end = minOf(to, dst.size)
    var i = from
    val upTo = minOf(end, src.size)
    if (upTo > i) { System.arraycopy(src, i, dst, i, upTo - i); i = upTo }
    if (end > i) java.util.Arrays.fill(dst, i, end, 0)
}

private fun fillPadded(src: FloatArray, dst: FloatArray, from: Int, to: Int, fill: Float) {
    val end = minOf(to, dst.size)
    var i = from
    val upTo = minOf(end, src.size)
    if (upTo > i) { System.arraycopy(src, i, dst, i, upTo - i); i = upTo }
    if (end > i) java.util.Arrays.fill(dst, i, end, fill)
}
