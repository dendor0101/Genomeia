package io.github.some_example_name.physics

/**
 * ВЫГРУЗКА ОБХОДА БЛОКОВ ДЛЯ КАРТЫ (этап 2 опыта с CUDA, 27.11.2026, CUDA_PORT.md): всё, что читает обход блоков подшага
 * (solveBlockedIteration с интегрированием и общий предел длины solveLinkMaxLength) — частицы, связи, площади, изгибы,
 * створки, кости, пределы длины — по всем наборам: блокам и наборам швов. И эталоны в Kotlin — те же функции решателя.
 * Биты решателя не меняет: только читает мир. Игра этим не пользуется.
 *
 * ШАГИ СТАДИИ — уровни зависимостей порядка решателя (по цветам — закон; COLOR_ORDER=0 — по списку), как у связей
 * (LinkPassExport.kt): уровень ограничения на единицу больше наибольшего уровня прежних ограничений набора с его
 * частицами. Внутри шага ограничения частиц не делят, и биты те же, что у обхода по одному. У набора швов частицы — из
 * разных блоков тела, поэтому уровни ведутся отметкой набора у частицы, а не сбросом диапазона блока.
 *
 * ПРЕДЕЛЫ ДЛИНЫ — список набора (BlockIndex.dense: тот же порядок, что у очереди раннего прохода и у общего прохода).
 * Событие топологии (разрыв, раздавливание, пометка порванной) карта не исполняет, а отмечает и останавливает набор.
 *
 * Выгрузка — снимок мира: шаги годны, пока не изменился набор (разрыв, упаковка). Для сверки этого хватает.
 */
class StageSteps(val bucketGroup: IntArray, val groupStart: IntArray, val items: IntArray) {
    val groupCount: Int get() = groupStart.size - 1
    /** Самый широкий шаг — по нему карта выбирает число нитей. */
    val widest: Int get() { var w = 0; for (g in 0 until groupCount) w = maxOf(w, groupStart[g + 1] - groupStart[g]); return w }
}

