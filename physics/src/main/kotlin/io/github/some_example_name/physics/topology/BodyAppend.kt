package io.github.some_example_name.physics

import kotlin.math.sqrt

/**
 * ДОПИСАТЬ ТЕЛО В ЖИВОЙ МИР. Этап A2.2 плана (docs/physics/library-integration-plan-2026-10-25.md).
 *
 * Новое тело получает номера частиц после всех прежних, его связи — после прежних связей,
 * треугольники — после прежних треугольников. Всё производное (рёбра и смежность,
 * кости, мышцы, организмы, сон, пары покоя, контур, контакты) дописывается по новому
 * телу теми же правилами, что при загрузке. Состояние прежних тел не трогается: ни
 * разрывы, ни пластика, ни сон, ни множители контактов.
 *
 * Проверка — оракул: загрузка набора тел разом и загрузка первого с дописыванием
 * остальных (с теми же постоянными мира, WorldScale) дают побитово один мир.
 *
 * Пересобирается целиком пока только дешёвое: блоки решателя и план связей (26 и 4 мс
 * на 100k) и список связей контура. Широкая фаза пересобирается в ближайшем подшаге.
 * Массивы растут копированием — на 100k это десятки мегабайт за рождение; ёмкость с
 * удвоением — следующий шаг, если замер покажет, что это заметно.
 */
/** Части дописывания тела для разбора времени (BodyState.dbgAppendNs, EventCostBench). */
val DBG_APPEND_PARTS = arrayOf("перенумерация", "описание мира", "массивы частиц", "кости и мышцы", "рёбра",
    "списки связей", "организмы и сон", "пары покоя", "контур", "компоненты", "контакты", "давление и импульс", "блоки",
    "временные связи")

/** Мельче внутри частей (BodyState.dbgAppendSubNs, appendSubLap): «часть: что». */
val DBG_APPEND_SUBPARTS = arrayOf(
    "частицы: рост массивов", "частицы: поза и массы",
    "кости: кластеры и поза", "мышцы",
    "рёбра: топология", "рёбра: ориентация разлома",
    "списки: связи и треугольники", "списки: связи решателя", "списки: умолчания", "списки: рёбра связей и пределы",
    "пары: подготовка", "пары: связанные", "пары: радиус", "пары: запекание",
    "контур: поверхность", "контур: граница", "контур: вершины, поверхность", "контур: массивы границы",
    "блоки: план обхода", "блоки: куски тела", "блоки: частицы и сдвиг швов", "блоки: связи и треугольники",
    "блоки: сегменты", "блоки: кости, изгибы, створки, края", "блоки: сортировка наборов", "блоки: проверка параллельности",
    "блоки: порядок раздачи", "блоки: раскраска", "рёбра: углы покоя (acos)", "контур: вершины, граница")

/** Метка внутри части дописывания: время с прошлой метки или начала части — в [BodyState.dbgAppendSubNs] по номеру [k]. */
internal fun BodyState.appendSubLap(k: Int) {
    val now = System.nanoTime(); dbgAppendSubNs[k] = now - dbgAppendSubT; dbgAppendSubT = now
}

