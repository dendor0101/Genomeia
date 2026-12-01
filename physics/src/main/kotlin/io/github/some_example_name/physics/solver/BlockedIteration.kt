package io.github.some_example_name.physics

/** Начальный размер принятого блочного решателя, ещё не оптимум для всех CPU.
 * 21.10: плотный вариант 1000 при 16×4 ускорил запись на 8,3%, но замедлил 100k.
 * Оставлен по решению пользователя также как основа будущей параллельности.
 * Размер меняет порядок стадий и численный результат: подбирать с проверкой повторов.
 *
 * 500 ВМЕСТО 1000 (24.11.2026, по просьбе автора проверить блоки мельче; docs/physics/reference.md, находка 41). Блок —
 * кусок одного тела, и у тел игроков их мало: тело в 3057 клеток — 4 блока по 1000, по два на чётность, больше двух
 * воркеров его не считают. Замер ожидания воркеров (тела игроков, 20 подшагов): на Galaxy A21s (6.5 тысячи клеток,
 * 7 воркеров) воркеры ждали 58% времени параллельных стадий, проход блоков шёл с загрузкой 44% при 5 блоках на
 * стадию. Блоки по 500: A21s 103 → 73 мс на тик (−28%); вместе с мелкими кусками проходов (PASS_CHUNK) и поиска пар
 * (ParallelCandidates) — 102–110 → 61–65 мс (−38%), ожидание 58% → 23%. ПК и S24 Ultra (22 тысячи клеток, блоков на
 * стадию и так около 20) от размера блока не меняются. Мельче нельзя: у тел игроков связь соединяет частицы не дальше
 * 183 номеров, а событие разрыва достаёт на две связи; при блоке в 250 самое большое тело (10 498 клеток) не проходит
 * проверку computeSerialBlocks и уходит в один поток. Швов при 500 — 5.3% связей и 8.1% треугольников (при 1000 —
 * 2.5% и 3.8%); в один поток это не сказалось (ПК: 49.2 → 48.8 мс). Швов больше — и кость у шва теперь проецируется
 * в наборе швов (BoneSplit.placeBoneInBlocks), иначе шов искажал её после проекции.
 */
const val CONSTRAINT_BLOCK_SIZE = 500

/**
 * ТЕЛА ДЛЯ РАЗБИЕНИЯ НА БЛОКИ — связные части запечённого графа по ВСЕМ рёбрам, включая порванные
 * и нерождённые. Разбиение по текущим организмам зависело от истории: мёртвая или нерождённая
 * клетка и оторванный кусок — отдельный организм посреди диапазона тела, и блок резался на
 * каждой такой границе. Замер 09.11, 34 червя (96.8k клеток, 16 подшагов): после уплотнения
 * мира 1401 блок, из них 1256 меньше 100 частиц, соседи через две связи выходили за соседний
 * блок, и весь мир считался в одном потоке — 374–395 мс на тик. По телам: 108 блоков, 156–169 мс.
 */
private fun BodyState.bakedBodies(): IntArray {
    val body = IntArray(n) { -1 }
    val queue = IntArray(n)
    val start = baked.vertStart; val other = baked.vertOther
    var count = 0
    for (s in 0 until n) {
        if (body[s] >= 0) continue
        var head = 0; var tail = 0
        body[s] = count; queue[tail++] = s
        while (head < tail) {
            val v = queue[head++]
            for (k in start[v] until start[v + 1]) {
                val u = other[k]
                if (body[u] < 0) { body[u] = count; queue[tail++] = u }
            }
        }
        count++
    }
    return body
}

/** Части полной сборки блоков для разбора времени (BodyState.dbgBlockBuildNs, EventCostBench; 29.11.2026). */
val DBG_BLOCK_BUILD_PARTS = arrayOf("куски тел и разбиение", "очистка", "связи и пределы", "площади", "раскладка",
    "кости", "изгибы, створки, контур", "один поток")