class SubstepExport(
    val n: Int, val blockCount: Int, val seam: Int, val bucketCount: Int,
    /** Частицы блока b — [firstParticle[b], firstParticle[b + 1]); у наборов швов своих частиц нет. */
    val firstParticle: IntArray,
    /** Набор обходится (ConstraintBlocks.active): блок бодрствует; без островов шов — всегда. */
    val active: ByteArray,
    // Частицы.
    val px: FloatArray, val py: FloatArray, val prevX: FloatArray, val prevY: FloatArray, val vx: FloatArray, val vy: FloatArray,
    val invMass: FloatArray, val radius: FloatArray, val inContact: ByteArray, val boneOf: IntArray,
    /** Радиус касания частицы (BoundaryContacts.contactRadiusOf; 0 без касаний) — для разрыва «щель проходима». */
    val contactRadius: FloatArray,
    // Связи (первые conCount).
    val conA: IntArray, val conB: IntArray, val conRest: FloatArray, val conMuscle: IntArray, val conDead: ByteArray,
    val conBoundary: ByteArray, val conCellScale: FloatArray, val conSoftness: FloatArray,
    /** cos² связи к волокну — пустой без волокон (fibersOn = false), как NO_FLOATS у ядра. */
    val conFiberC2: FloatArray,
    val muscleScaleOf: FloatArray, val conGrowTarget: FloatArray, val conTendon: ByteArray,
    val links: StageSteps, val areas: StageSteps, val bends: StageSteps, val flaps: StageSteps,
    // Площади: треугольники по рабочему номеру, живость и волокно — по постоянному.
    val triA: IntArray, val triB: IntArray, val triC: IntArray, val triRest2: FloatArray, val triMuscle: IntArray,
    val triCellScale: FloatArray, val triSoftness: FloatArray, val triAliveById: ByteArray, val triId: IntArray,
    val triFiberById: ByteArray,
    // Изгибы и створки.
    val bendA: IntArray, val bendB: IntArray, val bendRest: FloatArray,
    val flapA: IntArray, val flapB: IntArray, val flapV: IntArray, val flapRest: FloatArray, val contactRamp: FloatArray,
    val bodyX: FloatArray, val bodyY: FloatArray,
    // Кости: у набора b — boneList[boneStart[b] until boneStart[b + 1]] (бодрствующие), у кости — клетки и смещения покоя подряд.
    val boneStart: IntArray, val boneList: IntArray, val memberStart: IntArray, val members: IntArray,
    val boneQx: FloatArray, val boneQy: FloatArray, val matchWeight: FloatArray,
    // Пределы длины: список набора b — limItems[limStart[b] until limStart[b + 1]].
    val limStart: IntArray, val limItems: IntArray,
    // Выбор путей и константы — как их видит решатель на шаге h.
    val linkKind: Int, val cellScalesOn: Boolean, val softnessOn: Boolean, val fibersOn: Boolean, val areasOn: Boolean,
    val bendOn: Boolean, val rampOn: Boolean, val bonesRigid: Boolean, val tearingOn: Boolean,
    val membranePassTear: Boolean, val boundsOn: Boolean, val cancelSpinOn: Boolean, val maxlenEarly: Boolean,
    val h: Float, val linkAlpha: Float, val fiberK: Float, val areaAlpha: Float, val areaAlphaInverted: Float,
    val areaMaxStep: Float, val bendAlpha: Float, val flapAlpha: Float, val boneCap: Float,
    val tear: Float, val tendonTear: Float, val membraneTear: Float, val sealMinR2: Float, val linkStep: Float,
    val minX: Float, val maxX: Float, val minY: Float, val maxY: Float,
) {
    companion object {
        // Константы закона — значения, которые видит решатель (const val сворачиваются компилятором).
        const val AREA_PULL_CAP = 2.0f * MUSCLE_MAX_PULL
        const val MUSCLE_MAX_PULL_VALUE = MUSCLE_MAX_PULL
        const val LINK_MAX_STRETCH_VALUE = LINK_MAX_STRETCH
        const val RELAXED_STRETCH_DELTA = RELAXED_MAX_STRETCH - LINK_MAX_STRETCH
        const val CRUSH_RATIO = LINK_CRUSH_RATIO
        const val NEAR_HI2 = LIMIT_NEAR_HI2
        const val NEAR_LO2 = LIMIT_NEAR_LO2
        const val GRAVITY_VALUE = GRAVITY
        const val GROUND_Y_VALUE = GROUND_Y
        const val GROUND_FRICTION_VALUE = GROUND_FRICTION

        // Стадии набора — как STAGE_* в substep.cu.
        const val STAGE_INTEGRATE = 0
        const val STAGE_LINKS = 1
        const val STAGE_FLAPS = 2
        const val STAGE_LIMITS_EARLY = 3
        const val STAGE_AREAS = 4
        const val STAGE_BENDS = 5
        const val STAGE_BONES = 6
        const val STAGE_LIMITS_LATE = 7
        const val STAGE_LIMITS_GLOBAL = 8
    }
}

