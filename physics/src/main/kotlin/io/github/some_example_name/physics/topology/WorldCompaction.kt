package io.github.some_example_name.physics

/*
 * УПЛОТНЕНИЕ МИРА. Этап A2.3b плана (docs/physics/library-integration-plan-2026-10-25.md).
 *
 * Удалённое тело гибнет на месте (removeBody): его частицы, рёбра и треугольники остаются в
 * массивах мёртвыми, а новое тело всегда дописывается после всех прежних. Уплотнение
 * выбрасывает удалённые тела целиком и сдвигает всё остальное вниз С СОХРАНЕНИЕМ ПОРЯДКА:
 * частицы, рёбра, треугольники, связи, организмы, кости и мышцы оставшихся тел встают
 * подряд в том же порядке, что и были. Поэтому:
 *  - состояние оставшихся тел (разрывы, нерождённые клетки, пластика, дорастание, сон,
 *    запас среды) едет вместе со своими массивами — переносить поле за полем не нужно;
 *  - мир после уплотнения устроен ровно как мир, где удалённых тел не было: описание —
 *    склейка описаний оставшихся тел, рёбра — в том же сортированном порядке.
 *
 * Топология и поверхность тоже фильтруются: их строки и номера идут в порядке частиц и
 * рёбер (BakedTopology.compactFrom, LocalSurface.compactFrom; постройка заново стоила ~80 и
 * ~24 мс на 100k). Пересобираются: контур (в нём жили записи удалённых, порядок после
 * уплотнения канонический), контакты (тот же объект, путь загрузки reconfigure +
 * attachSurface), блоки решателя, план связей, пределы контура.
 *
 * Номера частиц у тел после удалённого меняются: клиент обращается к телу по его номеру
 * (PhysicsWorld.bodyFirst), а не по номеру частицы.
 *
 * Проверка — CompactCheck: мир, где тело удалено и мир уплотнён, побитово совпадает с
 * миром, где этого тела не было и который уплотнился в тот же тик.
 */

/** Части уплотнения мельче (BodyState.dbgCompactSubNs, EventCostBench): внутри «массивов и списков», «контура и поверхности», «решателя». */
val DBG_COMPACT_SUBPARTS = arrayOf("частицы и организмы", "рабочие списки", "цепочки и пары", "поверхность", "контур",
    "множители", "блоки", "временные связи")

/** Отметка времени части [k] уплотнения; −1 — начать отсчёт. Только разбор, на счёт не влияет. */
internal fun BodyState.subLap(k: Int) {
    val now = System.nanoTime()
    if (k >= 0) dbgCompactSubNs[k] = now - dbgCompactSubT
    dbgCompactSubT = now
}

/**
 * Выбросить частицы [removed] — удалённые тела целиком (связей между телами нет, поэтому
 * их рёбра, треугольники, связи, кости, мышцы и организмы не задевают остальные).
 * Зовётся между тиками. Стоимость — порядка мира: проход по всем массивам и пересборка
 * производного, как при загрузке, но без запекания пар покоя.
 *
 * [canonical] — производное полной сборкой, как при загрузке снимка (запись снимка: «известная точка»). Иначе
 * (удаление тел, закон «всё локально» с 30.11.2026) блоки решателя переезжают с раскраской (BlockTransfer.kt).
 */