internal fun BodyState.initializeConstraintBlocks() {
    var lapT = System.nanoTime()
    fun lap(k: Int) { val now = System.nanoTime(); dbgBlockBuildNs[k] = now - lapT; lapT = now }
    if (wallHits.capacity != rigidBones.size) wallHits = BoneWallHits(rigidBones.size)
    // Ёмкость наборов — по числу связей и треугольников описания (до 29.11 это и были длины conA и triA; теперь списки —
    // с запасом, Capacity.kt, и сборка по ёмкости выделяла бы лишнее на весь мир). Номера связей меньше числа связей
    // описания, места треугольников — по номеру треугольника описания; дописывание растит наборы само (growItems).
    val layout = constraintBlocks ?: ConstraintBlocks(n, bakedBodies(), CONSTRAINT_BLOCK_SIZE,
        maxOf(conCount, body.linkCount), maxOf(triCount, body.triCount), rigidBones.size).also { constraintBlocks = it }
    lap(0)
    layout.links.clear(); layout.limits.clear(); layout.areas.clear(); layout.bones.clear()
    layout.bends.clear(); layout.flaps.clear(); layout.edges.clear(); layout.triangleSlot.fill(-1)
    lap(1)
    for (c in 0 until conCount) {
        layout.links.add(c, layout.blockOf(conA[c], conB[c]))
        if (conBoundary[c] && !conDead[c]) layout.addLimit(c, conA[c], conB[c])
    }
    lap(2)
    for (t in 0 until triCount) {
        layout.areas.add(t, layout.blockOf(triA[t], triB[t], triC[t]))
        layout.triangleSlot[triId[t]] = t
    }
    lap(3)
    // Список у порога наполнит первый же ранний проход пределов: сюда addLimit сложил весь контур.
    layout.nearCount.fill(0)
    // Связи блока — в порядке номеров, а не по плану DistanceSweepOrder: план переставляет только операции над
    // непересекающимися частицами, итог побитово тот же (PERFHASH совпал), а данные связей (conRest, conA, conB,
    // conCellScale, conSoftness) читаются подряд. По плану номера в обходе скакали с шагом ~43: 65% обращений в
    // новую кэш-линию против ~12% подряд. Замер 10.11, 34 червя, 3 пары по 600 тиков: проход блоков
    // 16.66/16.20/16.41 → 15.54/15.46/15.44 мс. Независимые цепочки арифметики плана стоили меньше, чем промахи.
    layout.links.finishBuild(); layout.areas.finishBuild(); layout.buildDispatchOrder()
    // Порядок по цветам (закон с 27.11, ColorOrder.kt): место под раскраску; сами цвета — при первом обходе набора.
    if (colorOrderOn) layout.enableColors(n)
    lap(4)
    // Пустые кости (BoneSplit.kt) в блоки не попадают.
    for (b in rigidBones.indices) placeBoneInBlocks(b, layout)
    lap(5)
    for (c in 0 until bendCount) layout.bends.add(c, layout.blockOf(bendA[c], bendB[c]))
    layout.awake.fill(0)
    for (i in 0 until n) if (!sleep.isAsleep(organismOf[i])) layout.awake[layout.particleBlock[i]]++
    // Створка — в блок всех трёх клеток: ядро читает и вершину (VertexPairs.vertexInBlock, находка 30).
    for (c in 0 until flapCount) layout.flaps.add(c, layout.blockOf(flapA[c], flapB[c], flapV[c]))
    localBoundary.bend.blockLayout = layout; localBoundary.bend.blockIndex = layout.bends
    localBoundary.flap.blockLayout = layout; localBoundary.flap.blockIndex = layout.flaps
    for (k in 0 until localBoundary.count) layout.edges.add(k, localBoundary.blockOfSlot(k, layout))
    localBoundary.blockLayout = layout; localBoundary.blockIndex = layout.edges
    lap(6)
    computeSerialBlocks(layout)
    lap(7)
    // Черновики воркеров по размерам этой топологии: после сброса собрать заново.
    parallelPhysicsState = null
}