internal fun BodyState.appendBody(def: BodyDefinition, born: BooleanArray? = null, boneOn: BooleanArray? = null) {
    check(n > 0) { "первое тело загружается load, дописывается — следующее" }
    var lapT = System.nanoTime()
    // Байты, выделенные частью (стенд событий на ПК ставит счётчик потока; 01.12.2026): мусор вызова будит сборщик на
    // телефоне, и платит за него шаг после.
    val allocProbe = dbgAllocProbe
    var lapB = allocProbe?.bytes() ?: 0L
    fun lap(k: Int) {
        val now = System.nanoTime(); dbgAppendNs[k] = now - lapT; lapT = now; dbgAppendSubT = now
        if (allocProbe != null) { val b = allocProbe.bytes(); dbgAppendBytes[k] = b - lapB; lapB = b }
    }
    // ЗАКОН НОВОГО ТЕЛА (01.12.2026, DeferredPacking.kt): перенумерации перед новым телом нет — мёртвые записи,
    // отложенные упаковкой по месту, остаются на местах, тело дописывается за ними и пишет свои значения по умолчанию
    // (ниже). Прежде здесь шёл сдвиг всех записей мира после первой отложенной (A21s 30k — 6 мс из ~11.5). Часть разбора
    // «перенумерация» (DBG_APPEND_PARTS[0]) оставлена ради одинаковых номеров частей у Kotlin и Rust — теперь она ~0.
    lap(0)
    val n0 = n; val l0 = body.linkCount; val t0 = body.triCount
    val bones0 = body.boneClusters.size; val muscles0 = body.muscleClusters.size
    val lnk0 = lnkCount; val tri0 = triCount; val con0 = conCount
    val e0 = baked.edgeCount
    // Описание мира — дописыванием на месте в массивах с запасом (BodyDefinition.appended), а не копией всего мира.
    val combined = body.appended(def, this)
    body = combined
    n = combined.count
    val lc = combined.linkCount; val tc = combined.triCount
    lap(1)
    val particlesMoved = growParticleArrays(n0)
    appendSubLap(0)

    // --- частицы: поза покоя, массы по постоянной мира ---
    val meanArea = worldScale!!.meanCellArea
    // Массивы — в локальные, длины — до цикла (ArrayHeaders.kt): цикл пишет в десяток больших массивов мира, на A21s
    // их заголовки выбивают друг друга. Те же операции в том же порядке.
    run {
        val bx = body.x; val by = body.y; val br = body.radius
        val px = px; val py = py; val restInvMass = restInvMass; val invMass = invMass; val matchWeight = matchWeight
        val radius = radius; val boneOf = boneOf; val boneClusterOf = boneClusterOf; val muscleOf = muscleOf
        lengthsBeforeLoop(bx.size or by.size or br.size or px.size or py.size or restInvMass.size or invMass.size or
            matchWeight.size or radius.size or boneOf.size or boneClusterOf.size or muscleOf.size)
        for (i in n0 until n) {
            // prev не трогаем, как сброс мира: интегрирование ставит его до первого чтения.
            px[i] = bx[i].toFloat(); py[i] = by[i].toFloat()
            val r = br[i].toFloat()
            val m = if (meanArea > 0.0f) (r * r) / meanArea else 1.0f
            restInvMass[i] = if (m > 1e-12f) 1.0f / m else 1.0f
            invMass[i] = restInvMass[i]; matchWeight[i] = 1.0f
            radius[i] = r
            boneOf[i] = -1; boneClusterOf[i] = -1; muscleOf[i] = -1
        }
    }
    // --- нерождённые клетки (рост тела, A2.4): мертвы до рождения, без массы и веса в кости ---
    if (born != null) {
        require(born.size == n - n0) { "born — по клетке нового тела" }
        for (k in born.indices) if (!born[k]) {
            val v = n0 + k
            cellDead[v] = true; cellUnborn[v] = true
            invMass[v] = 0.0f; matchWeight[v] = 0.0f
            prevX[v] = px[v]; prevY[v] = py[v]
        }
    }
    appendSubLap(1)
    lap(2)

    // --- кости: кластеры от трёх клеток, как при загрузке ---
    val newBones = ArrayList<IntArray>()
    for (k in bones0 until body.boneClusters.size) {
        val ids = body.boneClusters[k]
        if (ids.size >= 3) newBones.add(ids) else degenerateBones++
    }
    val b0 = rigidBones.size
    rigidBones = Array(b0 + newBones.size) { if (it < b0) rigidBones[it] else newBones[it - b0] }
    boneRestQx = Array(rigidBones.size) { if (it < b0) boneRestQx[it] else FloatArray(rigidBones[it].size) }
    boneRestQy = Array(rigidBones.size) { if (it < b0) boneRestQy[it] else FloatArray(rigidBones[it].size) }
    var maxBone = boneDx.size
    for (b in b0 until rigidBones.size) {
        val ids = rigidBones[b]
        for (i in ids) { boneOf[i] = b; boneClusterOf[i] = b }
        if (ids.size > maxBone) maxBone = ids.size
    }
    // Кости, которые клиент включит позже (setBone): пока — мягкая ткань без веса в кости.
    if (boneOn != null) {
        require(boneOn.size == n - n0) { "boneOn — по клетке нового тела" }
        for (k in boneOn.indices) if (!boneOn[k] && boneOf[n0 + k] >= 0) { boneOf[n0 + k] = -1; matchWeight[n0 + k] = 0.0f }
    }
    for (b in b0 until rigidBones.size) restPoseOfBornBone(b)
    if (maxBone > boneDx.size) { boneDx = FloatArray(maxBone); boneDy = FloatArray(maxBone) }
    appendSubLap(2)

    // --- мышцы ---
    val m0 = muscles0
    for (m in m0 until body.muscleClusters.size) for (i in body.muscleClusters[m]) muscleOf[i] = m
    growMuscles(t0)
    val mc = body.muscleClusters.size
    muscleActivation = muscleActivation.copyOf(mc)
    muscleScaleOf = muscleScaleOf.copyOf(mc).also { java.util.Arrays.fill(it, m0, mc, 1.0f) }
    muscleTarget = muscleTarget.copyOf(mc)
    if (muscleActivationPrev.size == m0) muscleActivationPrev = muscleActivationPrev.copyOf(mc)
    appendSubLap(3)
    lap(3)

    // --- рёбра и треугольники нового тела ---
    baked.append(body, n0, l0, t0)
    appendSubLap(4)
    // Углы покоя — внутри append, отдельной меткой: из «топологии» вычесть, в свою часть положить.
    dbgAppendSubNs[4] -= baked.dbgAnglesNs; dbgAppendSubNs[28] = baked.dbgAnglesNs
    fractureOrientation = FractureOrientation(body, baked)
    appendSubLap(5)
    lap(4)

    // --- полный список связей и треугольников: в конец рабочих списков ---
    // ЁМКОСТЬ — ПО ПОЛНОМУ ЧИСЛУ связей и треугольников мира, а не по живым: после
    // разрывов списки уплотняются, а блоки решателя индексируют треугольник постоянным
    // номером (triId). Урезанная ёмкость падала за границу массива на первом же
    // дописывании после разрыва (RuntimeWorldCheck 25.10).
    // ЁМКОСТЬ С ЗАПАСОМ (Capacity.kt, 29.11.2026): прежде списки копировались точно под число связей и треугольников
    // описания на каждом новом теле. Нужно — не меньше этого числа (по номеру треугольника описания живёт его место в
    // блоках), растёт — в полтора раза. Массивы по номеру записи, чья ДЛИНА важна поведению (conGrowTarget, conGrowAge,
    // conFiberC2: окно коротких массивов, DeferredPacking.auxListsShort), растут по числу связей описания, как прежде, а
    // не по ёмкости списка (BodyGrowth, MuscleFiber). Места за длиной списка новое тело пишет само, все — значениями по
    // умолчанию (закон нового тела 01.12.2026): прежде выдержку пластики, возраст дорастания и волокно оно наследовало от
    // прежних хозяев мест (хвост списков), что держало перенумерацию перед каждым телом.
    val addLinks = lc - l0
    val lnkCap = grownCapacity(lnkA.size, lc)
    lnkA = lnkA.atLeast(lnkCap); lnkB = lnkB.atLeast(lnkCap); lnkEdge = lnkEdge.atLeast(lnkCap)
    run {
        val la = lnkA; val lb = lnkB; val le = lnkEdge; val dla = body.linkA; val dlb = body.linkB; val ble = baked.linkEdge
        lengthsBeforeLoop(la.size or lb.size or le.size or dla.size or dlb.size or ble.size)
        for (k in 0 until addLinks) {
            la[lnk0 + k] = dla[l0 + k]; lb[lnk0 + k] = dlb[l0 + k]
            le[lnk0 + k] = ble[l0 + k]
        }
    }
    lnkCount = lnk0 + addLinks
    val addTris = tc - t0
    val triCap = grownCapacity(triA.size, tc)
    triA = triA.atLeast(triCap); triB = triB.atLeast(triCap); triC = triC.atLeast(triCap)
    triRestArea2 = triRestArea2.atLeast(triCap); triId = triId.atLeast(triCap)
    triMuscle = triMuscle.atLeast(triCap); triInverted = triInverted.atLeast(triCap)
    triCellScale = triCellScale.atLeast(triCap); triSoftness = triSoftness.atLeast(triCap)
    if (triHold.isNotEmpty()) triHold = triHold.atLeast(triCap)
    run {
        val ta = triA; val tb = triB; val tc3 = triC; val tra = triRestArea2; val tid = triId; val tm = triMuscle
        val tcs = triCellScale; val tsf = triSoftness; val tinv = triInverted
        val dta = body.triA; val dtb = body.triB; val dtc = body.triC; val dra = body.triRestArea2
        lengthsBeforeLoop(ta.size or tb.size or tc3.size or tra.size or tid.size or tm.size or tcs.size or tsf.size or
            tinv.size or dta.size or dtb.size or dtc.size or dra.size)
        for (k in 0 until addTris) {
            val t = tri0 + k
            ta[t] = dta[t0 + k]; tb[t] = dtb[t0 + k]; tc3[t] = dtc[t0 + k]
            tra[t] = dra[t0 + k]; tid[t] = t0 + k
            tm[t] = muscleOfTri(ta[t], tb[t], tc3[t])
            // Множители 1, как прежде; инверсии нет — у прежней раскладки хвост погашен (compactTriangles).
            tcs[t] = 1f; tsf[t] = 1f; tinv[t] = false
        }
    }
    triCount = tri0 + addTris
    // Выдержка пластики треугольников нового тела — 0 (закон нового тела 01.12.2026; прежде — от прежних хозяев мест).
    if (triHold.size > tri0) java.util.Arrays.fill(triHold, tri0, minOf(triCount, triHold.size), 0.toByte())
    appendSubLap(6)

    // --- связи решателя: внутрикостные не создаются, как в fillConstraints ---
    val conCap = grownCapacity(conA.size, lc)
    conA = conA.atLeast(conCap); conB = conB.atLeast(conCap); conRest = conRest.atLeast(conCap)
    conMuscle = conMuscle.atLeast(conCap); conEdge = conEdge.atLeast(conCap)
    conCellScale = conCellScale.atLeast(conCap); conSoftness = conSoftness.atLeast(conCap)
    var c = con0
    run {
        val la = lnkA; val lb = lnkB; val le = lnkEdge; val bo = boneOf; val bx = body.x; val by = body.y
        val ca = conA; val cb = conB; val cr = conRest; val ce = conEdge; val cm = conMuscle
        lengthsBeforeLoop(la.size or lb.size or le.size or bo.size or bx.size or by.size or ca.size or cb.size or cr.size or
            ce.size or cm.size)
        for (k in lnk0 until lnkCount) {
            val i = la[k]; val j = lb[k]
            if (bo[i] != -1 && bo[i] == bo[j]) continue
            val dx = bx[i] - bx[j]; val dy = by[i] - by[j]
            ca[c] = i; cb[c] = j
            cr[c] = sqrt((dx * dx + dy * dy).toFloat())
            ce[c] = le[k]
            cm[c] = muscleOfPair(i, j)
            c++
        }
    }
    conCount = c
    appendSubLap(7)
    java.util.Arrays.fill(conCellScale, con0, conCount, 1f); java.util.Arrays.fill(conSoftness, con0, conCount, 1f)
    linkTorn = linkTorn.atLeast(conCap); conDead = conDead.atLeast(conCap)
    conBoundary = conBoundary.atLeast(conCap); conTendon = conTendon.atLeast(conCap)
    if (conHold.isNotEmpty()) conHold = conHold.atLeast(conCap)
    // ЗНАЧЕНИЯ ПО УМОЛЧАНИЮ (закон нового тела 01.12.2026): выдержка пластики 0, возраст и цель дорастания 0, волокно 1
    // («не посчитано», как у места, заведённого ensureFiberSize). Короткие массивы (окно — по числу связей описания) —
    // в пределах своей длины: за ней запись и так читается со значением по умолчанию.
    fun <T> fillLive(size: Int, fill: (Int, Int) -> T) { if (size > con0) fill(con0, minOf(conCount, size)) }
    fillLive(conHold.size) { a, b -> java.util.Arrays.fill(conHold, a, b, 0.toByte()) }
    fillLive(conGrowAge.size) { a, b -> java.util.Arrays.fill(conGrowAge, a, b, 0.toByte()) }
    fillLive(conGrowTarget.size) { a, b -> java.util.Arrays.fill(conGrowTarget, a, b, 0.0f) }
    fillLive(conFiberC2.size) { a, b -> java.util.Arrays.fill(conFiberC2, a, b, 1f) }
    appendSubLap(8)
    // Связь каждого ребра — с запасом, как рёбра топологии (01.12.2026; прежде точная копия по числу рёбер мира на каждое
    // тело). Читается только по живым рёбрам; сверка с Rust пишет живую длину.
    conOfEdge = conOfEdge.atLeast(grownCapacity(conOfEdge.size, baked.edgeCount))
    java.util.Arrays.fill(conOfEdge, e0, baked.edgeCount, -1)
    conNextForEdge = conNextForEdge.atLeast(conCap)
    val use = baked.triUse
    boundaryLinkLimits.grow(conCap)
    run {
        val ce = conEdge; val cd = conDead; val lt = linkTorn; val cnext = conNextForEdge; val coe = conOfEdge
        val cbd = conBoundary; val cten = conTendon; val mo = muscleOf; val ca = conA; val cb = conB
        lengthsBeforeLoop(ce.size or cd.size or lt.size or cnext.size or coe.size or cbd.size or cten.size or mo.size or
            ca.size or cb.size or use.size)
        for (k in con0 until conCount) {
            val e = ce[k]
            // После упаковки этот слот мог принадлежать удалённой или отключённой пружине.
            cd[k] = false
            lt[k] = false
            cnext[k] = coe[e]
            coe[e] = k
            cbd[k] = use[e] <= 1
            cten[k] = (mo[ca[k]] >= 0) != (mo[cb[k]] >= 0)
            if (cbd[k]) boundaryLinkLimits.add(k)
        }
    }
    appendSubLap(9)
    lap(5)

    // --- организмы нового тела: обход по рёбрам, как buildOrganisms ---
    // Нерождённые входят в организм по полной раскладке тела, но не в его размер и массу.
    val org0 = organismCount
    appendOrganisms(n0)
    sleep.append(n, organismOf, n0, org0, organismCount)
    if (born != null) markUnbornEdges(n0)

    // --- свободные клетки и зонды, как buildContacts/buildProbes ---
    for (i in n0 until n) isFree[i] = true
    for (k in lnk0 until lnkCount) { isFree[lnkA[k]] = false; isFree[lnkB[k]] = false }
    val full = 2.0f * Math.PI - PROBE_ANGLE_EPS
    // Углы — из топологии нового тела (BakedTopology.restAngle: 3 · номер треугольника описания + вершина), а не acos второй
    // раз (01.12.2026, нашла сессия rust-port): та же формула и те же входы, порядок сложения прежний — биты те же.
    for (t in tri0 until triCount) {
        val a = triA[t]; val b = triB[t]; val cc = triC[t]
        val corner = 3 * triId[t]
        probeAngle[a] += baked.restAngle(corner); probeAngle[b] += baked.restAngle(corner + 1); probeAngle[cc] += baked.restAngle(corner + 2)
    }
    for (i in n0 until n) probe[i] = isFree[i] || probeAngle[i] < full
    lap(6)

    // --- пары покоя нового тела: только внутри тела, в его номерах ---
    // Временные связи роста в пары касаний не идут: касания тела — как у взрослого (TempLinks.kt).
    val addN = n - n0
    // Признак временного ребра — прежний из указателя и рёбра нового тела (без прохода по всем связям мира).
    val tempEdge = tempEdgeMaskAfterAppend(l0)
    var permanent = 0
    for (k in 0 until addLinks) if (!body.isTempLink(l0 + k)) permanent++
    val localA = IntArray(permanent); val localB = IntArray(permanent)
    run { var m = 0; for (k in 0 until addLinks) if (!body.isTempLink(l0 + k)) { localA[m] = body.linkA[l0 + k] - n0; localB[m] = body.linkB[l0 + k] - n0; m++ } }
    val localX = FloatArray(addN) { body.x[n0 + it] }; val localY = FloatArray(addN) { body.y[n0 + it] }
    val localR = FloatArray(addN) { radius[n0 + it] }
    var lcount = 0
    val localConA = IntArray(conCount - con0); val localConB = IntArray(conCount - con0)
    for (k in con0 until conCount) {
        if (tempEdge != null && tempEdge[conEdge[k]]) continue
        localConA[lcount] = conA[k] - n0; localConB[lcount] = conB[k] - n0; lcount++
    }
    appendSubLap(10)
    val localLinked = BoundaryContacts.linkedPairs(localConA, localConB, lcount)
    appendSubLap(11)
    // Радиус — отдельной строкой ради метки разбора; порядок вычисления тот же, что аргументом bakeRestPairs.
    val restRadius = BoundaryContacts.maxContactRadius(addN, localA, localB, permanent, localR, CONTACT_SCALE,
        localX, localY, config.contacts.CONTACT_SEAL)
    appendSubLap(12)
    val addPairs = BoundaryContacts.bakeRestPairs(addN, restRadius, localX, localY, localLinked)
    appendSubLap(13)
    // Пары когда-либо связанных — сброс, как при уплотнении-переносе (шаг 3е, 30.11.2026): нужны только для запекания пар
    // покоя, когда их нет (сборка касаний с нуля), а после первой сборки касаний пары покоя есть всегда — новое тело
    // запекает свои выше. Каноническая точка (запись и чтение снимка) считает их заново. Прежде здесь склеивались все
    // пары мира с парами тела — проход по миру на каждое новое тело, пока не было уплотнения (в игре — почти всегда).
    everLinked = null
    lap(7)

    // --- контур: поверхность и ограничения контура по новым вершинам ---
    // Где начинаются изгибы, створки и места контура нового тела (дописывание блоков, appendConstraintBlocks).
    val bend0 = localBoundary.bend.count; val flap0 = localBoundary.flap.count; val edge0 = localBoundary.count
    localBoundary.detachBlocks()
    localSurface.grow(body, boneOf, cellDead, radius, isFree, probe)
    appendSubLap(14)
    localBoundary.grow(body, boneOf)
    appendSubLap(15)
    // Поверхность и граница новых клеток — каждая своим проходом (друг друга они не читают), массивы в локальных, ребро
    // границы — один раз (01.12.2026, A21s). Прежде — update и updateVertex на клетку вперемешку; порядок записей тот же.
    localSurface.updateRange(n0, n)
    appendSubLap(16)
    localBoundary.appendVertices(n0, n)
    appendSubLap(29)
    syncBoundaryArrays()
    // Новые вершины обновлены целиком, вместе с пометками нерождённых рёбер.
    if (born != null) baked.clearDirty()
    appendSubLap(17)
    lap(8)
    // Компоненты держат ссылки на массивы по частицам: заново — только если массивы переехали (кончился запас).
    if (particlesMoved) localComponents = LocalComponents(baked, organismOf, organismSize, organismMass,
        restInvMass, cellDead, flowVX, flowVY, organismCount, sleep)
    else localComponents.count = organismCount
    lap(9)

    // --- контакты ---
    val ct = contacts!!
    ct.grow(n, radius)
    ct.appendRestPairs(addPairs, n0)
    restPairs = ct.restPairs
    ct.attachSurface(localSurface)
    val fresh = IntArray(addN) { n0 + it }
    ct.noContact = cellNoContact
    ct.group = cellGroup
    ct.updateSurface(localSurface, fresh, addN)
    ct.organismOf = organismOf
    dbgSealMinR = ct.minContactRadius
    lap(10)
    // Давление касаний — черновик тика (его обнуляет начало тика): с запасом, как массивы частиц, а не новым массивом
    // на каждое тело (01.12.2026). Обнуляется ВЕСЬ [0, n), а не только место нового тела: прежде здесь всегда был новый
    // массив нулей, и сразу после нового тела (до шага) его видят отпечаток для Rust (RustDigest) и снимок — с давлением
    // прошлого тика на [0, n0) сверки Kotlin–Rust после нового тела разошлись бы (нашла сессия rust-port по коду).
    if (contactPressure.size < n) contactPressure = FloatArray(particleCapacity(contactPressure.size, n))
    else java.util.Arrays.fill(contactPressure, 0, n, 0.0f)
    if (contactPressureN.size < n) contactPressureN = IntArray(particleCapacity(contactPressureN.size, n))
    else java.util.Arrays.fill(contactPressureN, 0, n, 0)
    ct.pressure = contactPressure; ct.pressureN = contactPressureN
    internalMom?.resize(n) ?: run { internalMom = InternalMomentum(n, SPIN_MIN_ARM * linkScale) }
    lap(11)

    // --- решатель: блоки — по новому телу (appendConstraintBlocks), всегда ---
    // До нового закона (29.11.2026, «всё локально») при погибших с прошлой упаковки блоки собирались заново на весь мир
    // (полная сборка клала их записи в блоки снова, как у прежней раскладки), а ближайшая упаковка шла полной, чтобы их
    // снять: S24 100k — 19 мс вызова и 19 мс шага после. Погибших в блоках нет и так: их вынимают в момент гибели.
    planSweepLazily()
    appendSubLap(18)
    if (constraintBlocks != null) {
        appendConstraintBlocks(n0, con0, tri0, b0, bend0, flap0, edge0)
        // Черновики воркеров остаются (01.12.2026): число наборов они берут из раскладки в каждом прогоне, а кости —
        // через ParallelPhysics.fitScratch. Прежде здесь сбрасывался весь объект вместе с буферами мышц.
    } else initializeConstraintBlocks()
    lap(12)
    // Временные связи роста нового тела: какая клетка какие снимает (TempLinks.kt).
    rebuildTempRetire()
    structureVersion++
    lap(13)
}

