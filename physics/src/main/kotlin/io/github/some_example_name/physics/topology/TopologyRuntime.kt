package io.github.some_example_name.physics

import kotlin.math.abs
import kotlin.math.sqrt

fun BodyState.probeCells(): BooleanArray = if (probeOn) probe else isFree

/**
 * Пары изгиба вдоль границы: соседи «через одну» и расстояние между ними в позе покоя.
 *
 * Обходить контур по порядку не требуется и было бы хрупко — у рваных краёв и
 * развилок порядок неоднозначен. Достаточно локального признака: вершина, у которой
 * ровно ДВА граничных ребра, лежит внутри гладкого участка контура, и её соседи
 * через одну образуют пару. Вершины развилок (три и более граничных ребра)
 * пропускаются: там «изгиб» не определён.
 */
/**
 * МАССА ИЗ РАДИУСА КЛЕТКИ. Раньше у всех стояла единица, а body.radius разбирался
 * из файла и не использовался нигде.
 *
 * Масса берётся пропорционально ПЛОЩАДИ, то есть квадрату радиуса — мир двумерный,
 * и клетка вдвое большего радиуса весит вчетверо больше, а не вдвое.
 *
 * НОРМИРОВКА НА СРЕДНЮЮ МАССУ ОБЯЗАТЕЛЬНА. Все подобранные константы — податливости,
 * сопротивление среды, вязкость, скорости мышц — взаимодействуют с массой. Если
 * задать массу в абсолютных единицах радиуса, весь набор придётся подбирать заново
 * просто оттого, что редактор сохранил клетки другого размера. При нормировке
 * средняя масса всегда единица, и константы остаются переносимыми между телами.
 *
 * НА ТЕКУЩЕМ ТЕЛЕ ЭТО ТОЖДЕСТВЕННОЕ ПРЕОБРАЗОВАНИЕ: у всех 370 клеток радиус 0.5,
 * значит после нормировки у всех ровно 1.0, и ни одно измеренное число не меняется.
 * Это и хорошо — механизм заводится, а настройки не сбиваются. Разница появится
 * на телах, где геном вырастил клетки разного размера.
 */
/**
 * Строит самоконтакт и предельные длины связей.
 *
 * Предел длины считается на КАЖДУЮ связь отдельно, а не общим числом: радиусы у
 * клеток разные, и общий предел был бы неверен для обеих сторон сразу.
 */
/**
 * Связные компоненты графа связей — это и есть отдельные организмы.
 *
 * ПОЛНЫЙ ОБХОД ТОЛЬКО ПРИ РАСПАДЕ. Разрыв чаще всего ничего не разделяет: концы
 * порванного ребра остаются связаны через соседний треугольник. Поэтому сначала
 * дешёвая проверка (см. splits), и лишь если кусок действительно отвалился —
 * разметка заново. Смежность берётся из запечённой топологии, строить её на каждую
 * пересборку больше не нужно.
 *
 * Смежность по ПОЛНОМУ списку связей, а не по conA/conB: внутрикостные связи в
 * решатель намеренно не попадают (их держит проекция кости), и по ним кости
 * распались бы на отдельные компоненты. На двух телах это давало 126 «организмов»
 * вместо двух.
 */
fun BodyState.buildOrganisms(relabel: Boolean = true) {
    if (!isorganismOfInitialized() || organismOf.size != n) {
        organismOf = IntArray(n); orgQueue = IntArray(n)
    }
    var comp = organismCount
    if (relabel) {
        // Кто чем был ДО перенумерации — по этому куски унаследуют запас среды.
        if (orgPrev.size != n) { orgPrev = IntArray(n); orgSeed = IntArray(n) }
        System.arraycopy(organismOf, 0, orgPrev, 0, n)
        java.util.Arrays.fill(organismOf, -1)
        val vs = baked.vertStart; val vo = baked.vertOther; val ve = baked.vertEdge
        val dead = baked.edgeDead
        val queue = orgQueue
        comp = 0
        for (s in 0 until n) {
            if (organismOf[s] != -1) continue
            orgSeed[comp] = s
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
            comp++
        }
        organismCount = comp
        // Полная разметка бывает только при загрузке и сбросе: все бодрствуют.
        resetSleep()
    }
    // Ёмкость держится по числу клеток: больше компонент, чем клеток, не бывает.
    val fresh = !isorganismSizeInitialized() || organismSize.size < n
    if (fresh) {
        organismSize = IntArray(n); organismMass = FloatArray(n)
        flowVX = FloatArray(n); flowVY = FloatArray(n)
        comAccX = FloatArray(n); comAccY = FloatArray(n)
    }
    // КУСОК УНАСЛЕДУЕТ ЗАПАС СРЕДЫ У ТОГО, ИЗ КОГО ВЫШЕЛ.
    //
    // Раньше запас здесь просто обнулялся всем. А зовётся эта разметка при ЛЮБОМ
    // разрыве, и обнуление стояло вне проверки на распад, поэтому одна порванная
    // связь где угодно в сцене стирала накат у ВСЕХ тел, включая целые и далёкие.
    // Замер (стенд PERF_FLOW): медуза после 10 с гребка, запас 0.663; рвём одну
    // связь, ничего не распадается, организмов как было 8 — запас 0.068, и 2.4
    // секунды обратно. Тело вдруг снова чувствует полное сопротивление и тормозит
    // из-за события, к нему не относящегося.
    //
    // Запас — это СКОРОСТЬ увлечённой воды, а не её импульс: за разгон среды тело уже
    // заплатило (см. FLOW_MASS в applyNormalDrag), и ничего не дублируется оттого, что
    // обе половины получат одну и ту же скорость. Сразу после распада половины и
    // движутся примерно с прежней скоростью, так что это как раз непрерывное
    // продолжение, а обнуление было разрывом.
    if (relabel && !fresh) {
        if (orgFlowX.size < n) { orgFlowX = FloatArray(n); orgFlowY = FloatArray(n) }
        System.arraycopy(flowVX, 0, orgFlowX, 0, n)
        System.arraycopy(flowVY, 0, orgFlowY, 0, n)
        for (o in 0 until comp) {
            val was = orgPrev[orgSeed[o]]
            if (was < 0) { flowVX[o] = 0.0f; flowVY[o] = 0.0f }
            else { flowVX[o] = orgFlowX[was]; flowVY[o] = orgFlowY[was] }
        }
    }
    java.util.Arrays.fill(comAccX, 0, comp, 0.0f)
    java.util.Arrays.fill(comAccY, 0, comp, 0.0f)
    // БЕЗ ПЕРЕНУМЕРАЦИИ РАЗМЕРЫ И МАССЫ НЕ МЕНЯЮТСЯ: кто в каком организме — то же
    // самое, массы берутся из позы покоя. Значит и считать нечего. Раньше два прохода
    // по всем клеткам шли на КАЖДУЮ пересборку, а их бывает под два десятка за тик.
    if (!relabel && organismsCounted) return
    organismsCounted = true
    java.util.Arrays.fill(organismSize, 0, comp, 0)
    java.util.Arrays.fill(organismMass, 0, comp, 0.0f)
    for (i in 0 until n) organismSize[organismOf[i]]++
    // МАССА организма, а не число клеток: запас среды заряжается от скорости
    // ЦЕНТРА МАСС, а она есть сумма m*v делённая на сумму m. См. applyNormalDrag.
    for (i in 0 until n) {
        if (restInvMass[i] <= 0.0f) continue
        organismMass[organismOf[i]] += 1.0f / restInvMass[i]
    }
    if (!rebuilding && !quiet) println("[DemoSession] organisms = $comp (own flow reservoir each)")
}