/**
 * ДОПИСАТЬ ТЕЛО В БЛОКИ (задача «без пересборок мира», 28.11.2026): то же, что initializeConstraintBlocks на мире с
 * дописанным телом, но по самому телу. Тело — частицы [n0, n), связи [con0, conCount), треугольники [tri0, triCount),
 * кости [bones0, …), изгибы [bend0, …), створки [flap0, …), места контура [edge0, …): все его записи — в новых блоках и
 * наборах швов, прежние наборы не меняются. Отличие полной сборки, которое приходится повторить: она кладёт списки
 * всех наборов по возрастанию номеров, а по ходу тика края контура, изгибы и кости дописываются в хвост, — такие
 * наборы выравниваются (BlockIndex.sortUnsorted). Раскраска прежних наборов остаётся: она зависит только от состава
 * набора, а он тот же (полная сборка красила их заново — «связи +17 мс» на S24 на шаге после нового тела).
 *
 * С нового закона (29.11.2026) — всегда, и при погибших с прошлой упаковки: в блоках их нет (вынимаются при гибели),
 * а полная сборка, что прежде шла в этом случае, клала их записи снова ради прежней раскладки.
 */
internal fun BodyState.appendConstraintBlocks(n0: Int, con0: Int, tri0: Int, bones0: Int, bend0: Int, flap0: Int, edge0: Int) {
    val layout = constraintBlocks!!
    if (wallHits.capacity != rigidBones.size) wallHits = BoneWallHits(rigidBones.size)
    // Куски (bakedBodies) дописанных частиц: обход запечённого графа внутри тела, номера после прежних.
    val count = n - n0
    val label = IntArray(count) { -1 }
    val queue = IntArray(count)
    val start = baked.vertStart; val other = baked.vertOther
    var next = layout.bodyLabels
    for (s in n0 until n) {
        if (label[s - n0] >= 0) continue
        var head = 0; var tail = 0
        label[s - n0] = next; queue[tail++] = s
        while (head < tail) {
            val v = queue[head++]
            for (k in start[v] until start[v + 1]) {
                val u = other[k]
                if (label[u - n0] < 0) { label[u - n0] = next; queue[tail++] = u }
            }
        }
        next++
    }
    appendSubLap(19)
    val oldBlocks = layout.appendParticles(n0, n, label, next)
    val seamFrom = layout.appendedSeamFrom
    val firstNewRunBlock = oldBlocks
    layout.links.growItems(conA.size); layout.areas.growItems(triA.size)
    layout.growTriangleSlots(triA.size)
    appendSubLap(20)
    for (c in con0 until conCount) {
        layout.links.add(c, layout.blockOf(conA[c], conB[c]))
        if (conBoundary[c] && !conDead[c]) layout.addLimit(c, conA[c], conB[c])
    }
    for (t in tri0 until triCount) {
        layout.areas.add(t, layout.blockOf(triA[t], triB[t], triC[t]))
        layout.triangleSlot[triId[t]] = t
    }
    appendSubLap(21)
    layout.links.appendSegments(con0, conCount, oldBlocks, layout.blockCount, seamFrom, layout.buckets)
    layout.areas.appendSegments(tri0, triCount, oldBlocks, layout.blockCount, seamFrom, layout.buckets)
    // Списки у порога новых наборов пусты, как после сборки (addLimit складывает туда новые края).
    for (b in oldBlocks until layout.blockCount) layout.clearNear(b)
    for (b in seamFrom until layout.buckets) layout.clearNear(b)
    appendSubLap(22)
    for (b in bones0 until rigidBones.size) placeBoneInBlocks(b, layout)
    for (c in bend0 until bendCount) layout.bends.add(c, layout.blockOf(bendA[c], bendB[c]))
    for (c in flap0 until flapCount) layout.flaps.add(c, layout.blockOf(flapA[c], flapB[c], flapV[c]))
    for (k in edge0 until localBoundary.count) layout.edges.add(k, localBoundary.blockOfSlot(k, layout))
    localBoundary.bend.blockLayout = layout; localBoundary.bend.blockIndex = layout.bends
    localBoundary.flap.blockLayout = layout; localBoundary.flap.blockIndex = layout.flaps
    localBoundary.blockLayout = layout; localBoundary.blockIndex = layout.edges
    appendSubLap(23)
    // Списки прежних наборов, куда по ходу дописывали не по порядку, — по возрастанию, как кладёт их полная сборка.
    layout.limits.sortUnsorted(); layout.bones.sortUnsorted(); layout.bends.sortUnsorted()
    layout.flaps.sortUnsorted(); layout.edges.sortUnsorted()
    appendSubLap(24)
    for (i in n0 until n) if (!sleep.isAsleep(organismOf[i])) layout.awake[layout.particleBlock[i]]++
    computeSerialBlocksFrom(layout, firstNewRunBlock, n0)
    appendSubLap(25)
    layout.buildDispatchOrder()
    appendSubLap(26)
    // Порядок по цветам включили после сборки — место под раскраску заводится, как при сборке (красится лениво).
    if (colorOrderOn) { if (layout.colorMask.isEmpty() || !layout.links.colorsOn || !layout.areas.colorsOn) layout.enableColors(n) else layout.growColorMask(n) }
    appendSubLap(27)
}