/**
 * Массивы по частицам и по организмам — до нового числа частиц; новые элементы по умолчанию. Возвращает, завёл ли
 * он новые массивы (тогда держатели ссылок — LocalComponents — заводятся заново).
 *
 * ПОСТОЯННЫЕ — С ЗАПАСОМ ЁМКОСТИ (particleCapacity, Capacity.kt): копия всего мира — только когда запас кончился, иначе
 * пишется лишь место нового тела [n0, n). История: запас 1.5× был с eaf60b63, 29.11 его сняли — на Galaxy A21s мир после
 * рождений с ним считал КАЖДЫЙ тик медленнее (genomeBench 20000 7 60 300 one: 198.4 → 236.9 мс, ×1.19; проходы по
 * частицам ×1.5; причина — раскладка больших массивов в памяти ART, ArrayHeaders.kt), а точная копия стоила проход по
 * миру на каждое тело (S24 100k — 16–28 мс). На S24 тот же запас тик не замедлил (21.9 → 21.6 мс); на телефонах в игре
 * считает Rust. Решение автора 29.11 вечером — запас вернуть и замерить на всех устройствах.
 *
 * Необязательные (ловушки, сон, давление, раздавленные, прежние организмы, запас среды) — точно по n: их размер у кода —
 * признак «заведён» и «сбросить при смене n», а запас изменил бы эти решения и биты.
 */