fun BodyState.buildContacts() {
    if (!isradiusInitialized()) radius = FloatArray(n) { body.radius[it].toFloat() }
    if (!isisFreeInitialized()) isFree = BooleanArray(n)
    isFree.fill(true)
    for (k in 0 until lnkCount) { isFree[lnkA[k]] = false; isFree[lnkB[k]] = false }
    buildProbes()
    // Ёмкость по целому телу, длина — в conCount: после разрыва списки сжимаются на месте.
    val cap = conA.size
    // cap == 0 — мир, чьё первое тело без связей (пул свободных частиц у клиента-игры):
    // linkTorn по умолчанию пустой, и без этой ветки conDead остался бы незаведённым.
    if (linkTorn.size != cap || cap == 0) {
        linkTorn = BooleanArray(cap); conDead = BooleanArray(cap)
        conBoundary = BooleanArray(cap); conTendon = BooleanArray(cap)
    } else {
        linkTorn.fill(false); conDead.fill(false)
    }
    // Рабочая связь каждого ребра нужна отрисовке, чтобы покрасить ТРЕУГОЛЬНИК по его
    // рёбрам. Раньше это была HashMap пар на пять тысяч записей, заново на каждой пересборке.
    // Связи на контуре (свой порог разрыва, см. MEMBRANE_TEAR_STRAIN) — рёбра не больше чем
    // с одним живым треугольником. Всё это заполняется ОДНИМ проходом по связям.
    if (conOfEdge.size != baked.edgeCount) { conOfEdge = IntArray(baked.edgeCount); conOfEdge.fill(-1) }
    conOfEdge.fill(-1)
    if (conNextForEdge.size < conA.size) conNextForEdge = IntArray(conA.size)
    val use = baked.triUse
    for (c in 0 until conCount) {
        val e = conEdge[c]
        conNextForEdge[c] = conOfEdge[e]
        conOfEdge[e] = c
        conBoundary[c] = use[e] <= 1
        // СУХОЖИЛИЕ: связь мышцы с костью. Мышца тянет, кость не поддаётся, и всю
        // деформацию берёт на себя эта связь. См. TENDON_TEAR_FACTOR.
        val a = conA[c]; val b = conB[c]
        conTendon[c] = (muscleOf[a] >= 0) != (muscleOf[b] >= 0)
    }
    rebuildBoundaryLinkLimits()
    // Временные связи роста в пары касаний не идут: касания тела — как у взрослого (TempLinks.kt).
    if (everLinked == null) everLinked = permanentLinkedPairs()
    // Кандидаты касания в позе покоя считаются по ЦЕЛОМУ телу и от разрывов не зависят:
    // радиус контакта клетки не бывает больше половины её самой длинной связи с запасом шва.
    if (restPairs == null) {
        val pa = body.permanentLinkA(); val pb = body.permanentLinkB()
        restPairs = BoundaryContacts.bakeRestPairs(
            n,
            BoundaryContacts.maxContactRadius(n, pa, pb, pa.size,
                radius, CONTACT_SCALE, body.x, body.y, config.contacts.CONTACT_SEAL),
            body.x, body.y, everLinked!!)
    }
    val ct = contacts
    if (ct == null) {
        contacts = BoundaryContacts.build(
            n, conA, conB, conCount, boundA, boundB, boundCount, boundOpp, radius,
            CONTACT_SCALE, CCD_CORE, CONTACT_RESTITUTION, environment.contactFriction,
            body.x, body.y,
            linkScale.toFloat(), CONTACT_MAX_STEP, probeCells(), everLinked,
            cellDead, restPairs, config.contacts,
        )
    } else {
        // Объект переиспользуется: заводить его заново на каждой пересборке стоило
        // дороже всего остального разрыва вместе взятого. См. reconfigure.
        ct.reconfigure(conA, conB, conCount, boundA, boundB, boundCount, boundOpp,
            body.x, body.y, probeCells(), cellDead, restPairs, everLinked)
    }
    localSurface = LocalSurface(body, baked, boneOf, cellDead, radius, CONTACT_SCALE,
        config.contacts.CONTACT_SEAL, PROBE_ANGLE_EPS, isFree, probe, probeOn)
    localBoundary = LocalBoundaryConstraints(body, baked, boneOf)
    for (v in 0 until n) { localSurface.update(v); localBoundary.updateVertex(v) }
    syncBoundaryArrays()
    contacts!!.attachSurface(localSurface)
    localComponents = LocalComponents(baked, organismOf, organismSize, organismMass,
        restInvMass, cellDead, flowVX, flowVY, organismCount, sleep)
    baked.clearDirty()
    // Наименьший радиус контакта в сцене — мерка «кто вообще способен пролезть».
    // См. dbgSeal. Свободная частица меньше мембранной клетки в разы, поэтому мерить
    // проходимость щели надо именно по ней.
    dbgSealMinR = contacts!!.minContactRadius
    contacts!!.also {
        // ПРАВИЛО ОБЩЕЕ, А НЕ ОПЦИЯ СТЕНДА: центр внутри чужого радиуса это
        // проникновение, и оно запрещено везде, а не только в лаборатории.
        it.killOnDeep = deepKillOn
        it.killDepth = KILL_DEPTH
        if (internalMom?.n != n) internalMom = InternalMomentum(n, SPIN_MIN_ARM * linkScale)
        if (contactPressure.size != n) contactPressure = FloatArray(n)
        it.pressure = contactPressure
        it.organismOf = organismOf
        it.noContact = cellNoContact
        it.group = cellGroup
        if (contactPressureN.size != n) contactPressureN = IntArray(n)
        it.pressureN = contactPressureN
        if (crushedCell.size != n) crushedCell = BooleanArray(n)
    }
    applyNoContact()
    if (!rebuilding && !quiet) println("[DemoSession] contact particles = ${boundCount} boundary edges, " +
        "contact radius from boundary edges, seal margin")
    // ПРАВИЛО СМЕРТИ ВИДНО В ЖУРНАЛЕ: иначе замер легко сделать с выключенным
    // правилом и объявить результат.
    if (!rebuilding && !quiet) println("[DemoSession] смерть от проникновения: " +
        (if (contacts!!.killOnDeep) "ВКЛ, порог ${KILL_DEPTH} радиуса, умирают обе клетки (кость не умирает)"
         else "выкл (RB_KILLDEEP=0)"))
}