/** Внутренние ограничения блока подряд; швы исполняются один раз после обеих
 * чётностей. Контакты остаются общим барьером: их перенос внутрь каждого блока
 * потребовал бы отдельного распределения межблочных контактов и костей.
 * Сейчас обход последовательный: общие очереди пределов/разрушения, обновление
 * топологии и счётчики ещё не имеют отдельных владельцев для разных воркеров.
 */
/**
 * [integrate] — интегрировать частицы блока прямо перед его ограничениями, а не
 * отдельным проходом по всему миру до обхода. Частицы блока тогда уже в кэше, когда
 * до них доходят связи и площади. Результат побитово прежний: интегрирование
 * считается для каждой частицы отдельно, ограничения блока трогают только его
 * частицы, а шов решается после обеих чётностей, когда проинтегрированы все.
 * Пропущенный спящий блок интегрировать незачем: у его частиц prevX и так равен px.
 */
internal fun BodyState.solveBlockedIteration(h: Float, integrate: Boolean = false) {
    val layout = constraintBlocks!!
    val w = activeWorkers
    if (w != null && parallelBlocksAllowed(w, layout)) {
        // Блоки одной чётности — по воркерам; швы и доработка событий — здесь. См. ParallelBlocks.
        tick0(); parallelPhysics(w).solveBlocks(h, integrate, layout); tick1(0)
    } else {
        // Разбор (dbgLinksNs[4]): воркеры есть, а обход в одном потоке — запечённая топология с грязными записями.
        val t0 = if (dbgTimeOn && w != null && w.count > 1) System.nanoTime() else 0L
        for (parity in 0..1) {
            // Спящий блок: все частицы заморожены сном, двигать нечего (см. BodySleep). У острова — только его блоки.
            layout.forActiveBlocks(parity) { block -> solveBlockSerial(h, block, layout, integrate) }
        }
        if (t0 != 0L) { dbgLinksNs[4] += System.nanoTime() - t0; dbgLinksCount[3]++ }
    }
    if (w != null && parallelBlocksAllowed(w, layout) && layout.buckets - layout.seam > 1) {
        tick0(); parallelPhysics(w).solveSeams(h, layout); tick1(0)
    } else layout.forActive(layout.seam, layout.buckets) { bucket -> solveConstraintBlock(h, bucket, layout) }
    // Шов или кость через границу блока могли растянуть уже обработанный контур.
    // Закрываем его до контактов; это дополнительный проход, его цена входит в A/B.
    if (layout.hasSeams()) { tick0(); solveLinkMaxLength(); tick1(2); refreshSurface() }
}

/** Блок целиком в вызывающем потоке: обычный обход и тела из ConstraintBlocks.serialBlock. */
internal fun BodyState.solveBlockSerial(h: Float, block: Int, layout: ConstraintBlocks, integrate: Boolean) {
    if (integrate) {
        tick0(); integrateRange(layout.firstParticle[block], layout.firstParticle[block + 1], h); tick1(15)
    }
    solveConstraintBlock(h, block, layout)
}

private fun BodyState.solveConstraintBlock(h: Float, block: Int, layout: ConstraintBlocks) =
    solveConstraintBlockFrom(h, block, layout, BLOCK_STAGE_START, 0)

/** Стадии блока, с которых можно продолжить: остановка параллельного прохода — только в пределах. */
internal const val BLOCK_STAGE_START = 0
internal const val BLOCK_STAGE_LIMITS_EARLY = 1
internal const val BLOCK_STAGE_LIMITS_LATE = 2

/**
 * Ограничения блока подряд, начиная со стадии [stage] и записи [cursor] её очереди
 * пределов. С середины начинает только доработка блока, который параллельный проход
 * остановил перед событием топологии (ParallelBlocks): всё до этой точки уже
 * посчитано воркером той же арифметикой.
 */