/** Выгрузка обхода блоков на шаге [h] (см. SubstepExport). */
fun BodyState.exportSubstep(h: Float): SubstepExport {
    val layout = constraintBlocks ?: error("нет раскладки блоков: мир ещё не собран")
    val buckets = layout.buckets
    val hs = h * SLOW_CONSTRAINT_PERIOD
    val ca = conA; val cb = conB
    val links = stepsOver(layout) { b -> linkOrder(layout, b) }.build { c, out -> out[0] = ca[c]; out[1] = cb[c]; 2 }
    val ta = triA; val tb = triB; val tc = triC
    val areas = stepsOver(layout) { b -> areaOrder(layout, b) }.build { t, out -> out[0] = ta[t]; out[1] = tb[t]; out[2] = tc[t]; 3 }
    val ba = bendA; val bb = bendB
    val bends = stepsOver(layout) { b -> listOrder(layout.bends, b, colorOrderOn) { coloredBends(layout, b) } }
        .build { c, out -> out[0] = ba[c]; out[1] = bb[c]; 2 }
    val fa = flapA; val fb = flapB; val fv = flapV
    val flaps = stepsOver(layout) { b -> listOrder(layout.flaps, b, colorOrderOn) { coloredFlaps(layout, b) } }
        .build { c, out -> out[0] = fa[c]; out[1] = fb[c]; out[2] = fv[c]; 3 }
    // Кости по наборам: бодрствующие, в порядке списка набора (как обходит solveConstraintBlockFrom).
    val boneStart = IntArray(buckets + 1)
    val boneList = ArrayList<Int>()
    for (b in 0 until buckets) {
        boneStart[b] = boneList.size
        if (!bonesRigid) continue
        var bone = layout.bones.head[b]
        while (bone >= 0) {
            if (!sleep.isAsleep(organismOf[rigidBones[bone][0]])) boneList.add(bone)
            bone = layout.bones.next[bone]
        }
    }
    boneStart[buckets] = boneList.size
    val memberStart = IntArray(rigidBones.size + 1)
    for (b in rigidBones.indices) memberStart[b + 1] = memberStart[b] + rigidBones[b].size
    val members = IntArray(memberStart[rigidBones.size]); val qx = FloatArray(members.size); val qy = FloatArray(members.size)
    for (b in rigidBones.indices) {
        rigidBones[b].copyInto(members, memberStart[b]); boneRestQx[b].copyInto(qx, memberStart[b]); boneRestQy[b].copyInto(qy, memberStart[b])
    }
    // Пределы длины по наборам — плотные списки (тот же порядок, что у очереди раннего прохода и у общего прохода).
    val limStart = IntArray(buckets + 1)
    for (b in 0 until buckets) { layout.limits.dense(b); limStart[b + 1] = limStart[b] + layout.limits.denseCount[b] }
    val limItems = IntArray(limStart[buckets])
    for (b in 0 until buckets) layout.limits.dense(b).copyInto(limItems, limStart[b], 0, layout.limits.denseCount[b])
    // Вариант ядра связей — тот же выбор, что в solveBlockLinks.
    val kind = when {
        cellScalesOn && muscleScaleOf.isEmpty() -> if (softnessOn) LinkPassExport.KIND_SOFT_CELLS else LinkPassExport.KIND_CELLS
        softnessOn -> LinkPassExport.KIND_SOFT
        !cellScalesOn -> LinkPassExport.KIND_PLAIN
        else -> LinkPassExport.KIND_SCALED
    }
    val m = conCount
    val t = triCount
    val alive = baked.triAlive
    val bendCompliance = bendCompliance()
    val cr = contacts
    return SubstepExport(
        n = n, blockCount = layout.blockCount, seam = layout.seam, bucketCount = buckets,
        firstParticle = layout.firstParticle.copyOf(), active = ByteArray(buckets) { if (layout.active(it)) 1 else 0 },
        px = px.copyOf(n), py = py.copyOf(n), prevX = prevX.copyOf(n), prevY = prevY.copyOf(n), vx = vx.copyOf(n), vy = vy.copyOf(n),
        invMass = invMass.copyOf(n), radius = radius.copyOf(n), inContact = ByteArray(n) { if (inContact[it]) 1 else 0 },
        boneOf = boneOf.copyOf(n), contactRadius = FloatArray(n) { cr?.contactRadiusOf(it) ?: 0.0f },
        conA = conA.copyOf(m), conB = conB.copyOf(m), conRest = conRest.copyOf(m), conMuscle = conMuscle.copyOf(m),
        conDead = ByteArray(m) { if (conDead[it]) 1 else 0 },
        conBoundary = ByteArray(m) { if (it < conBoundary.size && conBoundary[it]) 1 else 0 },
        conCellScale = if (conCellScale.size >= m) conCellScale.copyOf(m) else FloatArray(m) { 1.0f },
        conSoftness = if (conSoftness.size >= m) conSoftness.copyOf(m) else FloatArray(m) { 1.0f },
        conFiberC2 = if (fibersOn) conFiberC2.copyOf() else FloatArray(0),
        muscleScaleOf = muscleScaleOf.copyOf(), conGrowTarget = conGrowTarget.copyOf(),
        conTendon = ByteArray(m) { if (it < conTendon.size && conTendon[it]) 1 else 0 },
        links = links, areas = areas, bends = bends, flaps = flaps,
        triA = triA.copyOf(t), triB = triB.copyOf(t), triC = triC.copyOf(t), triRest2 = triRestArea2.copyOf(t),
        triMuscle = triMuscle.copyOf(t),
        triCellScale = triCellScale.copyOf(maxOf(t, triCellScale.size)), triSoftness = triSoftness.copyOf(maxOf(t, triSoftness.size)),
        triAliveById = ByteArray(alive.size) { if (alive[it]) 1 else 0 }, triId = triId.copyOf(t),
        triFiberById = ByteArray(triFiberById.size) { if (triFiberById[it]) 1 else 0 },
        bendA = bendA.copyOf(bendCount), bendB = bendB.copyOf(bendCount), bendRest = bendRest.copyOf(bendCount),
        flapA = flapA.copyOf(flapCount), flapB = flapB.copyOf(flapCount), flapV = flapV.copyOf(flapCount),
        flapRest = flapRest.copyOf(flapCount), contactRamp = contactRamp.copyOf(), bodyX = body.x.copyOf(), bodyY = body.y.copyOf(),
        boneStart = boneStart, boneList = boneList.toIntArray(), memberStart = memberStart, members = members,
        boneQx = qx, boneQy = qy, matchWeight = matchWeight.copyOf(n),
        limStart = limStart, limItems = limItems,
        linkKind = kind, cellScalesOn = cellScalesOn, softnessOn = softnessOn, fibersOn = fibersOn, areasOn = areasOn,
        bendOn = bendCompliance >= 0.0f, rampOn = rampN > 0, bonesRigid = bonesRigid, tearingOn = tearingOn,
        membranePassTear = membranePassTear, boundsOn = boundsOn, cancelSpinOn = cancelSpinOn, maxlenEarly = MAXLEN_EARLY,
        h = h, linkAlpha = environment.softCompliance / (h * h), fiberK = fiberThicken,
        areaAlpha = environment.areaCompliance / (hs * hs), areaAlphaInverted = AREA_COMPLIANCE_INVERTED / (hs * hs),
        areaMaxStep = AREA_MAX_STEP * linkScale,
        bendAlpha = if (bendCompliance < 0.0f) 0.0f else bendCompliance / (hs * hs), flapAlpha = FLAP_COMPLIANCE / (h * h),
        boneCap = BONE_MAX_STEP * linkScale,
        tear = linkTearStrain, tendonTear = linkTearStrain * tendonTear, membraneTear = membraneTearStrain,
        sealMinR2 = 2.0f * dbgSealMinR, linkStep = LINK_MAX_STEP * linkScale,
        minX = boundsMinX, maxX = boundsMaxX, minY = boundsMinY, maxY = boundsMaxY,
    )
}