/**
 * КЛЕТКИ, КОТОРЫЕ ТКАНЬ НЕ ЗАКРЫВАЕТ, — ЗОНДЫ. См. probe.
 *
 * Контур выводится из рёбер: ребро с одним живым треугольником — граница. На
 * ПРАВИЛЬНОЙ сетке этого достаточно, но выгрузка правильной не бывает: у body-export
 * 118 рёбер несут ТРИ треугольника, потому что мелкие клетки (радиус 0.2 против 0.5)
 * вшиты в сетку крупных, и крупный треугольник проходит поверх мелкой клетки. Для
 * рёберной проверки такая клетка «внутри», и контакта у неё нет вовсе — а лежит она
 * СНАРУЖИ контура, до 2.7 средней связи от него. Игрок это и поймал: чужие клетки
 * проходят сквозь мелкие, как через воздух, и только потом упираются в настоящий
 * контур (журнал 30.09, 24 метки — все с радиусом 0.2, все снаружи контура).
 *
 * Второй, независимый признак поверхности: СУММА УГЛОВ треугольников вокруг клетки.
 * У клетки внутри сплошной ткани она равна 2pi, у клетки на краю — меньше. Признак
 * не опирается на манифольдность и ловит 18 из 24 помеченных, а всего добавляет к
 * контуру 26 клеток из 947 — то есть дёшево.
 *
 * Шесть клеток не ловит и он: у них сумма углов БОЛЬШЕ 2pi (до 137%), потому что
 * налегающие треугольники накрывают их с запасом. Это уже поломка сетки, и чинить её
 * надо в редакторе — здесь остаётся записать, что такие клетки существуют.
 */
fun BodyState.buildProbes() {
    if (probe.size != n) probe = BooleanArray(n)
    if (probeAngle.size != n) probeAngle = FloatArray(n)
    java.util.Arrays.fill(probeAngle, 0.0f)
    for (t in 0 until triCount) {
        val a = triA[t]; val b = triB[t]; val c = triC[t]
        probeAngle[a] += angleAt(a, b, c)
        probeAngle[b] += angleAt(b, a, c)
        probeAngle[c] += angleAt(c, a, b)
    }
    val full = 2.0f * Math.PI - PROBE_ANGLE_EPS
    for (i in 0 until n) probe[i] = isFree[i] || probeAngle[i] < full
}

/** Угол при вершине v в треугольнике (v, p, q) в позе ПОКОЯ: топология, не движение. */
fun BodyState.angleAt(v: Int, p: Int, q: Int): Float {
    val ax = (body.x[p] - body.x[v]).toFloat(); val ay = (body.y[p] - body.y[v]).toFloat()
    val bx = (body.x[q] - body.x[v]).toFloat(); val by = (body.y[q] - body.y[v]).toFloat()
    val na = sqrt(ax * ax + ay * ay); val nb = sqrt(bx * bx + by * by)
    if (na < 1e-12f || nb < 1e-12f) return 0.0f
    var c = (ax * bx + ay * by) / (na * nb)
    if (c > 1.0f) c = 1.0f else if (c < -1.0f) c = -1.0f
    return StrictMath.acos((c).toDouble()).toFloat()
}

fun BodyState.buildMasses() {
    restInvMass = FloatArray(n)
    // Нормировка — постоянная мира, а не среднее по загруженному: см. WorldScale.
    val meanArea = worldScale!!.meanCellArea
    for (i in 0 until n) {
        val r = body.radius[i].toFloat()
        val m = if (meanArea > 0.0f) (r * r) / meanArea else 1.0f
        restInvMass[i] = if (m > 1e-12f) 1.0f / m else 1.0f
    }
}

/**
 * ПОСЛЕДНЯЯ HashMap УБРАНА. Здесь стояла HashMap<Int, MutableList<Int>> со списком
 * голых соседей у каждой клетки: на каждую такую связь — Integer в куче, ArrayList на
 * клетку, и всё это заново на каждой пересборке, а их бывают десятки за тик. Заменено
 * на обычные CSR-массивы: степени, префиксные суммы, соседи подряд.
 *
 * Порядок ИЗМЕНИЛСЯ и не мог не измениться: обход HashMap идёт по корзинам, а теперь
 * клетки идут строго по возрастанию номера. Пары внутри клетки по-прежнему в порядке
 * связей. На нынешних телах лоскутов нет вовсе (их заводит только разрыв), а после
 * разрыва проверки и журналы сходятся.
 */
fun BodyState.buildFlaps() {
    // Ни одного голого ребра — лоскутов нет по определению, искать нечего.
    // См. BakedTopology.bareEdges: проход по всем связям стоил семь миллисекунд
    // из сорока на тяжёлом прогоне, и почти всегда впустую.
    if (baked.bareEdges == 0) {
        flapCount = 0
        if (!rebuilding && !quiet) println("[DemoSession] flap angles = 0")
        return
    }
    val use = baked.triUse
    if (flapDeg.size != n) { flapDeg = IntArray(n); flapStart = IntArray(n + 1) }
    java.util.Arrays.fill(flapDeg, 0)
    var bare = 0
    for (c in 0 until conCount) {
        if (use[conEdge[c]] > 0) continue
        flapDeg[conA[c]]++; flapDeg[conB[c]]++; bare++
    }
    if (bare == 0) {
        flapCount = 0
        if (!rebuilding && !quiet) println("[DemoSession] flap angles = 0")
        return
    }
    flapStart[0] = 0
    for (i in 0 until n) flapStart[i + 1] = flapStart[i] + flapDeg[i]
    val total = flapStart[n]
    if (flapNb.size < total) flapNb = IntArray(total)
    System.arraycopy(flapStart, 0, flapDeg, 0, n)   // курсоры записи
    for (c in 0 until conCount) {
        if (use[conEdge[c]] > 0) continue
        val i = conA[c]; val j = conB[c]
        flapNb[flapDeg[i]++] = j
        flapNb[flapDeg[j]++] = i
    }
    var m = 0
    for (v in 0 until n) {
        val d = flapStart[v + 1] - flapStart[v]
        if (d >= 2) m += d * (d - 1) / 2
    }
    if (flapA.size < m) { flapA = IntArray(m); flapB = IntArray(m); flapRest = FloatArray(m) }
    if (flapV.size < m) flapV = IntArray(m)
    var k = 0
    for (v in 0 until n) {
        val s = flapStart[v]; val e = flapStart[v + 1]
        if (e - s < 2) continue
        for (p in s until e) for (q in p + 1 until e) {
            val i = flapNb[p]; val j = flapNb[q]
            if (i == j) continue
            val dx = (body.x[i] - body.x[j]).toFloat()
            val dy = (body.y[i] - body.y[j]).toFloat()
            flapA[k] = i; flapB[k] = j; flapRest[k] = sqrt(dx * dx + dy * dy); flapV[k] = v; k++
        }
    }
    flapCount = k
    if (!rebuilding && !quiet) println("[DemoSession] flap angles = $flapCount")
}

