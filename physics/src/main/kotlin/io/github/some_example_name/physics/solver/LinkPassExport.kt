package io.github.some_example_name.physics

/**
 * ПРОХОД СВЯЗЕЙ БЛОКОВ ДЛЯ ОПЫТА С GPU (26.11.2026, модуль :physics-cuda, docs/CUDA_PORT.md, этап 1).
 *
 * Выгрузка всего, что читает ядро связей блока (solveBlockLinks), и тот же проход в Kotlin — эталон для побитовой
 * сверки. Закон и биты не трогает: только читает состояние и зовёт обычное ядро блока. Игра этим не пользуется.
 *
 * ГРУППЫ — УРОВНИ ЗАВИСИМОСТЕЙ. Внутри блока связи обходятся по номерам, а обход Гаусса—Зейделя зависит только от
 * взаимного порядка связей с общей частицей. Уровень связи — на единицу больше наибольшего уровня прежних связей блока с её
 * частицами; группа — все связи одного уровня. Связи одного уровня частиц не делят (иначе уровень второй был бы больше), а
 * каждая связь с общей частицей стоит в прежнем порядке — и вперёд, и назад. Поэтому группу можно решать одновременно, а
 * группы — по возрастанию уровня (назад — по убыванию), и биты те же, что у обхода по одной.
 *
 * Сначала (26.11) группы были «подряд идущие связи без общих частиц»: мир тел до 1000 клеток (20.5 тыс. частиц) — 4.0
 * связи на группу, 105 групп на блок, то есть почти вся карта стояла. Номера связей переставлены «волнами»
 * (WaveOrder.kt) участками по 1024 связи — этого хватает процессору (ему нужны 4–8 независимых связей подряд), но не карте.
 * Уровни снимают и границы участков волн, и требование «подряд».
 *
 * Порванная связь (conDead) в уровнях участвует, хотя ядро её пропускает, как и Kotlin: уровни от этого только выше (верно
 * в любую сторону), а за проход связей разрывов не бывает. Пустые места списка (-1) выкинуты.
 *
 * Группы — производное раскладки: годны, пока не переупакован список связей блока (DenseBlockIndex.packDirty после
 * разрывов). Для опыта этого хватает — выгрузка делается на снимке мира; в решателе их пришлось бы пересобирать там же,
 * где пакуется блок.
 */
class LinkPassExport(
    val n: Int,
    /** Податливость связи на подшаг, как её считает solveBlockLinks: softCompliance / h². */
    val alpha: Float,
    /** Вариант ядра, как его выбирает solveBlockLinks: KIND_* ниже. */
    val kind: Int,
    /** Показатель утолщения поперёк волокна (BodyState.fiberThicken); ядро на GPU знает только 0, 0.5 и 1. */
    val fiberK: Float,
    val backwards: Boolean,
    val blockCount: Int,
    /** Частицы блока b — [firstParticle[b], firstParticle[b + 1]). */
    val firstParticle: IntArray,
    /** Связи блока b — linkOf[linkStart[b] until linkStart[b + 1]], по уровням (внутри уровня — в порядке блока). */
    val linkStart: IntArray,
    val linkOf: IntArray,
    /** Группы блока b — с номерами [blockGroup[b], blockGroup[b + 1]); группа g — linkOf[groupStart[g] until groupStart[g + 1]]. */
    val blockGroup: IntArray,
    val groupStart: IntArray,
    // Состояние — копии на момент выгрузки (связи — первые conCount).
    val px: FloatArray, val py: FloatArray, val invMass: FloatArray,
    val conA: IntArray, val conB: IntArray, val conRest: FloatArray, val conMuscle: IntArray,
    val conDead: ByteArray, val conBoundary: ByteArray,
    val conCellScale: FloatArray, val conSoftness: FloatArray,
    /** cos² связи к волокну (conFiberC2) — пустой, если волокон нет (fibersOn = false), как NO_FLOATS у ядра. */
    val conFiberC2: FloatArray,
    val muscleScaleOf: FloatArray,
) {
    val groupCount: Int get() = groupStart.size - 1

    companion object {
        const val KIND_PLAIN = 0       // solveDistanceConstraint
        const val KIND_SCALED = 1      // solveDistanceConstraintScaled
        const val KIND_SOFT = 2        // solveDistanceConstraintSoft
        const val KIND_CELLS = 3       // solveDistanceConstraintCells
        const val KIND_SOFT_CELLS = 4  // solveDistanceConstraintSoftCells

        /** Константы закона связи — те же значения, что видит ядро Kotlin (const val сворачиваются компилятором). */
        const val MUSCLE_MAX_PULL_VALUE = MUSCLE_MAX_PULL
        const val LINK_MAX_STRETCH_VALUE = LINK_MAX_STRETCH
        const val RELAXED_STRETCH_DELTA = RELAXED_MAX_STRETCH - LINK_MAX_STRETCH
    }
}