/** Связи набора [b] в порядке решателя (solveBlockLinks): по цветам или по списку, без пустых мест. */
private fun BodyState.linkOrder(layout: ConstraintBlocks, b: Int): IntArray {
    val list = layout.links; val from = list.start[b]
    if (colorOrderOn) { val ids = coloredLinks(layout, b); return ids.copyOfRange(from, from + list.colorCount[b]) }
    return (from until from + list.count[b]).map { list.items[it] }.filter { it >= 0 }.toIntArray()
}

/** Площади набора [b] в порядке решателя (solveBlockAreas). */
private fun BodyState.areaOrder(layout: ConstraintBlocks, b: Int): IntArray {
    val list = layout.areas; val from = list.start[b]
    if (colorOrderOn) { val ids = coloredAreas(layout, b); return ids.copyOfRange(from, from + list.colorCount[b]) }
    return (from until from + list.count[b]).map { list.items[it] }.filter { it >= 0 }.toIntArray()
}

/** Изгибы или створки набора [b] в порядке решателя: по цветам ([colored]) или по связному списку набора. */
private inline fun listOrder(index: BlockIndex, b: Int, colorOn: Boolean, colored: () -> IntArray): IntArray {
    if (colorOn) { val ids = colored(); return ids.copyOf(index.colorCount[b]) }
    return index.dense(b).copyOf(index.denseCount[b])
}

/** Шаги стадии по всем наборам: номера набора — в порядке [order]. */
private class StepsBuilder(val n: Int, val buckets: Int, val order: (Int) -> IntArray) {
    /** [particles] кладёт частицы ограничения в out и возвращает их число. */
    inline fun build(particles: (Int, IntArray) -> Int): StageSteps {
        val lastLevel = IntArray(n)
        val stamp = IntArray(n) { -1 }
        val parts = IntArray(4)
        val bucketGroup = IntArray(buckets + 1)
        val starts = ArrayList<Int>()
        val items = ArrayList<Int>()
        for (b in 0 until buckets) {
            bucketGroup[b] = starts.size
            val ids = order(b)
            val levelOf = IntArray(ids.size)
            var levels = 0
            for ((k, id) in ids.withIndex()) {
                val p = particles(id, parts)
                var level = 0
                for (q in 0 until p) { val v = parts[q]; if (stamp[v] == b) level = maxOf(level, lastLevel[v] + 1) }
                for (q in 0 until p) { val v = parts[q]; stamp[v] = b; lastLevel[v] = level }
                levelOf[k] = level
                if (level + 1 > levels) levels = level + 1
            }
            // Устойчиво по уровню: внутри шага — порядок решателя.
            for (l in 0 until levels) {
                starts.add(items.size)
                for (k in ids.indices) if (levelOf[k] == l) items.add(ids[k])
            }
        }
        bucketGroup[buckets] = starts.size
        starts.add(items.size)
        return StageSteps(bucketGroup, starts.toIntArray(), items.toIntArray())
    }
}

