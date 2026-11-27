package io.github.some_example_name.physics

/**
 * ВЫГРУЗКА СТАДИЙ БЛОКА ДЛЯ КАРТЫ (этап 2 опыта с CUDA, 27.11.2026, CUDA_PORT.md): площади, изгибы и створки — всё, что
 * читают их ядра (solveBlockAreas, solveBlockBend, solveBlockFlaps), и шаги каждой стадии в том порядке, которым решает
 * решатель (по цветам — закон; COLOR_ORDER=0 — по списку). Шаг — уровень зависимостей этого порядка, как у связей
 * (LinkPassExport.kt): внутри шага ограничения частиц не делят, и биты те же, что у обхода по одному. Биты решателя не
 * меняет — только читает мир. Только блоки, без наборов швов (у шва частицы разных блоков).
 */
class StageSteps(val blockGroup: IntArray, val groupStart: IntArray, val items: IntArray) {
    val groupCount: Int get() = groupStart.size - 1
}

class BlockStageExport(
    val n: Int, val blockCount: Int, val firstParticle: IntArray,
    val px: FloatArray, val py: FloatArray, val invMass: FloatArray,
    val areas: StageSteps, val bends: StageSteps, val flaps: StageSteps,
    // Площади (solveBlockAreas): треугольники по номеру в рабочих массивах; живость и волокно — по постоянному номеру.
    val triA: IntArray, val triB: IntArray, val triC: IntArray, val triRest2: FloatArray, val triMuscle: IntArray,
    val muscleScaleOf: FloatArray, val triCellScale: FloatArray, val triSoftness: FloatArray,
    val triAliveById: ByteArray, val triId: IntArray, val triFiberById: ByteArray,
    val cellScalesOn: Boolean, val softnessOn: Boolean, val fibersOn: Boolean, val fiberK: Float, val areasOn: Boolean,
    val areaAlpha: Float, val areaAlphaInverted: Float, val areaMaxStep: Float,
    // Изгибы (solveBlockBend); bendOn = false — податливость отрицательная, стадия выключена.
    val bendA: IntArray, val bendB: IntArray, val bendRest: FloatArray, val bendAlpha: Float, val bendOn: Boolean,
    // Створки (solveBlockFlaps): у новорождённых длина — по взрослому углу (flapAngleRest), поза — bodyX/bodyY.
    val flapA: IntArray, val flapB: IntArray, val flapV: IntArray, val flapRest: FloatArray,
    val rampOn: Boolean, val contactRamp: FloatArray, val bodyX: FloatArray, val bodyY: FloatArray, val flapAlpha: Float,
) {
    companion object {
        /** Потолок тяги площади мышцы — 2 · MUSCLE_MAX_PULL, как в solveBlockAreas (константа сворачивается компилятором). */
        const val AREA_PULL_CAP = 2.0f * MUSCLE_MAX_PULL
    }
}