/** Выгрузка прохода связей блоков на шаге [h] (см. LinkPassExport). */
fun BodyState.exportLinkPass(h: Float): LinkPassExport {
    val layout = constraintBlocks ?: error("нет раскладки блоков: мир ещё не собран")
    val blocks = layout.blockCount
    val list = layout.links
    val items = list.items
    var capacity = 0
    for (b in 0 until blocks) capacity += list.count[b]
    val linkOf = IntArray(capacity)
    val linkStart = IntArray(blocks + 1)
    val blockGroup = IntArray(blocks + 1)
    var groupStart = IntArray(maxOf(16, capacity / 8 + 2))
    // Уровень последней связи на частице; у частиц блока сбрасывается в начале блока (частицы блоков не общие).
    val lastLevel = IntArray(n)
    val levelOf = IntArray(capacity); val linkAt = IntArray(capacity)
    var levelCount = IntArray(64)
    var w = 0; var g = 0
    for (b in 0 until blocks) {
        linkStart[b] = w; blockGroup[b] = g
        java.util.Arrays.fill(lastLevel, layout.firstParticle[b], layout.firstParticle[b + 1], -1)
        // Порядок — тот, которым связи решает решатель: при опыте COLOR_ORDER — по цветам (ColorOrder.kt), и тогда
        // уровней ровно столько, сколько цветов.
        val order = if (colorOrderOn) coloredLinks(layout, b) else items
        val from = list.start[b]; val to = from + if (colorOrderOn) list.colorCount[b] else list.count[b]
        var m = 0; var levels = 0
        for (slot in from until to) {
            val c = order[slot]
            if (c < 0) continue
            val i = conA[c]; val j = conB[c]
            val level = maxOf(lastLevel[i], lastLevel[j]) + 1
            lastLevel[i] = level; lastLevel[j] = level
            linkAt[m] = c; levelOf[m] = level; m++
            if (level + 1 > levels) levels = level + 1
        }
        // Устойчивая сортировка подсчётом: по уровню, внутри уровня — порядок блока.
        if (levelCount.size < levels + 1) levelCount = IntArray(levels + 1)
        java.util.Arrays.fill(levelCount, 0, levels + 1, 0)
        for (k in 0 until m) levelCount[levelOf[k] + 1]++
        for (l in 0 until levels) levelCount[l + 1] += levelCount[l]
        if (g + levels + 1 > groupStart.size) groupStart = groupStart.copyOf(maxOf(groupStart.size * 2, g + levels + 1))
        for (l in 0 until levels) groupStart[g + l] = w + levelCount[l]
        for (k in 0 until m) linkOf[w + levelCount[levelOf[k]]++] = linkAt[k]
        w += m; g += levels
    }
    linkStart[blocks] = w; blockGroup[blocks] = g
    if (g + 1 > groupStart.size) groupStart = groupStart.copyOf(g + 1)
    groupStart[g] = w
    // Вариант ядра — тот же выбор, что в solveBlockLinks.
    val kind = when {
        cellScalesOn && muscleScaleOf.isEmpty() -> if (softnessOn) LinkPassExport.KIND_SOFT_CELLS else LinkPassExport.KIND_CELLS
        softnessOn -> LinkPassExport.KIND_SOFT
        !cellScalesOn -> LinkPassExport.KIND_PLAIN
        else -> LinkPassExport.KIND_SCALED
    }
    val m = conCount
    return LinkPassExport(
        n = n, alpha = environment.softCompliance / (h * h), kind = kind, fiberK = fiberThicken,
        backwards = sweepBackwards, blockCount = blocks,
        firstParticle = layout.firstParticle.copyOf(), linkStart = linkStart, linkOf = linkOf.copyOf(w),
        blockGroup = blockGroup, groupStart = groupStart.copyOf(g + 1),
        px = px.copyOf(n), py = py.copyOf(n), invMass = invMass.copyOf(n),
        conA = conA.copyOf(m), conB = conB.copyOf(m), conRest = conRest.copyOf(m), conMuscle = conMuscle.copyOf(m),
        conDead = ByteArray(m) { if (conDead[it]) 1 else 0 },
        conBoundary = ByteArray(m) { if (it < conBoundary.size && conBoundary[it]) 1 else 0 },
        conCellScale = if (conCellScale.size >= m) conCellScale.copyOf(m) else FloatArray(m) { 1.0f },
        conSoftness = if (conSoftness.size >= m) conSoftness.copyOf(m) else FloatArray(m) { 1.0f },
        conFiberC2 = if (fibersOn) conFiberC2.copyOf(minOf(m, conFiberC2.size)) else FloatArray(0),
        muscleScaleOf = muscleScaleOf.copyOf(),
    )
}