private fun BodyState.stepsOver(layout: ConstraintBlocks, order: (Int) -> IntArray) = StepsBuilder(n, layout.buckets, order)

// --- Эталоны: те же функции решателя, что в подшаге ---

/**
 * Стадия [stage] (SubstepExport.STAGE_*) по всем обходимым блокам ([seams] = false) или по всем наборам швов — те же
 * функции, что зовёт solveConstraintBlockFrom; блоки друг другу частиц не делят, поэтому стадия за стадией по всем
 * блокам — то же, что блок за блоком по всем стадиям.
 */
fun BodyState.bucketStageReference(stage: Int, h: Float, seams: Boolean) {
    val layout = constraintBlocks ?: return
    val from = if (seams) layout.seam else 0
    val to = if (seams) layout.buckets else layout.blockCount
    for (b in from until to) {
        if (!layout.active(b)) continue
        when (stage) {
            SubstepExport.STAGE_INTEGRATE -> if (!seams) integrateRange(layout.firstParticle[b], layout.firstParticle[b + 1], h)
            SubstepExport.STAGE_LINKS -> solveBlockLinks(h, b, layout)
            SubstepExport.STAGE_FLAPS -> solveBlockFlaps(h, b, layout)
            SubstepExport.STAGE_LIMITS_EARLY -> solveBlockLimits(b, layout, 0)
            SubstepExport.STAGE_AREAS -> if (areasOn) solveBlockAreas(h * SLOW_CONSTRAINT_PERIOD, b, layout)
            SubstepExport.STAGE_BENDS -> solveBlockBend(h * SLOW_CONSTRAINT_PERIOD, b, layout)
            SubstepExport.STAGE_BONES -> if (bonesRigid) {
                var bone = layout.bones.head[b]
                while (bone >= 0) {
                    if (!sleep.isAsleep(organismOf[rigidBones[bone][0]])) projectBone(bone)
                    bone = layout.bones.next[bone]
                }
            }
            SubstepExport.STAGE_LIMITS_LATE ->
                if (MAXLEN_EARLY) solveBlockNearLimits(b, layout, 0) else solveBlockLimits(b, layout, 0)
            SubstepExport.STAGE_LIMITS_GLOBAL -> solveLimitBucketSerial(layout, b, -1)
        }
    }
}

/**
 * Обход блоков подшага целиком, как в solveSubsteps: solveBlockedIteration с интегрированием и один общий проход пределов
 * (внутри обхода, если есть швы, иначе после него). Временных связей (липучек) в мире быть не должно: с ними общий проход
 * идёт дважды. Направление обхода связей (sweepBackwards) и медленный подшаг (slowConstraintsNow) ставит вызывающий.
 */
fun BodyState.blockIterationReference(h: Float) {
    check(jointActiveN == 0) { "в мире есть временные связи — эталон обхода их не учитывает" }
    solveBlockedIteration(h, integrate = true)
    if (constraintBlocks?.hasSeams() != true) solveLinkMaxLength()
}

/** Список у порога набора [b] (ConstraintBlocks.nearItems) — для сверки с картой. */
fun BodyState.nearListOf(b: Int): IntArray {
    val layout = constraintBlocks ?: return IntArray(0)
    return layout.nearItems[b].copyOf(layout.nearCount[b])
}

/**
 * Отметки интегрирования для сверки: частицы, удержанные рамкой мира (TickMomentum.block), и кости, задевшие рамку
 * (BoneWallHits). Кости ЗАБИРАЕТ (drain очищает набор): звать один раз в конце сверки, когда мир дальше не идёт.
 */
fun BodyState.drainIntegrateMarks(): Pair<BooleanArray, IntArray> {
    val bones = ArrayList<Int>()
    wallHits.drain { bones.add(it) }
    return tickMomentum.blocked.copyOf(n) to bones.sorted().toIntArray()
}