internal fun BodyState.compactWorld(removed: BooleanArray, canonical: Boolean = false) {
    // Отложенные разрывы удалённого тела (removeBody) доигрываются сейчас: тогда в рабочих
    // списках не остаётся его записей, и очередь разрывов пуста.
    var lapT = System.nanoTime()
    fun lap(k: Int) { val now = System.nanoTime(); dbgCompactNs[k] = now - lapT; lapT = now }
    if (tearsPending) rebuildTimed()
    splitDirtyBones()
    // Блоки — в прежних номерах до самого переноса: дальше их никто не правит (номера списков уже новые).
    val oldBlocks = if (canonical) null else constraintBlocks
    constraintBlocks = null
    lap(0)
    val nOld = n
    require(removed.size >= nOld) { "removed — по частице мира" }
    val old = body
    val oldBaked = baked

    // --- карты номеров: новый номер или -1, порядок сохраняется ---
    val pNew = IntArray(nOld)
    var nNew = 0
    for (i in 0 until nOld) pNew[i] = if (removed[i]) -1 else nNew++
    val linkKept = BooleanArray(old.linkCount) { !removed[old.linkA[it]] }
    val triKept = BooleanArray(old.triCount) { !removed[old.triA[it]] }
    val tNew = numbering(triKept)
    val edgeKept = BooleanArray(oldBaked.edgeCount) { !removed[oldBaked.edgeU(it)] }
    val eNew = numbering(edgeKept)
    val muscleKept = BooleanArray(old.muscleClusters.size) { old.muscleClusters[it].isNotEmpty() && !removed[old.muscleClusters[it][0]] }
    val mNew = numbering(muscleKept)
    // Пустая кость (все клетки погибли или разошлись одиночками, см. BoneSplit.kt) выбрасывается.
    val boneKept = BooleanArray(rigidBones.size) { rigidBones[it].isNotEmpty() && !removed[rigidBones[it][0]] }
    val bNew = numbering(boneKept)
    val orgCount = organismCount
    val orgKept = BooleanArray(orgCount) { true }
    for (i in 0 until nOld) if (removed[i]) { val o = organismOf[i]; if (o in 0 until orgCount) orgKept[o] = false }
    val oNew = numbering(orgKept)
    val orgNewCount = oNew.count { it >= 0 }

    val def = old.keep(removed, pNew, nNew, linkKept, triKept, muscleKept)
    lap(1)
    subLap(-1)

    // --- частицы ---
    // Постоянные — сдвигом на месте с прежней ёмкостью (q; запас — Capacity.particleCapacity, решение автора 29.11): номера
    // только уменьшаются, поэтому прямой проход безопасен; хвост за новым n — нули, как у новой копии. Необязательные (их
    // размер у кода — признак «заведён»: ловушки, сон, давление, раздавленные) — новыми массивами точно по n (p).
    // Значения оставшихся переносятся кусками (KeptRuns): удалённые тела целиком, поэтому кусков — по числу промежутков
    // между ними, и массив едет System.arraycopy; номера в значениях (кость, мышца, организм) переводятся отдельным
    // проходом по одному массиву. Итог тот же, что у поштучного pick.
    val pr = KeptRuns().also { it.ofMap(pNew, nOld) }
    fun p(a: FloatArray): FloatArray = if (a.size < nOld) a else FloatArray(nNew).also { pr.copyWithin(a, a.size, it) }
    fun p(a: BooleanArray): BooleanArray = if (a.size < nOld) a else BooleanArray(nNew).also { pr.copyWithin(a, a.size, it) }
    fun p(a: IntArray, values: IntArray? = null): IntArray = if (a.size < nOld) a else
        IntArray(nNew).also { pr.copyWithin(a, a.size, it); if (values != null) remapValues(it, nNew, values) }
    fun q(a: FloatArray): FloatArray {
        if (a.size < nOld) return a
        pr.move(a); java.util.Arrays.fill(a, nNew, nOld, 0.0f); return a
    }
    fun q(a: BooleanArray): BooleanArray {
        if (a.size < nOld) return a
        pr.move(a); java.util.Arrays.fill(a, nNew, nOld, false); return a
    }
    fun q(a: IntArray, values: IntArray? = null): IntArray {
        if (a.size < nOld) return a
        pr.move(a)
        if (values != null) remapValues(a, nNew, values)
        java.util.Arrays.fill(a, nNew, nOld, 0); return a
    }
    cellDead = q(cellDead); cellUnborn = q(cellUnborn); cellScale = q(cellScale); cellScaleTarget = q(cellScaleTarget); dragScale = q(dragScale)
    // Действующие множители клеток (производное шага мышц) — с клетками, точно по n, как их держит recomputeCellScales;
    // источник — сосед того же тела, номер переводится. Закон «всё локально» (30.11.2026): уплотнение множители не
    // пересчитывает; запись снимка (canonical) пересчитывает, как прежде. Массивы не по числу частиц — мир ждёт полного
    // пересчёта (новое тело до шага, advanceCellScales): ждёт и дальше — пустые, а не прежние, длина которых могла бы
    // случайно совпасть с новым n.
    if (!canonical) {
        if (cellScaleEff.size == nOld && cellScaleSrc.size == nOld) { cellScaleEff = p(cellScaleEff); cellScaleSrc = p(cellScaleSrc, pNew) }
        else { cellScaleEff = FloatArray(0); cellScaleSrc = IntArray(0) }
    }
    cellSoftness = q(cellSoftness); cellNoContact = q(cellNoContact); cellGroup = q(cellGroup)
    cellFiberX = q(cellFiberX); cellFiberY = q(cellFiberY) // волокно мышцы (MuscleFiber.kt)
    cellGrip = q(cellGrip); gripsDirty = true
    cellHomeCompliance = q(cellHomeCompliance); cellHomeX = q(cellHomeX); cellHomeY = q(cellHomeY)
    px = q(px); py = q(py); prevX = q(prevX); prevY = q(prevY); vx = q(vx); vy = q(vy)
    invMass = q(invMass); restInvMass = q(restInvMass); matchWeight = q(matchWeight)
    inContact = q(inContact); radius = q(radius); isFree = q(isFree)
    probe = q(probe); probeAngle = q(probeAngle); crushedCell = p(crushedCell)
    boneOf = q(boneOf, bNew); boneClusterOf = q(boneClusterOf, bNew); muscleOf = q(muscleOf, mNew); organismOf = q(organismOf, oNew)
    trapTicks = p(trapTicks); trapOrg = p(trapOrg, oNew); foldTicks = p(foldTicks)
    sleepAnchorX = p(sleepAnchorX); sleepAnchorY = p(sleepAnchorY)
    // Дрожь — по живой длине (BodyState.tickJitterN), ровно как прежде по длине массива: годная для n — переносом точно
    // по новому n, иначе (новое тело после последнего тика) — как есть.
    if (tickJitterN >= nOld) {
        val nx = FloatArray(nNew); pr.copyWithin(tickJitterX, tickJitterN, nx)
        val ny = FloatArray(nNew); pr.copyWithin(tickJitterY, tickJitterN, ny)
        tickJitterX = nx; tickJitterY = ny; tickJitterN = nNew
    }
    contactPressure = p(contactPressure); contactPressureN = p(contactPressureN)
    dbgOnly = dbgOnly?.let { p(it) }
    // Снимки разбора берутся заново в начале тика; сетка ловушек — черновик.
    dbgSnapX = FloatArray(0); dbgSnapY = FloatArray(0); dbgSnapVx = FloatArray(0); dbgSnapVy = FloatArray(0)
    orgQueue = IntArray(nNew)
    if (dragId >= 0) dragId = pNew[dragId]
    remapJoints(pNew)
    if (watchCell in 0 until nOld) watchCell = pNew[watchCell]
    trapCrashCell = -1; trapCrashTri = -1

    // --- организмы: ёмкость по числу частиц, как при загрузке; постоянные — сдвигом на месте, как частицы (номера
    // организмов тоже только уменьшаются), с прежним запасом; необязательные — новыми точно по n ---
    val orr = KeptRuns().also { it.ofMap(oNew, orgCount) }
    fun o(a: FloatArray): FloatArray = FloatArray(nNew).also { orr.copyWithin(a, a.size, it) }
    fun qo(a: FloatArray): FloatArray { orr.move(a); java.util.Arrays.fill(a, orgNewCount, orgCount, 0.0f); return a }
    orr.move(organismSize); java.util.Arrays.fill(organismSize, orgNewCount, orgCount, 0)
    organismMass = qo(organismMass)
    flowVX = qo(flowVX); flowVY = qo(flowVY)
    if (orgSleepDrift2.size >= orgCount) orgSleepDrift2 = o(orgSleepDrift2)
    // Накопители центра масс — нули, как у новых массивов прежде.
    java.util.Arrays.fill(comAccX, 0.0f); java.util.Arrays.fill(comAccY, 0.0f)
    if (orgPrev.isNotEmpty()) { orgPrev = IntArray(nNew); orgSeed = IntArray(nNew) }
    if (orgFlowX.isNotEmpty()) { orgFlowX = FloatArray(nNew); orgFlowY = FloatArray(nNew) }
    organismCount = orgNewCount

    // --- кости и мышцы ---
    val bones = ArrayList<IntArray>(); val qx = ArrayList<FloatArray>(); val qy = ArrayList<FloatArray>()
    for (b in rigidBones.indices) if (boneKept[b]) {
        bones.add(IntArray(rigidBones[b].size) { pNew[rigidBones[b][it]] }); qx.add(boneRestQx[b]); qy.add(boneRestQy[b])
    }
    rigidBones = bones.toTypedArray(); boneRestQx = qx.toTypedArray(); boneRestQy = qy.toTypedArray()
    degenerateBones = def.boneClusters.count { it.size < 3 }
    val mc = old.muscleClusters.size
    val mcNew = def.muscleClusters.size
    muscleActivation = pick(muscleActivation, mNew, mc, mcNew)
    muscleTarget = pick(muscleTarget, mNew, mc, mcNew)
    muscleScaleOf = pick(muscleScaleOf, mNew, mc, mcNew).also { if (muscleScaleOf.size < mc) it.fill(1.0f) }
    if (muscleActivationPrev.size >= mc) muscleActivationPrev = pick(muscleActivationPrev, mNew, mc, mcNew)

    // --- рабочие списки: ёмкость по полному описанию, как при загрузке, хвост пуст ---
    subLap(0)
    compactLinks(pNew, eNew)
    val conOld = conCount; val triOld = triCount
    val conRuns = compactConstraints(pNew, eNew, mNew, def.linkCount)
    val triRuns = compactTriangleList(pNew, tNew, mNew)
    val maps = oldBlocks?.let {
        CompactMaps(it, pNew, nOld, IntArray(conOld).also { m -> conRuns.mapInto(m, conOld) },
            IntArray(triOld).also { m -> triRuns.mapInto(m, triOld) }, bNew, eNew)
    }
    // Мёртвые записи, оставленные упаковкой по месту, выброшены фильтрами выше: списки — как после полной упаковки.
    // Пометки linkTorn и triInverted переехали значениями; их списки — по ним (rebuildAfterTear).
    deferredDeadCons = 0; deferredDeadTris = 0
    edgeSettled = BooleanArray(0); triSettled = BooleanArray(0)
    collectTornMarks()
    if (triGrowTarget.isNotEmpty()) triGrowTarget = pick(triGrowTarget, tNew, minOf(old.triCount, triGrowTarget.size), def.triCount)
    // Волокно треугольников — по постоянному номеру: номера переводятся сдвигом вниз на месте (номера только уменьшаются),
    // хвост — «без волокна», как у ещё не посчитанных (закон «всё локально», 30.11.2026; канонический путь пересчитает).
    if (!canonical && triFiberById.isNotEmpty()) {
        val a = triFiberById; val m0 = minOf(a.size, old.triCount)
        for (id in 0 until m0) { val t2 = tNew[id]; if (t2 >= 0) a[t2] = a[id] }
        java.util.Arrays.fill(a, minOf(def.triCount, a.size), m0, false)
    }
    var m = 0
    for (k in 0 until growEdgeN) { val e = eNew[growEdges[k]]; if (e >= 0) growEdges[m++] = e }
    growEdgeN = m
    m = 0
    for (k in 0 until growTriN) { val t = tNew[growTris[k]]; if (t >= 0) growTris[m++] = t }
    growTriN = m
    // Хвосты очередей за их длиной — устаревшие номера прежней раскладки: обнулить.
    java.util.Arrays.fill(growEdges, growEdgeN, growEdges.size, 0)
    java.util.Arrays.fill(growTris, growTriN, growTris.size, 0)
    tearQueueN = 0
    tearQueueQuiet = 0
    java.util.Arrays.fill(tearQueue, 0)
    subLap(1)

    lap(2)
    // --- описание и топология ---
    body = def
    n = nNew
    baked = BakedTopology(def, build = false).also { it.compactFrom(oldBaked, pNew, eNew, tNew, linkKept) }
    lap(3)
    restPairs = restPairs?.keep(pNew, nNew)
    sleep.compact(oNew, orgCount, pNew, n)
    rebuildDerived(localSurface, pNew, ::lap, maps)
}