fun BodyState.buildBend() {
    if (bendNb0.size != n) { bendNb0 = IntArray(n); bendNb1 = IntArray(n); bendDeg = IntArray(n) }
    val nb0 = bendNb0; val nb1 = bendNb1; val deg = bendDeg
    java.util.Arrays.fill(nb0, -1); java.util.Arrays.fill(nb1, -1); java.util.Arrays.fill(deg, 0)
    for (e in 0 until boundCount) {
        val i = boundA[e]; val j = boundB[e]
        if (deg[i] == 0) nb0[i] = j else if (deg[i] == 1) nb1[i] = j
        deg[i]++
        if (deg[j] == 0) nb0[j] = i else if (deg[j] == 1) nb1[j] = i
        deg[j]++
    }
    if (!isbendAInitialized() || bendA.size < n) {
        bendA = IntArray(n); bendB = IntArray(n); bendRest = FloatArray(n)
    }
    var m = 0
    for (v in 0 until n) {
        if (deg[v] != 2) continue
        val i = nb0[v]; val j = nb1[v]
        if (i < 0 || j < 0 || i == j) continue
        val dx = (body.x[i] - body.x[j]).toFloat()
        val dy = (body.y[i] - body.y[j]).toFloat()
        bendA[m] = i; bendB[m] = j; bendRest[m] = sqrt(dx * dx + dy * dy); m++
    }
    bendCount = m
    if (!rebuilding && !quiet) println("[DemoSession] bend pairs = $bendCount on $boundCount boundary edges")
}

/**
 * Поза покоя костей: смещения от центроида кластера, один раз и навсегда.
 *
 * Центроид считается в double НАМЕРЕННО: это подготовка, а не горячий путь, и
 * именно здесь дешевле всего убить сокращение разрядов. В движке это делает
 * запекатель BakedLayout, в рантайме double не появляется.
 *
 * Сумма смещений досаживается в ноль итерацией: после вычитания среднего во float
 * сумма остаётся порядка 1e-6, второй проход убирает и её. Без этого проекция кости
 * каждый подшаг сдвигала бы кость на этот остаток — а это и был дрейф.
 */