private fun BodyState.growParticleArrays(n0: Int): Boolean {
    val cap = particleCapacity(px.size, n)
    val grown = cap > px.size
    cellDead = cellDead.atLeast(cap); cellUnborn = cellUnborn.atLeast(cap)
    cellScale = cellScale.atLeast(cap); cellScaleTarget = cellScaleTarget.atLeast(cap); cellSoftness = cellSoftness.atLeast(cap)
    cellFiberX = cellFiberX.atLeast(cap); cellFiberY = cellFiberY.atLeast(cap) // волокно мышцы: у новых — нет, пока не задано
    cellNoContact = cellNoContact.atLeast(cap); cellGroup = cellGroup.atLeast(cap); cellGrip = cellGrip.atLeast(cap)
    cellHomeCompliance = cellHomeCompliance.atLeast(cap); cellHomeX = cellHomeX.atLeast(cap); cellHomeY = cellHomeY.atLeast(cap)
    dragScale = dragScale.atLeast(cap)
    px = px.atLeast(cap); py = py.atLeast(cap); prevX = prevX.atLeast(cap); prevY = prevY.atLeast(cap)
    vx = vx.atLeast(cap); vy = vy.atLeast(cap)
    invMass = invMass.atLeast(cap); restInvMass = restInvMass.atLeast(cap); matchWeight = matchWeight.atLeast(cap)
    inContact = inContact.atLeast(cap)
    boneOf = boneOf.atLeast(cap); boneClusterOf = boneClusterOf.atLeast(cap); muscleOf = muscleOf.atLeast(cap)
    radius = radius.atLeast(cap); isFree = isFree.atLeast(cap)
    probe = probe.atLeast(cap); probeAngle = probeAngle.atLeast(cap)
    // Место нового тела — значения по умолчанию, как у copyOf прежде (за живой длиной запас чист — его держат нулями
    // уплотнение и сброс, — но место ставится явно: дописывание не зависит от того, откуда взялся запас).
    for (a in arrayOf(cellDead, cellUnborn, cellNoContact, inContact, isFree, probe)) java.util.Arrays.fill(a, n0, n, false)
    for (a in arrayOf(cellFiberX, cellFiberY, cellGrip, cellHomeCompliance, cellHomeX, cellHomeY, px, py, prevX, prevY,
            vx, vy, invMass, restInvMass, matchWeight, radius, probeAngle)) java.util.Arrays.fill(a, n0, n, 0.0f)
    for (a in arrayOf(cellScale, cellScaleTarget, cellSoftness, dragScale)) java.util.Arrays.fill(a, n0, n, 1.0f)
    for (a in arrayOf(cellGroup, boneOf, boneClusterOf, muscleOf)) java.util.Arrays.fill(a, n0, n, 0)
    // НЕОБЯЗАТЕЛЬНЫЕ — ТОЖЕ С ЗАПАСОМ (01.12.2026): прежде точной копией по n на каждое новое тело (S24 Ultra 100k — ~3.7 МБ
    // мусора на тело вместе с давлением касаний, его сборка ложилась на шаг после). Их длина у кода — признак «заведён»:
    // теперь это «не короче n» (не «ровно n»), а снимок и сверка с Rust пишут живую длину (liveLength). Место нового тела —
    // значения по умолчанию, как у копии.
    crushedCell = crushedCell.atLeast(cap); java.util.Arrays.fill(crushedCell, n0, n, false)
    if (trapTicks.size >= n0 && trapTicks.isNotEmpty()) { trapTicks = trapTicks.atLeast(cap); java.util.Arrays.fill(trapTicks, n0, n, 0) }
    if (trapOrg.size >= n0 && trapOrg.isNotEmpty()) { trapOrg = trapOrg.atLeast(cap); java.util.Arrays.fill(trapOrg, n0, n, -1) }
    if (foldTicks.size >= n0 && foldTicks.isNotEmpty()) { foldTicks = foldTicks.atLeast(cap); java.util.Arrays.fill(foldTicks, n0, n, 0) }
    if (sleepAnchorX.size >= n0) {
        sleepAnchorX = sleepAnchorX.atLeast(cap); sleepAnchorY = sleepAnchorY.atLeast(cap)
        java.util.Arrays.fill(sleepAnchorX, n0, n, 0.0f); java.util.Arrays.fill(sleepAnchorY, n0, n, 0.0f)
        // По организмам, ёмкость по частицам; признак «заведён» — «не короче n» (removeTickJitter), сверка с Rust пишет n.
        orgSleepDrift2 = orgSleepDrift2.atLeast(cap); java.util.Arrays.fill(orgSleepDrift2, n0, n, 0.0f)
    }
    // По организмам: ёмкость по числу частиц, как в buildOrganisms; постоянные — с тем же запасом.
    organismOf = organismOf.atLeast(cap); orgQueue = orgQueue.atLeast(cap)
    // Признак «заведён» — «не короче n» (TopologyRuntime.trackOrganisms); за прежней длиной — нули, как у копии.
    if (orgPrev.size >= n0) {
        orgPrev = orgPrev.atLeast(cap); orgSeed = orgSeed.atLeast(cap)
        java.util.Arrays.fill(orgPrev, n0, n, 0); java.util.Arrays.fill(orgSeed, n0, n, 0)
    }
    organismSize = organismSize.atLeast(cap); organismMass = organismMass.atLeast(cap)
    flowVX = flowVX.atLeast(cap); flowVY = flowVY.atLeast(cap)
    comAccX = comAccX.atLeast(cap); comAccY = comAccY.atLeast(cap)
    for (a in arrayOf(organismOf, organismSize)) java.util.Arrays.fill(a, n0, n, 0)
    for (a in arrayOf(organismMass, flowVX, flowVY, comAccX, comAccY)) java.util.Arrays.fill(a, n0, n, 0.0f)
    if (orgFlowX.size >= n0) {
        orgFlowX = orgFlowX.atLeast(cap); orgFlowY = orgFlowY.atLeast(cap)
        java.util.Arrays.fill(orgFlowX, n0, n, 0.0f); java.util.Arrays.fill(orgFlowY, n0, n, 0.0f)
    }
    return grown
}