/** Выгрузка стадий блока на шаге [h] (см. BlockStageExport). */
fun BodyState.exportBlockStages(h: Float): BlockStageExport {
    val layout = constraintBlocks ?: error("нет раскладки блоков: мир ещё не собран")
    val hs = h * SLOW_CONSTRAINT_PERIOD
    val ta = triA; val tb = triB; val tc = triC
    val areas = stageSteps(layout, { b -> areaOrder(layout, b) }) { t, out -> out[0] = ta[t]; out[1] = tb[t]; out[2] = tc[t]; 3 }
    val ba = bendA; val bb = bendB
    val bends = stageSteps(layout, { b -> listOrder(layout.bends, b, colorOrderOn) { coloredBends(layout, b) } }) { c, out ->
        out[0] = ba[c]; out[1] = bb[c]; 2
    }
    val fa = flapA; val fb = flapB; val fv = flapV
    val flaps = stageSteps(layout, { b -> listOrder(layout.flaps, b, colorOrderOn) { coloredFlaps(layout, b) } }) { c, out ->
        out[0] = fa[c]; out[1] = fb[c]; out[2] = fv[c]; 3
    }
    val m = triCount
    val alive = baked.triAlive
    val bendCompliance = bendCompliance()
    return BlockStageExport(
        n = n, blockCount = layout.blockCount, firstParticle = layout.firstParticle.copyOf(),
        px = px.copyOf(n), py = py.copyOf(n), invMass = invMass.copyOf(n),
        areas = areas, bends = bends, flaps = flaps,
        triA = triA.copyOf(m), triB = triB.copyOf(m), triC = triC.copyOf(m), triRest2 = triRestArea2.copyOf(m),
        triMuscle = triMuscle.copyOf(m), muscleScaleOf = muscleScaleOf.copyOf(),
        triCellScale = triCellScale.copyOf(maxOf(m, triCellScale.size)), triSoftness = triSoftness.copyOf(maxOf(m, triSoftness.size)),
        triAliveById = ByteArray(alive.size) { if (alive[it]) 1 else 0 }, triId = triId.copyOf(m),
        triFiberById = ByteArray(triFiberById.size) { if (triFiberById[it]) 1 else 0 },
        cellScalesOn = cellScalesOn, softnessOn = softnessOn, fibersOn = fibersOn, fiberK = fiberThicken, areasOn = areasOn,
        areaAlpha = environment.areaCompliance / (hs * hs), areaAlphaInverted = AREA_COMPLIANCE_INVERTED / (hs * hs),
        areaMaxStep = AREA_MAX_STEP * linkScale,
        bendA = bendA.copyOf(bendCount), bendB = bendB.copyOf(bendCount), bendRest = bendRest.copyOf(bendCount),
        bendAlpha = if (bendCompliance < 0.0f) 0.0f else bendCompliance / (hs * hs), bendOn = bendCompliance >= 0.0f,
        flapA = flapA.copyOf(flapCount), flapB = flapB.copyOf(flapCount), flapV = flapV.copyOf(flapCount),
        flapRest = flapRest.copyOf(flapCount), rampOn = rampN > 0, contactRamp = contactRamp.copyOf(),
        bodyX = body.x.copyOf(), bodyY = body.y.copyOf(), flapAlpha = FLAP_COMPLIANCE / (h * h),
    )
}

/** Площади блока [b] в порядке решателя (как обходит solveBlockAreas): по цветам или по списку, без пустых мест. */
private fun BodyState.areaOrder(layout: ConstraintBlocks, b: Int): IntArray {
    val list = layout.areas; val from = list.start[b]
    if (colorOrderOn) { val ids = coloredAreas(layout, b); return ids.copyOfRange(from, from + list.colorCount[b]) }
    return (from until from + list.count[b]).map { list.items[it] }.filter { it >= 0 }.toIntArray()
}

/** Изгибы или створки блока [b] в порядке решателя: по цветам ([colored]) или по связному списку блока. */
private inline fun listOrder(index: BlockIndex, b: Int, colorOn: Boolean, colored: () -> IntArray): IntArray {
    if (colorOn) { val ids = colored(); return ids.copyOf(index.colorCount[b]) }
    return index.dense(b).copyOf(index.denseCount[b])
}

/** Шаги стадии: по блоку — номера в порядке [order], уровни зависимостей по частицам ([particles]), сортировка по уровню. */
private inline fun BodyState.stageSteps(layout: ConstraintBlocks, order: (Int) -> IntArray,
                                        particles: (Int, IntArray) -> Int): StageSteps {
    val blocks = layout.blockCount
    val lastLevel = IntArray(n)
    val parts = IntArray(4)
    val blockGroup = IntArray(blocks + 1)
    val starts = ArrayList<Int>()
    val items = ArrayList<Int>()
    for (b in 0 until blocks) {
        blockGroup[b] = starts.size
        java.util.Arrays.fill(lastLevel, layout.firstParticle[b], layout.firstParticle[b + 1], -1)
        val ids = order(b)
        val levelOf = IntArray(ids.size)
        var levels = 0
        for ((k, id) in ids.withIndex()) {
            val p = particles(id, parts)
            var level = 0
            for (q in 0 until p) level = maxOf(level, lastLevel[parts[q]] + 1)
            for (q in 0 until p) lastLevel[parts[q]] = level
            levelOf[k] = level
            if (level + 1 > levels) levels = level + 1
        }
        // Устойчиво по уровню: внутри шага — порядок решателя.
        for (l in 0 until levels) {
            starts.add(items.size)
            for (k in ids.indices) if (levelOf[k] == l) items.add(ids[k])
        }
    }
    blockGroup[blocks] = starts.size
    starts.add(items.size)
    return StageSteps(blockGroup, starts.toIntArray(), items.toIntArray())
}