/**
 * ПРОИЗВОДНОЕ ПО ЯДРУ — общий путь уплотнения и загрузки снимка (WorldSnapshot). Ядро —
 * описание, частицы, рабочие списки, смерть и нерождённость рёбер и треугольников,
 * организмы, сон, кости, мышцы — уже на месте; здесь заново: разметка связей по рёбрам,
 * поверхность и контур, компоненты, пределы контура, контакты (resize + путь загрузки
 * reconfigure), план связей и блоки решателя. Порядок всего этого канонический: одно и то
 * же ядро даёт один и тот же мир, откуда бы оно ни пришло.
 *
 * [oldSurface] с [pNew] — строки поверхности переезжают фильтром (уплотнение); null —
 * поверхность считается заново по всем клеткам (загрузка; CompactCheck сверяет, что это
 * одно и то же). [transfer] — блоки решателя переносом (BlockTransfer.kt), null — полной сборкой.
 */
internal fun BodyState.rebuildDerived(oldSurface: LocalSurface?, pNew: IntArray?, lap: (Int) -> Unit = {},
                                      transfer: CompactMaps? = null) {
    subLap(-1)
    fractureOrientation = FractureOrientation(body, baked)
    conOfEdge = IntArray(baked.edgeCount).also { java.util.Arrays.fill(it, -1) }
    conNextForEdge = IntArray(conA.size)
    for (c in 0 until conCount) {
        conNextForEdge[c] = conOfEdge[conEdge[c]]
        conOfEdge[conEdge[c]] = c
    }
    // Когда-либо связанные пары — функция описания: все связи без внутрикостных, как при
    // загрузке (fillConstraints). Ключ пары однозначно не раскладывается при миллионе
    // частиц, поэтому не переводится, а строится заново.
    //
    // ПРИ ПЕРЕНОСЕ — СБРОС (30.11.2026). Пары нужны только для запекания пар покоя, когда тех нет (сборка касаний с нуля:
    // TopologyRuntime, BoundaryContacts.reconfigure без restPairs), а после первой сборки касаний пары покоя есть всегда:
    // новое тело запекает свои по своим связям, уплотнение и снимок их переносят. Пересчёт здесь (сортировка всех пар мира,
    // A21s 30k — ~10 мс) на биты не влиял. Сброшенные посчитает тот, кому понадобятся (permanentLinkedPairs, если null);
    // каноническая точка (запись и чтение снимка) считает их, как прежде.
    everLinked = if (transfer != null) null else if (everLinked != null || contacts != null) everLinkedOf(body) else null
    deadCount = 0
    for (i in 0 until n) if (cellDead[i] && !cellUnborn[i]) deadCount++
    subLap(2)

    // Поверхность — фильтром (её строки — строки топологии) или заново; контур — заново:
    // его порядок канонический, как после загрузки (в нём жили записи удалённых тел).
    val surfaceFrom = oldSurface
    // Ёмкость по клетке — как у массивов частиц (они с запасом, Capacity.kt): первое новое тело после уплотнения
    // дописывает поверхность без копии.
    if (transfer != null && surfaceFrom != null) {
        // Перенос (закон «всё локально», 30.11.2026): та же поверхность, строки — вниз на месте (LocalSurface.compactInPlace).
        surfaceFrom.compactInPlace(baked, body, boneOf, cellDead, radius, isFree, probe, pNew!!, transfer.nOld)
        localSurface = surfaceFrom
    } else {
        localSurface = LocalSurface(body, baked, boneOf, cellDead, radius, CONTACT_SCALE,
            config.contacts.CONTACT_SEAL, PROBE_ANGLE_EPS, isFree, probe, probeOn, capacity = px.size)
        if (surfaceFrom != null) localSurface.compactFrom(surfaceFrom, pNew!!) else for (v in 0 until n) localSurface.update(v)
    }
    subLap(3)
    val use = baked.triUse
    if (transfer != null) {
        // Уплотнение по закону «всё локально» — контур переезжает в порядке сборки с нуля (LocalBoundaryConstraints.compactFrom).
        localBoundary.compactFrom(baked, body, boneOf, transfer.pNew, transfer.nOld, transfer.eNew)
    } else {
        localBoundary = LocalBoundaryConstraints(body, baked, boneOf, edgeCapacity = baked.edgeDead.size, cellCapacity = px.size)
        // Клетке без живого ребра на одном треугольнике или без треугольников updateVertex
        // ничего не добавит — ни ребра контура, ни изгиба, ни лоскута; пропуск не меняет ни
        // состава, ни порядка. Внутренних клеток — почти все.
        val vs = baked.vertStart; val ve = baked.vertEdge; val edgeDead = baked.edgeDead
        for (v in 0 until n) {
            var surface = false
            for (s in vs[v] until vs[v + 1]) { val e = ve[s]; if (!edgeDead[e] && use[e] <= 1) { surface = true; break } }
            if (surface) localBoundary.updateVertex(v)
        }
    }
    syncBoundaryArrays()
    baked.clearDirty()
    subLap(4)
    lap(4)
    if (transfer == null) {
        localComponents = LocalComponents(baked, organismOf, organismSize, organismMass,
            restInvMass, cellDead, flowVX, flowVY, organismCount, sleep)
        for (c in 0 until conCount) {
            conBoundary[c] = !baked.edgeDead[conEdge[c]] && use[conEdge[c]] <= 1
            conTendon[c] = (muscleOf[conA[c]] >= 0) != (muscleOf[conB[c]] >= 0)
        }
        rebuildBoundaryLinkLimits()
    } else {
        // Перенос (закон «всё локально», 30.11.2026): массивы организмов сдвинуты на месте — компоненты те же, с новой
        // топологией; граница и сухожилие переехали со связями (compactConstraints); общий список пределов контура —
        // перенумерацией и отбором с сортировкой (BoundaryLinkLimits.normalize): ровно то, что дала бы пересборка, без
        // прохода по всем связям мира.
        localComponents.compactTo(baked, organismCount, organismOf)
        boundaryLinkLimits.remap(transfer.conNew)
        boundaryLinkLimits.normalize { c -> !conDead[c] && conBoundary[c] && !sleep.isAsleep(organismOf[conA[c]]) }
    }
    lap(5)
    val ct = contacts
    if (ct != null) {
        ct.resize(n, radius)
        // Поверхность при переносе — та же, на месте: касания делят с ней массивы, строки ей не затирать (fromSurface).
        ct.reconfigure(conA, conB, conCount, boundA, boundB, boundCount, boundOpp,
            body.x, body.y, probeCells(), cellDead, restPairs, everLinked, fromSurface = transfer != null)
        ct.attachSurface(localSurface)
        ct.organismOf = organismOf
        ct.noContact = cellNoContact
        ct.group = cellGroup
        ct.pressure = contactPressure; ct.pressureN = contactPressureN
        dbgSealMinR = ct.minContactRadius
    }
    applyNoContact()
    lap(6)
    subLap(-1)
    // Множители связей и треугольников — по нынешним множителям клеток (загрузка снимка и запись — «известная точка»).
    // На месте, по живой длине (29.11.2026): массивы с запасом ёмкости, места за длиной новое тело пишет само. При
    // переносе (закон «всё локально», 30.11.2026) они уже переехали со своими записями (compactConstraints,
    // compactTriangleList), действующие множители клеток — с клетками: пересчёта нет (между тиками это те же значения —
    // кольца ведут их по месту, плавность к концу тика пуста; BlockTransferOracleTest сверяет).
    if (transfer == null) {
        fun ones(a: FloatArray, need: Int, live: Int): FloatArray =
            if (a.size >= need) a.also { java.util.Arrays.fill(it, 0, live, 1f) } else FloatArray(need) { 1f }
        conCellScale = ones(conCellScale, conA.size, conCount); triCellScale = ones(triCellScale, triA.size, triCount)
        conSoftness = ones(conSoftness, conA.size, conCount); triSoftness = ones(triSoftness, triA.size, triCount)
        recomputeCellScales()
    }
    // Черновики подшага (mark пишет их до чтения): тот же объект под новое n, если плечо то же (29.11.2026).
    val arm = SPIN_MIN_ARM * linkScale
    val im = internalMom
    if (im != null && im.minSpinArm == arm) im.resize(n) else internalMom = InternalMomentum(n, arm)
    subLap(5)
    planSweepLazily()
    constraintBlocks = null
    if (transfer != null) transferConstraintBlocks(transfer.blocks, transfer) else initializeConstraintBlocks()
    subLap(6)
    // Номера рёбер новые (уплотнение) или прочитаны заново (снимок): указатель временных связей роста — заново.
    rebuildTempRetire()
    structureVersion++
    subLap(7)
    lap(7)
}