/** Поза покоя кости [b] — те же шаги, что buildBoneRestPose для одного кластера. */
internal fun BodyState.restPoseOfBone(b: Int) {
    val ids = rigidBones[b]
    val qx = boneRestQx[b]; val qy = boneRestQy[b]
    var cx = 0.0f; var cy = 0.0f
    for (i in ids) { cx += body.x[i]; cy += body.y[i] }
    cx /= ids.size; cy /= ids.size
    for (k in ids.indices) {
        qx[k] = body.x[ids[k]] - cx
        qy[k] = body.y[ids[k]] - cy
    }
    for (pass in 0 until 3) {
        var sx = 0.0f; var sy = 0.0f
        for (k in ids.indices) { sx += qx[k]; sy += qy[k] }
        if (sx == 0.0f && sy == 0.0f) break
        val dx = sx / ids.size; val dy = sy / ids.size
        for (k in ids.indices) { qx[k] -= dx; qy[k] -= dy }
    }
}

/**
 * Организмы новых частиц [n0, n): связные компоненты по живым рёбрам, номера — после
 * прежних, в порядке первой частицы — как buildOrganisms на целом мире. Размер и масса —
 * по позе покоя, запас среды нулевой.
 */
private fun BodyState.appendOrganisms(n0: Int) {
    val vs = baked.vertStart; val vo = baked.vertOther; val ve = baked.vertEdge
    val dead = baked.edgeDead
    java.util.Arrays.fill(organismOf, n0, n, -1)
    var comp = organismCount
    val queue = orgQueue
    for (s in n0 until n) {
        if (organismOf[s] != -1) continue
        var head = 0; var tail = 0
        organismOf[s] = comp; queue[tail++] = s
        while (head < tail) {
            val v = queue[head++]
            for (k in vs[v] until vs[v + 1]) {
                if (dead[ve[k]]) continue
                val u = vo[k]
                if (organismOf[u] == -1) { organismOf[u] = comp; queue[tail++] = u }
            }
        }
        organismSize[comp] = 0; organismMass[comp] = 0.0f
        flowVX[comp] = 0.0f; flowVY[comp] = 0.0f; comAccX[comp] = 0.0f; comAccY[comp] = 0.0f
        comp++
    }
    for (i in n0 until n) if (!cellDead[i]) organismSize[organismOf[i]]++
    for (i in n0 until n) if (!cellDead[i] && restInvMass[i] > 0.0f) organismMass[organismOf[i]] += 1.0f / restInvMass[i]
    organismCount = comp
}