/**
 * Кости блоков для карты (projectBoneInto): у блока — его кости в порядке списка (бодрствующие; кости блока частиц не
 * делят — один шаг), у кости — клетки и смещения покоя подряд. Только блоки: кость через границу блоков лежит в наборе швов.
 */
class BoneExport(
    val n: Int, val blockCount: Int, val firstParticle: IntArray, val px: FloatArray, val py: FloatArray,
    val blockBoneStart: IntArray, val blockBones: IntArray,
    val memberStart: IntArray, val members: IntArray, val qx: FloatArray, val qy: FloatArray,
    val matchWeight: FloatArray, val cap: Float,
)

fun BodyState.exportBones(): BoneExport {
    val layout = constraintBlocks ?: error("нет раскладки блоков: мир ещё не собран")
    val blocks = layout.blockCount
    val blockBoneStart = IntArray(blocks + 1)
    val blockBones = ArrayList<Int>()
    if (bonesRigid) for (b in 0 until blocks) {
        blockBoneStart[b] = blockBones.size
        var bone = layout.bones.head[b]
        while (bone >= 0) {
            if (!sleep.isAsleep(organismOf[rigidBones[bone][0]])) blockBones.add(bone)
            bone = layout.bones.next[bone]
        }
    }
    blockBoneStart[blocks] = blockBones.size
    val memberStart = IntArray(rigidBones.size + 1)
    for (b in rigidBones.indices) memberStart[b + 1] = memberStart[b] + rigidBones[b].size
    val members = IntArray(memberStart[rigidBones.size]); val qx = FloatArray(members.size); val qy = FloatArray(members.size)
    for (b in rigidBones.indices) {
        rigidBones[b].copyInto(members, memberStart[b]); boneRestQx[b].copyInto(qx, memberStart[b]); boneRestQy[b].copyInto(qy, memberStart[b])
    }
    return BoneExport(n, blocks, layout.firstParticle.copyOf(), px.copyOf(n), py.copyOf(n), blockBoneStart,
        blockBones.toIntArray(), memberStart, members, qx, qy, matchWeight.copyOf(n), BONE_MAX_STEP * linkScale)
}

/** Эталон: кости блоков [from, to) — как в стадии блока (solveConstraintBlockFrom): спящая кость пропускается. */
fun BodyState.bonesPassCpu(from: Int = 0, to: Int = Int.MAX_VALUE) {
    val layout = constraintBlocks ?: return
    if (!bonesRigid) return
    for (block in from until minOf(to, layout.blockCount)) {
        var b = layout.bones.head[block]
        while (b >= 0) {
            if (!sleep.isAsleep(organismOf[rigidBones[b][0]])) projectBone(b)
            b = layout.bones.next[b]
        }
    }
}

/** Эталон: площади блоков [from, to) — то же ядро, что в подшаге (solveBlockAreas на шаге h · SLOW_CONSTRAINT_PERIOD). */
fun BodyState.areasPassCpu(h: Float, from: Int = 0, to: Int = Int.MAX_VALUE) {
    val layout = constraintBlocks ?: return
    for (b in from until minOf(to, layout.blockCount)) solveBlockAreas(h * SLOW_CONSTRAINT_PERIOD, b, layout)
}

/** Эталон: изгибы блоков [from, to) (solveBlockBend). */
fun BodyState.bendsPassCpu(h: Float, from: Int = 0, to: Int = Int.MAX_VALUE) {
    val layout = constraintBlocks ?: return
    for (b in from until minOf(to, layout.blockCount)) solveBlockBend(h * SLOW_CONSTRAINT_PERIOD, b, layout)
}

/** Эталон: створки блоков [from, to) (solveBlockFlaps). */
fun BodyState.flapsPassCpu(h: Float, from: Int = 0, to: Int = Int.MAX_VALUE) {
    val layout = constraintBlocks ?: return
    for (b in from until minOf(to, layout.blockCount)) solveBlockFlaps(h, b, layout)
}