/** Новые номера оставшихся по порядку, -1 — выброшенным. */
private fun numbering(kept: BooleanArray): IntArray {
    var k = 0
    return IntArray(kept.size) { if (kept[it]) k++ else -1 }
}

private fun pick(a: FloatArray, map: IntArray, count: Int, cap: Int): FloatArray {
    val r = FloatArray(cap)
    for (i in 0 until minOf(count, a.size)) { val j = map[i]; if (j >= 0) r[j] = a[i] }
    return r
}

private fun pick(a: BooleanArray, map: IntArray, count: Int, cap: Int): BooleanArray {
    val r = BooleanArray(cap)
    for (i in 0 until minOf(count, a.size)) { val j = map[i]; if (j >= 0) r[j] = a[i] }
    return r
}

/** То же для номеров; [values] — карта самих значений (номер организма, кости, мышцы), -1 остаётся -1. */
private fun pick(a: IntArray, map: IntArray, count: Int, cap: Int, values: IntArray? = null): IntArray {
    val r = IntArray(cap)
    for (i in 0 until minOf(count, a.size)) {
        val j = map[i]
        if (j < 0) continue
        val v = a[i]
        r[j] = if (values == null || v < 0) v else values[v]
    }
    return r
}

/*
 * РАБОЧИЕ СПИСКИ — СДВИГОМ НА МЕСТЕ (29.11.2026, «без пересборок мира»). Прежде здесь заводились новые массивы точно по
 * описанию оставшихся тел. Запись k уходит на место m ≤ k, поэтому прямой проход безопасен; ёмкость остаётся. Хвост за
 * новой длиной у массивов, которые новое тело берёт себе без записи (выдержка пластики, инверсия), — нули, как у новых
 * массивов прежде; остальное новое тело пишет само. Массивы, чья длина — поведение (conGrowTarget, conGrowAge: окно
 * коротких массивов, DeferredPacking.auxListsShort), — по-прежнему новые, точно по числу связей описания.
 */