internal fun BodyState.solveConstraintBlockFrom(h: Float, block: Int, layout: ConstraintBlocks,
                                                stage: Int, cursor: Int) {
    if (stage == BLOCK_STAGE_START) {
        tick0(); dbgMark(); solveBlockLinks(h, block, layout); dbgMeasure(0, h); tick1(0)
        tick0(); dbgMark(); solveBlockFlaps(h, block, layout); dbgMeasure(9, h); tick1(1)
    }
    if (stage <= BLOCK_STAGE_LIMITS_EARLY) {
        val from = if (stage == BLOCK_STAGE_LIMITS_EARLY) cursor else 0
        if (MAXLEN_EARLY) { tick0(); dbgMark(); solveBlockLimits(block, layout, from); dbgMeasure(4, h); tick1(2); refreshSurface() }
        if (slowConstraintsNow) {
            if (areasOn) { tick0(); dbgMark(); solveBlockAreas(h * SLOW_CONSTRAINT_PERIOD, block, layout); dbgMeasure(1, h); tick1(3) }
            tick0(); dbgMark(); solveBlockBend(h * SLOW_CONSTRAINT_PERIOD, block, layout); dbgMeasure(2, h); tick1(4)
        }
        tick0(); dbgMark()
        if (bonesRigid) {
            var b = layout.bones.head[block]
            while (b >= 0) {
                // Кость держит позу по matchWeight, а не по invMass: спящую надо пропустить явно.
                if (!sleep.isAsleep(organismOf[rigidBones[b][0]])) projectBone(b)
                b = layout.bones.next[b]
            }
        }
        dbgMeasure(3, h); tick1(5)
    }
    val from = if (stage == BLOCK_STAGE_LIMITS_LATE) cursor else 0
    // После раннего прохода — только по связям у порога, которые он собрал. См. ConstraintBlocks.nearItems.
    // Разбору крайних значений нужен весь контур; воркеров при нём нет (parallelBlocksAllowed).
    tick0(); dbgMark()
    if (MAXLEN_EARLY && !(DEBUG_CHECKS && dbgLinkExtremaOn)) solveBlockNearLimits(block, layout, from)
    else solveBlockLimits(block, layout, from)
    dbgMeasure(4, h); tick1(2); refreshSurface()
}

internal fun BodyState.solveBlockLinks(h: Float, block: Int, layout: ConstraintBlocks) {
    // Мышц-кластеров нет (игра: мышца — множитель клетки): без чтения conMuscle. См. solveBlockLinksCells.
    if (cellScalesOn && muscleScaleOf.isEmpty()) { solveBlockLinksCells(h, block, layout); return }
    val alpha = environment.softCompliance / (h * h)
    val px = px; val py = py; val mass = invMass
    val a = conA; val b = conB; val rest = conRest; val muscles = conMuscle
    val dead = conDead; val scales = muscleScaleOf; val cellScaleAll = conCellScale
    val boundary = conBoundary
    val fiber = if (fibersOn) conFiberC2 else NO_FLOATS; val fiberK = fiberThicken // волокно мышцы (MuscleFiber.kt)
    val list = layout.links
    // Порядок по цветам (закон с 27.11, ColorOrder.kt): тот же сегмент набора, номера — из раскраски.
    val colored = colorOrderOn
    val items = if (colored) coloredLinks(layout, block) else list.items
    val from = list.start[block]; val to = from + if (colored) list.colorCount[block] else list.count[block]
    // Длины — до цикла, а выбор ядра (мягкость, множители клеток) — снаружи цикла, отдельным циклом на каждый
    // случай: проверка массива на null внутри цикла возвращает чтение его длины в цикл. См. lengthsBeforeLoop.
    lengthsBeforeLoop(px.size or py.size or mass.size or a.size or b.size or rest.size or muscles.size or dead.size or
        scales.size or cellScaleAll.size or boundary.size or fiber.size or items.size)
    if (softnessOn) {
        val soft = conSoftness
        lengthsBeforeLoop(soft.size)
        if (sweepBackwards) {
            for (slot in to - 1 downTo from) {
                val c = items[slot]
                if (c < 0) continue
                solveDistanceConstraintSoft(c, c, px, py, mass, a, b, rest, muscles, dead, scales, cellScaleAll, soft, boundary, alpha, fiber, fiberK)
            }
        } else {
            for (slot in from until to) {
                val c = items[slot]
                if (c < 0) continue
                solveDistanceConstraintSoft(c, c, px, py, mass, a, b, rest, muscles, dead, scales, cellScaleAll, soft, boundary, alpha, fiber, fiberK)
            }
        }
    } else if (!cellScalesOn) {
        if (sweepBackwards) {
            for (slot in to - 1 downTo from) {
                val c = items[slot]
                if (c < 0) continue
                solveDistanceConstraint(c, c, px, py, mass, a, b, rest, muscles, dead, scales, alpha)
            }
        } else {
            for (slot in from until to) {
                val c = items[slot]
                if (c < 0) continue
                solveDistanceConstraint(c, c, px, py, mass, a, b, rest, muscles, dead, scales, alpha)
            }
        }
    } else if (sweepBackwards) {
        for (slot in to - 1 downTo from) {
            val c = items[slot]
            if (c < 0) continue
            solveDistanceConstraintScaled(c, c, px, py, mass, a, b, rest, muscles, dead, scales, cellScaleAll, boundary, alpha, fiber, fiberK)
        }
    } else {
        for (slot in from until to) {
            val c = items[slot]
            if (c < 0) continue
            solveDistanceConstraintScaled(c, c, px, py, mass, a, b, rest, muscles, dead, scales, cellScaleAll, boundary, alpha, fiber, fiberK)
        }
    }
}