/**
 * УДАЛИТЬ ТЕЛО — гибель на месте (этап A2.3). Частицы [first, first + count) замирают
 * (invMass = 0) и выходят из контактов, их рёбра гаснут, треугольники умирают, связи
 * выходят из решателя, контур закрывается — тем же путём, что гибель клетки, но без
 * деления организма на куски на каждом ребре: организм исчезает целиком. Номера частиц
 * остаются за мёртвыми; их повторная выдача — следующий шаг (новое тело пока всегда
 * дописывается после всех прежних, иначе ломается порядок рёбер).
 */
internal fun BodyState.removeBody(first: Int, count: Int) {
    val end = first + count
    if (dragId in first until end) { matchWeight[dragId] = 1.0f; dragId = -1 }
    for (v in first until end) {
        if (cellDead[v]) continue
        cellDead[v] = true; deadCount++
        vx[v] = 0.0f; vy[v] = 0.0f; invMass[v] = 0.0f
        localComponents.removeCell(v)
    }
    for (v in first until end) {
        // Нерождённая клетка удалённого тела уже не родится.
        cellUnborn[v] = false
        for (s in baked.vertStart[v] until baked.vertStart[v + 1]) {
            val e = baked.vertEdge[s]
            if (baked.isUnborn(e)) { retireUnbornEdge(e); continue }
            // Связи пары, предел контура, треугольники, очередь пересборки — внутри killEdge.
            killEdge(e, split = false)
        }
    }
    val ct = contacts
    if (ct != null) for (v in first until end) ct.dropFromContacts(v)
    refreshSurface()
    // КЛЕТКА БЕЗ СВЯЗЕЙ ВЫХОДИТ ИЗ КАСАНИЙ САМА, как в killIncidentEdges. refreshSurface пересчитывает поверхность только у
    // концов погашенных рёбер, а у одинокой клетки (зигота до первого деления, оторванная клетка) рёбер нет: она оставалась
    // вершиной касаний — мёртвой, с нулевой обратной массой, то есть «неподвижной» и бессмертной. Любая клетка, чей центр
    // подходил к ней вплотную, получала заявку на гибель глубоким касанием, а сама точка не умирала никогда: невидимое место,
    // где гибнет всё, что его коснётся (отчёт игрока 61e470b2df3a, 07.12.2026: «зиготу съели, и всё, что касается этого
    // места, умирает»). Остальные клетки тела refreshSurface уже вывел (они мертвы), поэтому проверка по active задевает только
    // одиноких: удаление тела без них идёт побитово как прежде.
    for (v in first until end) {
        if (!localSurface.active[v]) continue
        localSurface.update(v)
        surfaceOne[0] = v
        ct?.updateSurface(localSurface, surfaceOne, 1)
    }
    structureVersion++
}