/*
 * КУСКАМИ (29.11.2026). Поштучный проход переписывал за запись десяток массивов и на Galaxy A21s (30k частиц) стоил
 * 51 мс на три списка: на телефоне такой цикл выбивает заголовки массивов друг другом (ArrayHeaders.kt). Теперь сначала
 * отбор — куски оставшихся записей подряд (KeptRuns), затем каждый массив отдельно: значения без номеров —
 * System.arraycopy кусками, номера (частиц, рёбер, треугольников, мышц) — коротким проходом по одному массиву с картой.
 * Итог тот же: запись встаёт на то же место с тем же значением, отбор читает номера до перевода.
 */

/** Связи рабочего списка оставшихся тел в прежнем порядке, с новыми номерами частиц и рёбер. */
private fun BodyState.compactLinks(pNew: IntArray, eNew: IntArray) {
    val runs = KeptRuns()
    val lA = lnkA; val lE = lnkEdge
    val count = lnkCount
    var k = 0
    while (k < count) {
        // Запись погибшего ребра, оставленная упаковкой по месту, — вон, как при полной (rebuildAfterTear).
        if (pNew[lA[k]] < 0 || !keptEdge(lE[k])) { k++; continue }
        val f = k
        while (k < count && pNew[lA[k]] >= 0 && keptEdge(lE[k])) k++
        runs.add(f, k - f)
    }
    runs.moveMapped(lnkA, pNew); runs.moveMapped(lnkB, pNew); runs.moveMapped(lnkEdge, eNew)
    lnkCount = runs.kept
}