/**
 * Связи блока без мышц-кластеров: muscleScaleOf пуст, значит у каждой связи conMuscle < 0, и ядро его
 * не читает. Те же биты: множитель мышцы при m < 0 равен 1.0, а 1.0 · cs — ровно cs. На связь потоком
 * читается на 4 байта меньше (было 29: conDead, conA, conB, conMuscle, conRest, conCellScale, conSoftness).
 */
private fun BodyState.solveBlockLinksCells(h: Float, block: Int, layout: ConstraintBlocks) {
    val alpha = environment.softCompliance / (h * h)
    val px = px; val py = py; val mass = invMass
    val a = conA; val b = conB; val rest = conRest; val dead = conDead; val cs = conCellScale
    val boundary = conBoundary
    val fiber = if (fibersOn) conFiberC2 else NO_FLOATS; val fiberK = fiberThicken // волокно мышцы (MuscleFiber.kt)
    val list = layout.links
    // Порядок по цветам (закон с 27.11, ColorOrder.kt): тот же сегмент набора, номера — из раскраски.
    val colored = colorOrderOn
    val items = if (colored) coloredLinks(layout, block) else list.items
    val from = list.start[block]; val to = from + if (colored) list.colorCount[block] else list.count[block]
    // Длины — до цикла, мягкость — отдельным циклом, а не проверкой на null в цикле: см. lengthsBeforeLoop.
    lengthsBeforeLoop(px.size or py.size or mass.size or a.size or b.size or rest.size or dead.size or cs.size or
        boundary.size or fiber.size or items.size)
    if (softnessOn) {
        val soft = conSoftness
        lengthsBeforeLoop(soft.size)
        if (sweepBackwards) {
            for (slot in to - 1 downTo from) {
                val c = items[slot]
                if (c < 0) continue
                solveDistanceConstraintSoftCells(c, px, py, mass, a, b, rest, dead, cs, soft, boundary, alpha, fiber, fiberK)
            }
        } else {
            for (slot in from until to) {
                val c = items[slot]
                if (c < 0) continue
                solveDistanceConstraintSoftCells(c, px, py, mass, a, b, rest, dead, cs, soft, boundary, alpha, fiber, fiberK)
            }
        }
    } else if (sweepBackwards) {
        for (slot in to - 1 downTo from) {
            val c = items[slot]
            if (c < 0) continue
            solveDistanceConstraintCells(c, px, py, mass, a, b, rest, dead, cs, boundary, alpha, fiber, fiberK)
        }
    } else {
        for (slot in from until to) {
            val c = items[slot]
            if (c < 0) continue
            solveDistanceConstraintCells(c, px, py, mass, a, b, rest, dead, cs, boundary, alpha, fiber, fiberK)
        }
    }
}