/** Одна связь [c] тем ядром, которое выбрал бы solveBlockLinks (вариант [kind] выгрузки, податливость [alpha]). */
internal fun BodyState.solveLinkOfKind(c: Int, kind: Int, alpha: Float) {
    val fiber = if (fibersOn) conFiberC2 else NO_FLOATS
    when (kind) {
        LinkPassExport.KIND_PLAIN ->
            solveDistanceConstraint(c, c, px, py, invMass, conA, conB, conRest, conMuscle, conDead, muscleScaleOf, alpha)
        LinkPassExport.KIND_SCALED -> solveDistanceConstraintScaled(c, c, px, py, invMass, conA, conB, conRest, conMuscle,
            conDead, muscleScaleOf, conCellScale, conBoundary, alpha, fiber, fiberThicken)
        LinkPassExport.KIND_SOFT -> solveDistanceConstraintSoft(c, c, px, py, invMass, conA, conB, conRest, conMuscle,
            conDead, muscleScaleOf, conCellScale, conSoftness, conBoundary, alpha, fiber, fiberThicken)
        LinkPassExport.KIND_CELLS -> solveDistanceConstraintCells(c, px, py, invMass, conA, conB, conRest, conDead,
            conCellScale, conBoundary, alpha, fiber, fiberThicken)
        else -> solveDistanceConstraintSoftCells(c, px, py, invMass, conA, conB, conRest, conDead, conCellScale, conSoftness,
            conBoundary, alpha, fiber, fiberThicken)
    }
}

/**
 * Проход связей в порядке карты: блоки, в блоке — группы (уровни) по возрастанию или по убыванию, внутри группы — задом
 * наперёд (порядок там не должен ничего значить). Эталон того, что считает ядро block_links, на процессоре: побитово
 * обязан совпасть с linkPassCpu (LinkPassExportTest). Открыт для :physics-cuda: там же он эталон опыта с другими группами
 * (порядок по цветам, ColorOrder.kt), у которого битов решателя нет.
 */
fun BodyState.linkPassByGroups(e: LinkPassExport, backwards: Boolean) {
    for (b in 0 until e.blockCount) {
        val g0 = e.blockGroup[b]; val groups = e.blockGroup[b + 1] - g0
        for (s in 0 until groups) {
            val g = if (backwards) g0 + groups - 1 - s else g0 + s
            for (x in e.groupStart[g + 1] - 1 downTo e.groupStart[g]) solveLinkOfKind(e.linkOf[x], e.kind, e.alpha)
        }
    }
}