/** Связи решателя оставшихся тел: длина покоя, пластика, смерть и дорастание едут с ними. Куски — для переноса блоков. */
private fun BodyState.compactConstraints(pNew: IntArray, eNew: IntArray, mNew: IntArray, cap: Int): KeptRuns {
    val grow = if (conGrowTarget.isNotEmpty()) FloatArray(cap) else conGrowTarget
    val growAge = if (conGrowAge.isNotEmpty()) ByteArray(cap) else conGrowAge
    val holdOn = conHold.isNotEmpty()
    val runs = KeptRuns()
    val cA = conA; val cE = conEdge
    val count = conCount
    var c = 0
    while (c < count) {
        if (pNew[cA[c]] < 0 || !keptEdge(cE[c])) { c++; continue }
        val f = c
        while (c < count && pNew[cA[c]] >= 0 && keptEdge(cE[c])) c++
        runs.add(f, c - f)
    }
    runs.move(conRest); runs.move(conDead); runs.move(linkTorn)
    // Множитель мышцы, мягкость и волокно связи — с ней (закон «всё локально», 30.11.2026; в каноническом пути — записи
    // снимка — их потом пересчитывает rebuildDerived). Волокно — по числу связей описания (ensureFiberSize).
    if (conCellScale.size >= count) runs.move(conCellScale)
    if (conSoftness.size >= count) runs.move(conSoftness)
    if (fibersOn) { ensureFiberSize(); runs.move(conFiberC2) }
    // Выдержка: место за длиной массива — ноль, как поштучное «если запись в массиве».
    if (holdOn) runs.moveWithin(conHold, conHold.size)
    if (grow.isNotEmpty()) runs.copyWithin(conGrowTarget, conGrowTarget.size, grow)
    if (growAge.isNotEmpty()) runs.copyWithin(conGrowAge, conGrowAge.size, growAge)
    runs.moveMapped(conA, pNew); runs.moveMapped(conB, pNew)
    runs.moveMappedKeepNegative(conMuscle, mNew); runs.moveMapped(conEdge, eNew)
    val m = runs.kept
    if (holdOn) java.util.Arrays.fill(conHold, m, conHold.size, 0)
    conGrowTarget = grow; conGrowAge = growAge
    // Граница и сухожилие связи — с ней (закон «всё локально», 30.11.2026): границу ведёт по месту
    // updateBoundaryLinkLimit, сухожилие — свойство её концов. В каноническом пути (запись снимка) их потом считает заново
    // rebuildDerived; места за длиной новое тело пишет само.
    if (conBoundary.size >= count) runs.move(conBoundary)
    if (conTendon.size >= count) runs.move(conTendon)
    conCount = m
    return runs
}

/** Треугольники рабочего списка оставшихся тел: площадь покоя, инверсия и пластика едут с ними. Куски — для переноса блоков. */
private fun BodyState.compactTriangleList(pNew: IntArray, tNew: IntArray, mNew: IntArray): KeptRuns {
    val holdOn = triHold.isNotEmpty()
    val runs = KeptRuns()
    val tA = triA; val ids = triId
    val count = triCount
    var t = 0
    while (t < count) {
        if (pNew[tA[t]] < 0 || !keptTriangle(ids[t])) { t++; continue }
        val f = t
        while (t < count && pNew[tA[t]] >= 0 && keptTriangle(ids[t])) t++
        runs.add(f, t - f)
    }
    runs.move(triRestArea2); runs.move(triInverted)
    // Множитель мышцы и мягкость треугольника — с ним (как у связей в compactConstraints).
    if (triCellScale.size >= count) runs.move(triCellScale)
    if (triSoftness.size >= count) runs.move(triSoftness)
    if (holdOn) runs.moveWithin(triHold, triHold.size)
    runs.moveMapped(triA, pNew); runs.moveMapped(triB, pNew); runs.moveMapped(triC, pNew)
    runs.moveMapped(triId, tNew); runs.moveMappedKeepNegative(triMuscle, mNew)
    val m = runs.kept
    java.util.Arrays.fill(triInverted, m, triInverted.size, false)
    if (holdOn) java.util.Arrays.fill(triHold, m, triHold.size, 0)
    triCount = m
    return runs
}