fun BodyState.buildBoneRestPose() {
    boneRestQx = Array(rigidBones.size) { FloatArray(rigidBones[it].size) }
    boneRestQy = Array(rigidBones.size) { FloatArray(rigidBones[it].size) }
    var maxSize = 1
    rigidBones.forEachIndexed { b, ids ->
        if (ids.size > maxSize) maxSize = ids.size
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
    boneDx = FloatArray(maxSize)
    boneDy = FloatArray(maxSize)
}

/**
 * Граница тела — рёбра, входящие ровно в ОДИН треугольник.
 *
 * Внутреннее ребро делят два треугольника, граничное — только один. Это работает на
 * любой топологии, включая рваные края и отростки, и не требует ни обхода контура,
 * ни знания порядка вершин.
 *
 * Считается по ВСЕМ треугольникам, а не по списку связей решателя: внутрикостных
 * связей мы не создаём, но поверхность кости средой омывается точно так же.
 */
fun BodyState.buildBoundary() {
    val use = baked.triUse
    // Обход идёт по ВСЕМ связям, а не по ключам карты треугольников. Связь в тонком
    // отростке (шириной в одну клетку) не входит НИ В ОДИН треугольник, в карту не
    // попадает вовсе — и, считая только по карте, я терял такие рёбра целиком.
    // А это как раз хвост и плавники, то есть основная гребущая поверхность.
    if (!isboundAInitialized() || boundA.size < lnkCount) {
        boundA = IntArray(lnkCount); boundB = IntArray(lnkCount); boundOpp = IntArray(lnkCount)
    }
    var m = 0
    for (k in 0 until lnkCount) {
        val e = lnkEdge[k]
        if (use[e] > 1) continue
        boundA[m] = lnkA[k]; boundB[m] = lnkB[k]
        // ТРЕТЬЯ ВЕРШИНА — ВНУТРЕННЯЯ СТОРОНА РЕБРА. У ребра с одним треугольником
        // она есть, и по ней контакт узнаёт, где «наружу»: см. solveContourSide.
        // У ГОЛОГО ребра (ни одного треугольника — тонкий отросток в одну клетку)
        // внутренней стороны нет вовсе, и там стоит -1: у нитки нет изнутри.
        boundOpp[m] = -1
        if (use[e] == 1) {
            val t = baked.liveTri(e)
            if (t >= 0) {
                val a = lnkA[k]; val b = lnkB[k]
                val t0 = body.triA[t]; val t1 = body.triB[t]; val t2 = body.triC[t]
                boundOpp[m] = when {
                    t0 != a && t0 != b -> t0
                    t1 != a && t1 != b -> t1
                    else -> t2
                }
            }
        }
        m++
    }
    boundCount = m
    if (!rebuilding && !quiet) println("[DemoSession] boundary edges = $boundCount")
}

/**
 * Кластер мышцы у связи и у треугольника. См. MUSCLE_TOUCH.
 *
 * Строгое правило: оба конца связи и все три вершины треугольника в ОДНОМ кластере.
 * Кольцо вокруг мышцы попадает внутрь не здесь, а раньше — расширением самого списка
 * клеток, см. growMuscles(). Бахрома (режим 2) считается прямо тут.
 *
 * Когда клетки в РАЗНЫХ кластерах, побеждает большинство вершин, а при равенстве —
 * меньший номер. Правило не зависит от того, в каком порядке записаны концы связи и
 * вершины треугольника: иначе физика зависела бы от порядка строк в выгрузке.
 */
/**
 * Связи решателя из полного списка рёбер: внутрикостные пропускаются, их держит
 * проекция кости. Раньше это место было списками ArrayList<Int> и ArrayList<Double>
 * — то есть на каждую связь по Integer и Double в куче, пять тысяч коробок на сборку,
 * и всё это сразу в мусор. Массивы заводятся по числу рёбер (больше связей не
 * бывает) и переиспользуются между сборками.
 */
fun BodyState.fillConstraints(): Int {
    var m = 0
    for (k in 0 until lnkCount) {
        val i = lnkA[k]; val j = lnkB[k]
        if (boneOf[i] != -1 && boneOf[i] == boneOf[j]) continue
        val dx = body.x[i] - body.x[j]; val dy = body.y[i] - body.y[j]
        conA[m] = i; conB[m] = j
        conRest[m] = sqrt((dx * dx + dy * dy).toFloat())
        conEdge[m] = lnkEdge[k]
        conMuscle[m] = muscleOfPair(i, j)
        m++
    }
    return m
}

/**
 * Уплотнять рабочие списки только когда мёртвых накопилось заметно: 1/64 связей или треугольников.
 * Мёртвые записи решатель пропускает по conDead, а проход по всему миру на каждый тик с разрывом
 * стоил 2.4 мс в одном потоке (замер 10.11, 34 червя).
 */
internal fun BodyState.compactionDue(): Boolean {
    // Длины списков — какими их оставила бы полная упаковка на каждом своём тике (упаковка по месту записи не
    // выбрасывает, см. deferredDeadCons): порог, а с ним и тики упаковки, те же, что раньше.
    //
    // ЗАМЕЧЕНО 28.11 (не правлено — правка сдвинула бы тики упаковки и биты): нерождённые треугольники растущего
    // организма идут здесь как мёртвые, а упаковка их не выбрасывает. Пока в мире растёт организм, порог 1/64 обычно
    // превышен, и упаковка идёт на каждом тике с разрывом или гибелью. Поэтому она и сделана по месту.
    val cons = conCount - deferredDeadCons
    val tris = triCount - deferredDeadTris
    return tearQueueN * 64 >= cons || (tris - baked.liveTriangleCount) * 64 >= tris
}

/**
 * Поднять linkTorn у связи [c] — с записью в tornMarks: упаковка тика снимает пометку по этому списку, а не
 * проходом по всем связям мира (задача «без пересборок мира», 28.11.2026). Зовётся на событии (разрыв, пробой).
 */
internal fun BodyState.markLinkTorn(c: Int) {
    if (linkTorn[c]) return
    linkTorn[c] = true
    if (tornMarkN == tornMarks.size) tornMarks = tornMarks.copyOf(tornMarkN * 2)
    tornMarks[tornMarkN++] = c
}

/**
 * Списки пометок упаковки по месту (tornMarks, triInvertedAny) — по самим пометкам, проходом по спискам. Только там,
 * где списки и так собираются целиком (уплотнение мира, чтение снимка).
 */
internal fun BodyState.collectTornMarks() {
    tornMarkN = 0
    for (c in 0 until conCount) if (linkTorn[c]) {
        if (tornMarkN == tornMarks.size) tornMarks = tornMarks.copyOf(tornMarkN * 2)
        tornMarks[tornMarkN++] = c
    }
    triInvertedAny = false
    for (t in 0 until triCount) if (triInverted[t]) { triInvertedAny = true; break }
}

/** Остаётся ли запись ребра [e] в рабочих списках после упаковки: живое или нерождённое (родится — оживёт). */
internal fun BodyState.keptEdge(e: Int): Boolean = !baked.edgeDead[e] || baked.isUnborn(e)

/** То же у треугольника [id] (номер из исходной топологии). */
internal fun BodyState.keptTriangle(id: Int): Boolean = baked.triAlive[id] || baked.isTriUnborn(id)

fun BodyState.rebuildTimed() {
    val t0 = System.nanoTime()
    rebuilding = true
    try { rebuildAfterTear() } finally { rebuilding = false }
    dbgRebuildNs += System.nanoTime() - t0
    dbgRebuildN++
}

/** Погасить ребро немедленно и запомнить для пересборки в конце тика. */
fun BodyState.killEdgeNow(e: Int) = killEdge(e, split = true)

/**
 * Погасить ребро. [split] — разделить организм, если разрыв его рассёк; при удалении
 * тела целиком (removeBody) делить незачем: организм исчезает весь, а поиск сторон на
 * каждом ребре тела стоил бы порядка размера тела на ребро. [quiet] — снята временная связь
 * роста (TempLinks.kt): не разрыв — ни журнала гибели рёбер для клиента, ни счёта разрывов,
 * ни пересмотра кости.
 */
internal fun BodyState.killEdge(e: Int, split: Boolean, quiet: Boolean = false) {
    if (!baked.kill(e)) return
    structureVersion++
    if (split) {
        if (!quiet) {
            // Ребро между клетками одной кости: её связность пересмотрят между тиками. См. BoneSplit.kt.
            noteBoneEdgeDeath(e)
            if (2 * edgeDeathN + 2 > edgeDeathLog.size) edgeDeathLog = edgeDeathLog.copyOf(edgeDeathLog.size * 2)
            edgeDeathLog[2 * edgeDeathN] = baked.edgeU(e); edgeDeathLog[2 * edgeDeathN + 1] = baked.edgeV(e)
            edgeDeathN++
        }
        // Разрыв будит организм: у спящего связь рвёт только чужой удар (гибель клетки).
        sleep.requestWake(baked.edgeU(e))
        // Разделяем компоненту ДО следующего удаления. split ищет две стороны
        // одного разрыва; если сначала погасить целую пачку рёбер, сторон может быть
        // больше двух. Тогда несколько уже несвязанных кусков сохраняли общий ID,
        // запас среды и коррекцию импульса (запись 21.10, метки 470/501/876).
        // Обход остаётся локальным и двусторонним; полного пересчёта мира нет.
        localComponents.split(e)
        organismCount = localComponents.count
    }
    // Все связи одной пары гаснут вместе; это не требует второй проверки
    // edgeDead на каждой связи в каждом проходе решателя.
    var c = conOfEdge[e]
    while (c >= 0) { conDead[c] = true; c = conNextForEdge[c] }
    updateBoundaryLinkLimit(e)
    // У погибших треугольников открылись новые края. Они должны попасть даже
    // в уже начатый проход пределов; refreshSurface обновит контакты следом.
    for (s in baked.edgeTriStart[e] until baked.edgeTriStart[e + 1]) {
        val t = baked.edgeTris[s]
        // Нерождённый треугольник с порванной стороной уже не родится — умер насовсем.
        baked.forgetTriUnborn(t)
        if (!baked.triAlive[t]) constraintBlocks?.removeTriangle(t)
        for (k in 0..2) {
            val adjacent = baked.triEdge[3 * t + k]
            if (adjacent >= 0) updateBoundaryLinkLimit(adjacent)
        }
    }
    if (tearQueueN == tearQueue.size) tearQueue = tearQueue.copyOf(tearQueue.size * 2)
    tearQueue[tearQueueN++] = e
    if (quiet) tearQueueQuiet++
    tearsPending = true
    // Погибли треугольники ребра — кольца мышц у его концов другие.
    refreshCellScaleRing(baked.edgeU(e)); refreshCellScaleRing(baked.edgeV(e))
}

/**
 * Возврат топологии к целой. Обязателен при сбросе: без него порванное тело
 * оставалось бы порванным навсегда, и любой следующий замер шёл бы уже по
 * другому телу. В регрессионной проверке это било бы особенно тихо — тесты
 * идут подряд по одному экземпляру.
 */
fun BodyState.restoreTopology() {
    // Разделённые кости — снова по описанию: ниже по ним отбираются связи решателя.
    restoreSplitBones()
    // Целое тело — это и живые клетки. Без этого лопнувшие при сбросе оставались
    // мёртвыми: не рисовались, не сталкивались, а первое же лопание снова рвало все
    // их восстановленные связи — в свежем теле появлялись дыры. Стенд столкновений
    // сбрасывается перед каждой вариацией, и мёртвые копились там от сцены к сцене.
    cellDead.fill(false)
    cellUnborn.fill(false)
    conGrowTarget.fill(0.0f); conGrowAge.fill(0); triGrowTarget.fill(0f); growEdgeN = 0; growTriN = 0
    deadCount = 0
    crushedCell.fill(false)
    lnkCount = body.linkCount
    lnkA = body.linkA.copyOf(); lnkB = body.linkB.copyOf()
    triCount = body.triCount
    baked.restore()
    lnkEdge = baked.linkEdge.copyOf()
    triId = IntArray(triCount) { it }
    triA = body.triA.copyOf(); triB = body.triB.copyOf(); triC = body.triC.copyOf()
    triRestArea2 = body.triRestArea2.copyOf()
    triMuscle = IntArray(triCount) { t -> muscleOfTri(triA[t], triB[t], triC[t]) }
    triInverted = BooleanArray(triCount)

    if (conA.size < lnkCount) {
        conA = IntArray(lnkCount); conB = IntArray(lnkCount)
        conRest = FloatArray(lnkCount); conMuscle = IntArray(lnkCount)
        conEdge = IntArray(lnkCount)
    }
    conCount = fillConstraints()

    tearsPending = false
    tearQueueN = 0
    tearQueueQuiet = 0
    tornTotal = 0
    // Списки заново из описания: мёртвых записей и пометок нет (упаковка по месту, rebuildAfterTear).
    deferredDeadCons = 0; deferredDeadTris = 0; tornMarkN = 0; triInvertedAny = false
    edgeSettled = BooleanArray(0); triSettled = BooleanArray(0)
    conHold.fill(0); triHold.fill(0)
    // Множители клеток — вход клиента, сброс их не трогает; связи и треугольники — заново.
    if (conCellScale.size < conA.size) conCellScale = FloatArray(conA.size) { 1f }
    if (triCellScale.size < triA.size) triCellScale = FloatArray(triA.size) { 1f }
    if (conSoftness.size < conA.size) conSoftness = FloatArray(conA.size) { 1f }
    if (triSoftness.size < triA.size) triSoftness = FloatArray(triA.size) { 1f }
    recomputeCellScales()
    buildBoundary(); buildBend(); buildFlaps(); buildOrganisms(); buildContacts()
    initializeConstraintBlocks()
    // Целые тела — все клетки рождены: временные связи роста сняты, и рабочие списки сразу без них (TempLinks.kt).
    rebuildTempRetire()
    if (retireAllTempEdges()) { packWorkingLists(); rebuildTempRetire() }
}

/**
 * Полная упаковка — когда мёртвых записей, оставленных упаковкой по месту, набралось 1/8 списка: тогда списки
 * сдвигаются, и номера связей и треугольников снова те же, что дала бы упаковка на каждом тике.
 */
private const val DEFERRED_DEAD_SHARE = 8

/**
 * УПАКОВКА ТИКА ПО МЕСТУ (задача «без пересборок мира», 28.11.2026). Полная упаковка (packWorkingLists) шла на каждом
 * тике с разрывом или гибелью (см. compactionDue) и стоила проход по всему миру: на Galaxy A21s (30k частиц,
 * 7 воркеров) +54 мс к шагу после разрыва и +25 после гибели клетки при шаге 44 мс (EventCostBench, снимок nr1).
 *
 * Здесь — всё, что полная упаковка меняет в поведении, на тех же тиках, но по месту:
 *  - structureVersion++ (контакты ищут пары заново), refreshSurface;
 *  - связи погибших рёбер — вон из цепочек ребра (conOfEdge): полная строит их только из оставшихся;
 *  - linkTorn снимается у помеченных (tornMarks), triInverted — если диагностика его поднимала;
 *  - плотные индексы блоков пакуются в задетых блоках (packDirty), как и прежде;
 *  - общий список пределов контура — те же связи по возрастанию номера (BoundaryLinkLimits.normalize).
 * Не делается только сдвиг списков: записи погибших остаются мёртвыми, решатель их пропускает. conBoundary не
 * пересчитывается: у живых связей он и так ведётся по месту (updateBoundaryLinkLimit), а у нерождённых не читается
 * до рождения, где его считает activateCell. conTendon от смерти не меняется.
 */
fun BodyState.rebuildAfterTear() {
    // Полная — только если мёртвых записей набралось много (доля DEFERRED_DEAD_SHARE): тогда сдвиг окупается.
    // До нового закона (29.11.2026) она шла ещё в двух случаях, чтобы повторить прежнюю раскладку: дописанное тело
    // положило в блоки записи погибших (полная сборка блоков; теперь блоки только дописываются) и массивы связей по номеру
    // записи короче списка после нового тела (перенос записи за их длину брал значение прежнего хозяина места). Обе —
    // полный проход по миру на ближайшем разрыве после каждого нового тела.
    if (forceFullPacking ||
        (tearQueueN > 0 && (deferredDeadCons * DEFERRED_DEAD_SHARE >= conCount || deferredDeadTris * DEFERRED_DEAD_SHARE >= triCount))) {
        packWorkingLists()
        return
    }
    tearsPending = false
    structureVersion++
    var t = System.nanoTime()
    dbgRebuildCount++
    refreshSurface()
    val nd = tearQueueN
    tearQueueN = 0
    if (nd == 0) {
        // Полная упаковка здесь паковала только треугольники — если в списке были не только живые.
        if (triCount - deferredDeadTris != baked.liveTriangleCount) settleTrianglesInPlace()
    } else {
        tornTotal += nd - tearQueueQuiet
        tearQueueQuiet = 0
        settleTrianglesInPlace()
        settleConstraintsInPlace(nd)
    }
    val now = System.nanoTime()
    dbgRebuildSec[0] += now - t; dbgRebuildTot[0] += now - t
}

/** Треугольники упаковки по месту: что полная (compactTriangles) меняет, кроме сдвига. */
private fun BodyState.settleTrianglesInPlace() {
    constraintBlocks?.areas?.packDirty()
    if (triInvertedAny) { triInverted.fill(false); triInvertedAny = false }
    val gone = baked.trianglesGone
    // Хвост прежней раскладки на этот тик — до отметки погибших (DeferredPacking.kt).
    recordTailTris(gone)
    if (gone > 0) {
        if (triSettled.size < body.triCount) triSettled = triSettled.copyOf(body.triCount)
        val ids = baked.goneTriangles
        for (k in 0 until gone) triSettled[ids[k]] = true
    }
    deferredDeadTris += gone
    baked.trianglesGone = 0
}

/** Связи упаковки по месту для рёбер очереди разрывов [nd]: все их связи выбыли (погибшее или снятое нерождённое ребро). */
private fun BodyState.settleConstraintsInPlace(nd: Int) {
    if (edgeSettled.size < baked.edgeCount) edgeSettled = edgeSettled.copyOf(baked.edgeCount)
    val gone = queuedDeadCons(nd)
    // Хвост прежней раскладки на этот тик — до отметки погибших (DeferredPacking.kt).
    recordTailCons(gone)
    for (k in 0 until nd) {
        val e = tearQueue[k]
        conOfEdge[e] = -1
        edgeSettled[e] = true
    }
    deferredDeadCons += gone
    for (k in 0 until tornMarkN) linkTorn[tornMarks[k]] = false
    tornMarkN = 0
    constraintBlocks?.links?.packDirty()
    boundaryLinkLimits.normalize { c -> !conDead[c] && conBoundary[c] && !sleep.isAsleep(organismOf[conA[c]]) }
    // Полная упаковка сократила бы список связей: план связей (solveConstraints) к нему уже неприменим.
    sweepPlanOff()
}

/** Полная упаковка: сдвиг рабочих списков с сохранением порядка и всё производное от номеров заново. */
internal fun BodyState.packWorkingLists() {
    tearsPending = false
    structureVersion++
    var t = System.nanoTime()
    fun lap(k: Int) {
        val now = System.nanoTime()
        dbgRebuildSec[k] += now - t; dbgRebuildTot[k] += now - t; t = now
    }
    dbgRebuildCount++

    // Мёртвые рёбра гасятся в запечённой топологии: треугольники на них умирают сами,
    // счётчики треугольников у соседних рёбер уменьшаются. Раньше мёртвые пары
    // сортировались, и каждая связь и каждый треугольник искались среди них двоичным
    // поиском. Ребро — пара клеток, поэтому все связи одной пары умирают вместе, как и
    // тогда. Порядок живых списков прежний, результат побитово тот же — проверено
    // контрольными суммами по каждому тику шести журналов игрока.
    // Очередь уже погашенных рёбер — её набрал killEdgeNow по ходу тика.
    refreshSurface()
    val nd = tearQueueN
    tearQueueN = 0
    if (nd == 0) {
        // Самостоятельная смерть треугольника не меняет индексы связей и компоненты.
        // Контур уже обновлён через dirtyVertices; трогать все связи здесь незачем.
        if (triCount != baked.liveTriangleCount) {
            // Отложенные записи упаковки по месту: хвост — как у прежней раскладки (DeferredPacking.kt).
            val tail = deferredDeadTris > 0
            if (tail) recordTailTris(baked.trianglesGone)
            compactTriangles()
            if (tail) restoreTailTris()
            deferredDeadTris = 0; baked.trianglesGone = 0; triInvertedAny = false
        }
        lap(0)
        return
    }
    // Тихо снятые временные связи роста (TempLinks.kt) уходят из списков, как порванные, но разрывом не считаются.
    tornTotal += nd - tearQueueQuiet
    tearQueueQuiet = 0
    val edgeDead = baked.edgeDead
    // Нерождённое ребро (рост тела) мертво, но из рабочих списков не выбрасывается:
    // клетка родится, и связь оживёт на том же месте. См. BakedTopology.edgeUnborn.
    val unborn = baked.edgeUnborn
    fun kept(e: Int) = !edgeDead[e] || (e < unborn.size && unborn[e])

    // 1. Полный список связей. Сжатие НА МЕСТЕ: пишущий индекс никогда не обгоняет
    //    читающий, а массивы остаются прежней ёмкости — длина живёт в счётчике.
    //
    // НАЧИНАЕМ С ПЕРВОГО МЁРТВОГО, А НЕ С НУЛЯ. До него список не меняется вовсе:
    // ни один элемент не сдвигается, и переписывать их на самих себя незачем. Рвётся
    // за раз одна-две связи, так что в среднем это половина прохода, а при разрыве
    // в хвосте — почти ничего. Результат тот же до бита.
    run {
        var m = 0
        while (m < lnkCount && kept(lnkEdge[m])) m++
        var k = m
        while (k < lnkCount) {
            if (kept(lnkEdge[k])) {
                lnkA[m] = lnkA[k]; lnkB[m] = lnkB[k]; lnkEdge[m] = lnkEdge[k]; m++
            }
            k++
        }
        lnkCount = m
    }

    // 2. Умершие при разрыве ребра или долгой инверсии треугольники. С отложенными записями упаковки по месту хвост —
    //    как у прежней раскладки (DeferredPacking.kt).
    val tailTris = deferredDeadTris > 0
    if (tailTris) recordTailTris(baked.trianglesGone)
    compactTriangles()
    if (tailTris) restoreTailTris()

    // 3. Рабочие связи решателя — тем же правилом, что при загрузке.
    //
    // ДЛИНА ПОКОЯ ПЕРЕЕЗЖАЕТ, А НЕ СЧИТАЕТСЯ ЗАНОВО. При пластичности она уже не
    // равна длине в позе покоя: ткань текла. Пересчёт из body.x стирал бы всё
    // накопленное течение на каждом разрыве, то есть ровно там, где оно и нужно.
    // Треугольникам это уже сделано выше — их площадь покоя переносится из старого
    // массива, а не берётся из файла.
    //
    // Рабочие связи — это полный список без внутрикостных, в том же порядке. Новый
    // полный список — старый без мёртвых, значит новые рабочие связи — ровно старые
    // рабочие без мёртвых, в том же порядке. Их и оставляем, вместе с длиной покоя.
    val tailCons = deferredDeadCons > 0
    if (tailCons) recordTailCons(queuedDeadCons(nd))
    run {
        var m = 0
        while (m < conCount && kept(conEdge[m])) m++
        var c = m
        while (c < conCount) {
            if (kept(conEdge[c])) {
                constraintBlocks?.moveConstraint(c, m)
                conA[m] = conA[c]; conB[m] = conB[c]; conRest[m] = conRest[c]
                conDead[m] = conDead[c]
                // Короткие массивы (окно после нового тела: conFiberC2, conGrowTarget, conGrowAge растут по связям
                // описания): запись из-за их длины переезжает со значением по умолчанию, а не берёт чужое на месте
                // назначения (новый закон 29.11.2026: тогда упаковка по месту, которая записи не двигает, даёт то же).
                if (conHold.size > m) conHold[m] = if (conHold.size > c) conHold[c] else 0
                conMuscle[m] = conMuscle[c]; conEdge[m] = conEdge[c]; conCellScale[m] = conCellScale[c]; conSoftness[m] = conSoftness[c]
                if (conFiberC2.size > m) conFiberC2[m] = if (conFiberC2.size > c) conFiberC2[c] else 1f // волокно мышцы (MuscleFiber.kt)
                if (conGrowTarget.size > m) conGrowTarget[m] = if (conGrowTarget.size > c) conGrowTarget[c] else 0.0f
                if (conGrowAge.size > m) conGrowAge[m] = if (conGrowAge.size > c) conGrowAge[c] else 0
                m++
            }
            c++
        }
        // Хвост за уплотнённым списком — свободные места: следующее дописанное тело займёт
        // их своими связями, и чужая цель дорастания им не нужна.
        if (conGrowTarget.size > m) java.util.Arrays.fill(conGrowTarget, m, minOf(conCount, conGrowTarget.size), 0.0f)
        conCount = m
        if (tailCons) restoreTailCons()
        constraintBlocks?.links?.packDirty()
    }

    // Контур, пары покоя и компоненты уже обновлены локально в подшаге.
    // Здесь только упаковка рабочих массивов с сохранением порядка и пластики.
    conOfEdge.fill(-1)
    for (c in 0 until conCount) {
        conNextForEdge[c] = conOfEdge[conEdge[c]]
        conOfEdge[conEdge[c]] = c
        // Живое ребро внутри кости сохраняет топологию, но его пружина отключена.
        // conDead переезжает с рабочей записью. Рождение само включает нужные связи.
        linkTorn[c] = false
        conBoundary[c] = baked.triUse[conEdge[c]] <= 1
        conTendon[c] = (muscleOf[conA[c]] >= 0) != (muscleOf[conB[c]] >= 0)

    }
    rebuildBoundaryLinkLimits()
    // Списки без мёртвых записей, пометки сняты со всех оставшихся (linkTorn, triInverted), записи погибших сдвиг
    // из блоков снял так же, как в прежней раскладке.
    deferredDeadCons = 0; deferredDeadTris = 0; baked.trianglesGone = 0
    tornMarkN = 0; triInvertedAny = false
    lap(0)
}

fun BodyState.refreshSurface() {
    // Отдельный таймер: обновление вызывается и внутри других измеряемых стадий.
    val surfaceT0 = if (DEBUG_CHECKS && dbgTimeOn) System.nanoTime() else 0L
    val count = baked.dirtyCount
    if (count == 0) {
        if (DEBUG_CHECKS && dbgTimeOn) dbgTimeNs[12] += System.nanoTime() - surfaceT0
        return
    }
    structureVersion++
    val changed = baked.dirtyVertices
    // Устройство тика заливает заново тела задетых вершин (DeviceJournal): любая смена топологии проходит здесь.
    deviceJournal?.cells(changed, count)
    for (k in 0 until count) {
        val v = changed[k]
        localSurface.update(v)
        localBoundary.updateVertex(v)
        for (s in baked.vertStart[v] until baked.vertStart[v + 1]) {
            val e = baked.vertEdge[s]
            updateBoundaryLinkLimit(e)
        }
    }
    syncBoundaryArrays()
    contacts?.updateSurface(localSurface, changed, count)
    dbgSealMinR = contacts?.minContactRadius ?: 0.0f
    baked.clearDirty()
    if (DEBUG_CHECKS && dbgTimeOn) dbgTimeNs[12] += System.nanoTime() - surfaceT0
}

fun BodyState.syncBoundaryArrays() {
    boundA = localBoundary.a; boundB = localBoundary.b; boundOpp = localBoundary.opposite
    boundCount = localBoundary.count
    bendA = localBoundary.bend.a; bendB = localBoundary.bend.b; bendRest = localBoundary.bend.rest
    bendCount = localBoundary.bend.count
    flapA = localBoundary.flap.a; flapB = localBoundary.flap.b; flapRest = localBoundary.flap.rest; flapV = localBoundary.flap.owner
    flapCount = localBoundary.flap.count
}

/** Порвалась ли хоть одна из трёх сторон треугольника. */
fun BodyState.triTorn(t: Int): Boolean {
    val te = baked.triEdge; val o = 3 * triId[t]
    for (k in 0..2) {
        val e = te[o + k]
        if (e < 0) continue
        val c = conOfEdge[e]
        if (c >= 0 && linkTorn[c]) return true
    }
    return false
}

/** Рабочая связь пары клеток или -1. Разбору журнала. */
fun BodyState.conIndexOf(i: Int, j: Int): Int {
    val e = baked.edgeOf(i, j)
    return if (e < 0) -1 else conOfEdge[e]
}

/**
 * Клетки без касаний (cellNoContact) — вон из набора клеток касания после полной пересборки
 * контактов: reconfigure строит набор по контуру и флага не знает. Тот же путь, что обновление по
 * месту (updateSurface), — с парами покоя. Проход по миру, но только при перестройке.
 */
internal fun BodyState.applyNoContact() {
    val ct = contacts ?: return
    val nc = cellNoContact
    var k = 0
    for (i in 0 until minOf(n, nc.size)) if (nc[i]) k++
    if (k == 0) return
    val list = IntArray(k)
    k = 0
    for (i in 0 until minOf(n, nc.size)) if (nc[i]) list[k++] = i
    ct.updateSurface(localSurface, list, k)
}