/**
 * Тот же проход в порядке групп выгрузки [e], но циклом решателя: массивы в локальных, длины до цикла, ядро — inline.
 * Связи блока идут подряд по e.linkOf (назад — задом наперёд); внутри группы порядок ничего не значит, поэтому биты те же,
 * что у linkPassByGroups, а с группами-уровнями — те же, что у linkPassCpu (LinkPassExportTest). Нужен, чтобы мерить
 * цену другого порядка на процессоре (порядок по цветам, :physics-cuda ColorOrder.kt). Блоки [from, to) — по воркерам.
 * Варианты — обычная связь и связи клеток, как у ручных ядер карты.
 */
fun BodyState.linkPassInOrder(e: LinkPassExport, backwards: Boolean, from: Int = 0, to: Int = Int.MAX_VALUE) {
    val last = minOf(to, e.blockCount)
    when (e.kind) {
        LinkPassExport.KIND_PLAIN -> linkPassInOrderPlain(e, backwards, from, last)
        LinkPassExport.KIND_CELLS, LinkPassExport.KIND_SOFT_CELLS -> linkPassInOrderCells(e, backwards, from, last)
        else -> error("проход в порядке выгрузки — только обычная связь и связи клеток, а вариант ${e.kind}")
    }
}

/** Связи блоков [from, last) по e.linkOf подряд (назад — задом наперёд). inline: лямбда встраивается, без объекта. */
private inline fun forLinksInOrder(e: LinkPassExport, backwards: Boolean, from: Int, last: Int, solve: (Int) -> Unit) {
    val order = e.linkOf; val start = e.linkStart
    for (blk in from until last) {
        val lo = start[blk]; val hi = start[blk + 1]
        if (backwards) { var x = hi - 1; while (x >= lo) { solve(order[x]); x-- } }
        else { var x = lo; while (x < hi) { solve(order[x]); x++ } }
    }
}

private fun BodyState.linkPassInOrderPlain(e: LinkPassExport, backwards: Boolean, from: Int, last: Int) {
    val px = px; val py = py; val mass = invMass; val a = conA; val b = conB; val rest = conRest
    val muscle = conMuscle; val dead = conDead; val ms = muscleScaleOf; val alpha = e.alpha
    lengthsBeforeLoop(px.size or py.size or mass.size or a.size or b.size or rest.size or muscle.size or dead.size or
        ms.size or e.linkOf.size)
    forLinksInOrder(e, backwards, from, last) { c ->
        solveDistanceConstraint(c, c, px, py, mass, a, b, rest, muscle, dead, ms, alpha)
    }
}

private fun BodyState.linkPassInOrderCells(e: LinkPassExport, backwards: Boolean, from: Int, last: Int) {
    val px = px; val py = py; val mass = invMass; val a = conA; val b = conB; val rest = conRest; val dead = conDead
    val cs = conCellScale; val boundary = conBoundary; val alpha = e.alpha
    val fiber = if (fibersOn) conFiberC2 else NO_FLOATS; val fiberK = fiberThicken
    lengthsBeforeLoop(px.size or py.size or mass.size or a.size or b.size or rest.size or dead.size or cs.size or
        boundary.size or fiber.size or e.linkOf.size)
    if (e.kind == LinkPassExport.KIND_SOFT_CELLS) {
        val soft = conSoftness
        lengthsBeforeLoop(soft.size)
        forLinksInOrder(e, backwards, from, last) { c ->
            solveDistanceConstraintSoftCells(c, px, py, mass, a, b, rest, dead, cs, soft, boundary, alpha, fiber, fiberK)
        }
    } else {
        forLinksInOrder(e, backwards, from, last) { c ->
            solveDistanceConstraintCells(c, px, py, mass, a, b, rest, dead, cs, boundary, alpha, fiber, fiberK)
        }
    }
}

/** Глубина стадии блока (для опыта с GPU): уровни в порядке решателя и цвета жадной раскраски, по блокам с работой. */
class StageDepth(val name: String, val items: Int, val blocks: Int, val levelsAvg: Double, val levelsMax: Int,
                 val colorsAvg: Double, val colorsMax: Int)