/** Номера в значениях [a] на [0, count) — по карте [values]; −1 остаётся −1 (кость, мышца, организм частицы). */
private fun remapValues(a: IntArray, count: Int, values: IntArray) {
    lengthsBeforeLoop(a.size or values.size)
    for (j in 0 until count) { val v = a[j]; if (v >= 0) a[j] = values[v] }
}

/**
 * КУСКИ ОСТАВШИХСЯ ЗАПИСЕЙ ПОДРЯД (уплотнение мира, 29.11.2026): записи [from[k], from[k] + len[k]) встают на
 * [to[k], …), по порядку и без зазоров, всего [kept]. Места только уменьшаются (to ≤ from), куски идут по возрастанию,
 * поэтому сдвиг на месте ничего не затирает до чтения (System.arraycopy сам разбирает перекрытие внутри куска).
 */
internal class KeptRuns {
    var count = 0; private set
    var kept = 0; private set
    private var from = IntArray(16)
    private var to = IntArray(16)
    private var len = IntArray(16)

    /** Кусок [k]: прежнее начало, новое начало, длина (топология строит по ним строки, BakedTopology.compactFrom). */
    fun runFrom(k: Int): Int = from[k]
    fun runTo(k: Int): Int = to[k]
    fun runLen(k: Int): Int = len[k]

    fun add(f: Int, l: Int) {
        if (count == from.size) { from = from.copyOf(count * 2); to = to.copyOf(count * 2); len = len.copyOf(count * 2) }
        from[count] = f; to[count] = kept; len[count] = l; count++; kept += l
    }

    /** Куски по карте нумерации [map] (оставшимся — номера по порядку, выброшенным −1) на [0, size). */
    fun ofMap(map: IntArray, size: Int) {
        count = 0; kept = 0
        var i = 0
        while (i < size) {
            if (map[i] < 0) { i++; continue }
            val f = i
            while (i < size && map[i] >= 0) i++
            add(f, i - f)
        }
    }

    /** Карта номеров на [0, size): [dst][прежний] — новый или −1 (перенос блоков решателя, BlockTransfer.kt). */
    fun mapInto(dst: IntArray, size: Int) {
        java.util.Arrays.fill(dst, 0, size, -1)
        for (k in 0 until count) { val f = from[k]; val t = to[k]; for (j in 0 until len[k]) dst[f + j] = t + j }
    }

    /** Массив любого примитивного типа — кусками вниз. */
    fun move(a: Any) { for (k in 0 until count) if (from[k] != to[k]) System.arraycopy(a, from[k], a, to[k], len[k]) }

    /** То же, но запись за длиной [size] даёт ноль (массив короче списка). */
    fun moveWithin(a: ByteArray, size: Int) {
        for (k in 0 until count) {
            val f = from[k]; val t = to[k]; val l = len[k]
            val h = minOf(l, size - f).coerceAtLeast(0)
            if (h > 0 && f != t) System.arraycopy(a, f, a, t, h)
            for (j in h until l) a[t + j] = 0
        }
    }

    /** Значения записей из [src] (длиной [size], дальше — нет значения) — в новый массив [dst] на новые места. */
    fun copyWithin(src: Any, size: Int, dst: Any) {
        for (k in 0 until count) {
            val h = minOf(len[k], size - from[k])
            if (h > 0) System.arraycopy(src, from[k], dst, to[k], h)
        }
    }

    /** Номера в значениях — по карте [map], записи — на новые места. */
    fun moveMapped(a: IntArray, map: IntArray) {
        lengthsBeforeLoop(a.size or map.size)
        for (k in 0 until count) {
            val f = from[k]; val t = to[k]; val l = len[k]
            for (j in 0 until l) a[t + j] = map[a[f + j]]
        }
    }

    /** То же, отрицательное значение («нет») остаётся как есть. */
    fun moveMappedKeepNegative(a: IntArray, map: IntArray) {
        lengthsBeforeLoop(a.size or map.size)
        for (k in 0 until count) {
            val f = from[k]; val t = to[k]; val l = len[k]
            for (j in 0 until l) { val v = a[f + j]; a[t + j] = if (v < 0) v else map[v] }
        }
    }
}

/**
 * Описание оставшихся тел: частицы, связи, треугольники и кластеры в прежнем порядке, с
 * новыми номерами частиц. Это ровно склейка описаний оставшихся тел (concat).
 */
private fun BodyDefinition.keep(removed: BooleanArray, pNew: IntArray, nNew: Int, linkKept: BooleanArray,
                                triKept: BooleanArray, muscleKept: BooleanArray): BodyDefinition {
    val idx = IntArray(nNew); var k = 0
    for (i in 0 until count) if (!removed[i]) idx[k++] = i
    val links = IntArray(linkKept.count { it }); k = 0
    for (l in 0 until linkCount) if (linkKept[l]) links[k++] = l
    val tris = IntArray(triKept.count { it }); k = 0
    for (t in 0 until triCount) if (triKept[t]) tris[k++] = t
    fun remap(c: IntArray) = IntArray(c.size) { pNew[c[it]] }
    val bones = boneClusters.filter { it.isNotEmpty() && !removed[it[0]] }.map(::remap).toTypedArray()
    val muscles = muscleClusters.indices.filter { muscleKept[it] }.map { remap(muscleClusters[it]) }.toTypedArray()
    // Временные связи роста оставшихся тел: клетки, снимающие связь, — в новых номерах (они из того же тела).
    var retireStart = IntArray(0); var retireCells = IntArray(0)
    if (hasTempLinks) {
        retireStart = IntArray(links.size + 1)
        val cells = ArrayList<Int>()
        for (k in links.indices) {
            val l = links[k]
            for (s in linkRetireStart[l] until linkRetireStart[l + 1]) {
                val c = pNew[linkRetireCells[2 * s]]; val p0 = linkRetireCells[2 * s + 1]
                val p = if (p0 < 0) -1 else pNew[p0]
                if (c >= 0 && (p0 < 0 || p >= 0)) { cells.add(c); cells.add(p) }
            }
            retireStart[k + 1] = cells.size / 2
        }
        retireCells = cells.toIntArray()
        if (retireCells.isEmpty()) retireStart = IntArray(0)
    }
    return BodyDefinition(
        x = FloatArray(nNew) { x[idx[it]] }, y = FloatArray(nNew) { y[idx[it]] },
        radius = FloatArray(nNew) { radius[idx[it]] },
        isBone = BooleanArray(nNew) { isBone[idx[it]] }, isMuscle = BooleanArray(nNew) { isMuscle[idx[it]] },
        linkA = IntArray(links.size) { pNew[linkA[links[it]]] }, linkB = IntArray(links.size) { pNew[linkB[links[it]]] },
        triA = IntArray(tris.size) { pNew[triA[tris[it]]] }, triB = IntArray(tris.size) { pNew[triB[tris[it]]] },
        triC = IntArray(tris.size) { pNew[triC[tris[it]]] },
        triRestArea2 = FloatArray(tris.size) { triRestArea2[tris[it]] },
        boneClusters = bones, muscleClusters = muscles, scale = scale,
        linkRetireStart = retireStart, linkRetireCells = retireCells,
    )
}

/** Пары связей описания без внутрикостных — как everLinked при загрузке. */
internal fun BodyState.everLinkedOf(def: BodyDefinition): LinkedPairs {
    val a = IntArray(def.linkCount); val b = IntArray(def.linkCount)
    var m = 0
    for (l in 0 until def.linkCount) {
        val i = def.linkA[l]; val j = def.linkB[l]
        if (boneOf[i] != -1 && boneOf[i] == boneOf[j]) continue
        // Временные связи роста в пары касаний не идут (TempLinks.kt).
        if (def.isTempLink(l)) continue
        a[m] = i; b[m] = j; m++
    }
    return BoundaryContacts.linkedPairs(a, b, m)
}

/**
 * Пары покоя оставшихся частиц: строки по частице в прежнем порядке, с новыми номерами.
 * Пары покоя бывают только внутри тела, поэтому строка оставшейся частицы целиком остаётся.
 *
 * НА МЕСТЕ (30.11.2026, шаг 3 «без пересборок мира»): пары сдвигаются вниз в тех же массивах (место пары только
 * уменьшается, а проход идёт по возрастанию — каждое место прочитано до записи), ёмкость прежняя, освободившийся хвост —
 * нули, как у новых массивов прежде. Новыми заводились пять массивов на все пары мира (~6 на частицу).
 */
private fun RestPairs.keep(pNew: IntArray, nNew: Int): RestPairs {
    // Живые длины n и total: массивы пар — с запасом ёмкости (appendRestPairs).
    val nOld = n
    val totalOld = total
    val sNew = IntArray(totalOld) { -1 }
    val st = IntArray(nNew + 1)
    var total = 0
    for (i in 0 until nOld) {
        val j = pNew[i]
        if (j < 0) continue
        for (s in start[i] until start[i + 1]) if (pNew[other[s]] >= 0) sNew[s] = total++
        st[j + 1] = total
    }
    val o = other; val mi = mirror; val dd = d2; val di = dist; val ev = ever
    lengthsBeforeLoop(sNew.size or o.size or mi.size or dd.size or di.size or ev.size or pNew.size)
    for (s in 0 until totalOld) {
        val k = sNew[s]
        if (k < 0) continue
        o[k] = pNew[o[s]]; mi[k] = sNew[mi[s]]; dd[k] = dd[s]; di[k] = di[s]; ev[k] = ev[s]
    }
    java.util.Arrays.fill(o, total, totalOld, 0); java.util.Arrays.fill(mi, total, totalOld, 0)
    java.util.Arrays.fill(dd, total, totalOld, 0f); java.util.Arrays.fill(di, total, totalOld, 0f)
    java.util.Arrays.fill(ev, total, totalOld, false)
    System.arraycopy(st, 0, start, 0, nNew + 1)
    java.util.Arrays.fill(start, nNew + 1, nOld + 1, 0)
    return RestPairs(start, o, mi, dd, di, ev, nNew, total)
}