/**
 * Глубина зависимостей стадий блока, кроме связей (у них — exportLinkPass): площади, изгибы, створки, кости. Ограничение
 * зависит от прежних ограничений блока, у которых есть общая частица: уровень — на единицу больше их наибольшего;
 * цвет — наименьший, которого ещё нет ни у одной его частицы (больше 64 цветов — считается 64). Только читает мир.
 */
fun BodyState.stageDepths(): List<StageDepth> {
    val layout = constraintBlocks ?: return emptyList()
    val last = IntArray(n) { -1 }
    val used = LongArray(n)
    var biggestBone = 3
    for (bone in rigidBones) biggestBone = maxOf(biggestBone, bone.size)
    val parts = IntArray(biggestBone)
    val out = ArrayList<StageDepth>()
    fun stage(name: String, ids: (Int) -> IntArray, idCount: (Int) -> Int, particles: (Int, IntArray) -> Int) {
        var items = 0; var blocks = 0; var levelSum = 0L; var levelMax = 0; var colorSum = 0L; var colorMax = 0
        for (b in 0 until layout.blockCount) {
            val list = ids(b); val m = idCount(b)
            var levels = 0; var colors = 0; var any = false
            for (k in 0 until m) {
                val id = list[k]
                if (id < 0) continue
                val p = particles(id, parts)
                var level = 0; var mask = 0L
                for (q in 0 until p) { level = maxOf(level, last[parts[q]] + 1); mask = mask or used[parts[q]] }
                val bit = if (mask.inv() == 0L) Long.MIN_VALUE else mask.inv() and -mask.inv()
                for (q in 0 until p) { last[parts[q]] = level; used[parts[q]] = used[parts[q]] or bit }
                levels = maxOf(levels, level + 1); colors = maxOf(colors, java.lang.Long.numberOfTrailingZeros(bit) + 1)
                items++; any = true
            }
            if (any) { blocks++; levelSum += levels; levelMax = maxOf(levelMax, levels); colorSum += colors; colorMax = maxOf(colorMax, colors) }
        }
        out += StageDepth(name, items, blocks, levelSum.toDouble() / maxOf(1, blocks), levelMax,
            colorSum.toDouble() / maxOf(1, blocks), colorMax)
        last.fill(-1); used.fill(0L)
    }
    val areas = layout.areas
    stage("площади", { b -> IntArray(areas.count[b]) { areas.items[areas.start[b] + it] } }, { b -> areas.count[b] }) { t, p ->
        p[0] = triA[t]; p[1] = triB[t]; p[2] = triC[t]; 3
    }
    fun listOf(index: BlockIndex): (Int) -> IntArray = { b -> index.dense(b).copyOf(index.denseCount[b]) }
    stage("изгибы", listOf(layout.bends), { b -> layout.bends.denseCount[b] }) { c, p -> p[0] = bendA[c]; p[1] = bendB[c]; 2 }
    stage("створки", listOf(layout.flaps), { b -> layout.flaps.denseCount[b] }) { c, p ->
        p[0] = flapA[c]; p[1] = flapB[c]; p[2] = flapV[c]; 3
    }
    stage("кости", listOf(layout.bones), { b -> layout.bones.denseCount[b] }) { bone, p ->
        val members = rigidBones[bone]
        members.copyInto(p)
        members.size
    }
    return out
}

/** Блоков в раскладке решателя (0 — мир не собран). */
val BodyState.linkPassBlocks: Int get() = constraintBlocks?.blockCount ?: 0

/**
 * Эталон: проход связей блоков [from, to) на шаге [h] — то же ядро, что у блока в подшаге (solveBlockLinks), без
 * остальных стадий блока. Блоки не делят частиц, поэтому их можно гнать и по воркерам (по блоку на задание).
 */
fun BodyState.linkPassCpu(h: Float, from: Int = 0, to: Int = Int.MAX_VALUE) {
    val layout = constraintBlocks ?: return
    for (b in from until minOf(to, layout.blockCount)) solveBlockLinks(h, b, layout)
}
