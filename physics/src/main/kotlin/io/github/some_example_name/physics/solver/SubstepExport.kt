package io.github.some_example_name.physics

/**
 * ВЫГРУЗКА ОБХОДА БЛОКОВ ДЛЯ КАРТЫ (этап 2 опыта с CUDA, 27.11.2026, docs/CUDA_PORT.md): всё, что читает обход блоков подшага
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
    /** Скорости и среда подшага (кусок 2). */
    val vel: VelocityExport,
    /** Сопротивление среды раз в тик (кусок 2б). */
    val drag: DragExport,
    /** Учёт импульса за тик (кусок 3). */
    val momentum: MomentumExport,
    /** Вход тика: плавность мышц и дорастания по подшагам (кусок 4) — списки на момент выгрузки. */
    val tick: TickInputExport,
    /** Ориентация контура (кусок 5а): рёбра с внутренней вершиной по наборам. */
    val orient: OrientExport,
) {
    /**
     * Заливка по кускам с новым телом (29.11): массивы этой выгрузки, выросшие из массивов прежней, — новый → прежний (копия с
     * хвостом, ExportGrowth). Прежняя часть такого массива на карте та же: устройство заливает отрезки и хвост, а не весь
     * массив. null — роста не было.
     */
    var grownFrom: java.util.IdentityHashMap<Any, Any>? = null

    companion object {
        // Константы закона — значения, которые видит решатель (const val сворачиваются компилятором).
        const val GROUND_RESTITUTION_VALUE = GROUND_RESTITUTION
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

        // Виды касаний (BoundaryContacts.cFixed) — как KIND_* в contact.cuh; карта сверяет их при заливке.
        const val CONTACT_KIND_SOFT: Byte = BoundaryContacts.KIND_SOFT
        const val CONTACT_KIND_FIXED: Byte = BoundaryContacts.KIND_FIXED
        const val CONTACT_KIND_PUSHED: Byte = BoundaryContacts.KIND_PUSHED
        const val CONTACT_KIND_OWN: Byte = BoundaryContacts.KIND_OWN
        const val CONTACT_KIND_OWN_PUSHED: Byte = BoundaryContacts.KIND_OWN_PUSHED
        const val CONTACT_FIXED_SWEEPS = BoundaryContacts.FIXED_CONTACT_SWEEPS
        const val CONTACT_FIXED_OMEGA = BoundaryContacts.FIXED_CONTACT_OMEGA
    }
}

/**
 * СКОРОСТИ И СРЕДА ПОДШАГА (кусок 2 этапа 2): что читают проходы скоростей (velocityPassBefore / velocityPassFast с
 * хваткой и гравитацией, velocityPassAfter) и вязкость (applyViscosity). Частицы — бодрствующие ([awake], по диапазонам
 * BodySleep): поштучные проходы спящих не трогают. Учёт импульса за тик (TickMomentum) — его снимок скоростей ([beforeX],
 * [beforeY]) и накопленный внешний импульс частиц в double ([targetX], [targetY], [targetL]).
 */
class VelocityExport(
    val awake: ByteArray, val dragScale: FloatArray,
    val cellGrip: FloatArray, val cellHomeCompliance: FloatArray, val cellHomeX: FloatArray, val cellHomeY: FloatArray,
    val beforeX: FloatArray, val beforeY: FloatArray, val targetX: DoubleArray, val targetY: DoubleArray, val targetL: DoubleArray,
    /** Вязкость: связи набора — в порядке списка (не по цветам: так их обходит applyViscosity), шаги — уровни этого порядка. */
    val viscosity: StageSteps,
    val gripOn: Boolean, val clampOn: Boolean, val mediumOn: Boolean, val gravityOn: Boolean,
    /** 1/h, потолок скорости и его квадрат, прибавка гравитации за подшаг (gravityY · h). */
    val invH: Float, val maxV: Float, val maxV2: Float, val gravityDv: Float,
    /** Среда последнего подшага: доля скорости, что остаётся за тик (1 − mediumDrag·hTick, не меньше 0), и mediumDrag·hTick. */
    val keep: Float, val dragHTick: Float,
    /** Вязкость за тик: VISCOSITY · hTick, не больше 0.5. */
    val viscK: Float,
)

/**
 * СОПРОТИВЛЕНИЕ СРЕДЫ РАЗ В ТИК (кусок 2б этапа 2): что читают beginTickMotion (начало тика) и последний подшаг —
 * removeTickJitter (средняя скорость за тик и удаление от места покоя), applyNormalDrag (запас среды организмов и рёбра
 * контура), restoreTickJitter.
 *
 * СУММЫ ИМПУЛЬСА ОРГАНИЗМОВ для запаса среды Kotlin копит кусками (PassChunks, comSumsSerial): у куска своя частичная сумма
 * организма в double — по частицам куска в порядке номеров, частичные складываются во float в порядке кусков. Карта
 * повторяет это ПАРАМИ «кусок × организм»: пара — организм в одном куске, её отрезок [pairFrom, pairTo) — от первой до
 * последней частицы организма в куске (внутри сверяется organismOf: после разрыва старый организм может накрывать частицы
 * отделившегося). Пары одного организма лежат подряд, в порядке кусков: [orgPairStart[o], orgPairStart[o + 1]). Пару
 * считает одна нить — сложение в прежнем порядке, цепочка не длиннее PASS_CHUNK; свои пары складывает нить организма.
 * Пары собраны по всем бодрствующим частицам: та же нить снимает дрожь и меряет удаление от места покоя у каждой.
 *
 * РЁБРА КОНТУРА — по наборам (ConstraintBlocks.edges, порядок dense, как у edgesByBlocksSerial), шаги — уровни этого
 * порядка, как у вязкости. Ребро пишет скорости двух своих частиц, у контура это цепочка.
 */
class DragExport(
    /** applyNormalDrag работает (!dbgDragOff); запас среды включён (FLOW_ENTRAIN > 0 и FLOW_MASS > 0); счёт покоя ведётся. */
    val dragOn: Boolean, val flowOn: Boolean, val calmOn: Boolean,
    val organismCount: Int,
    /** По частице: организм, дрожь тика (в начале тика — положение), место начала серии покоя. */
    val organismOf: IntArray, val tickJitterX: FloatArray, val tickJitterY: FloatArray,
    val sleepAnchorX: FloatArray, val sleepAnchorY: FloatArray,
    /** По организму: масса, запас среды, «серия покоя ещё не началась» (calmTicks == 0). */
    val organismMass: FloatArray, val flowVX: FloatArray, val flowVY: FloatArray, val calmZero: ByteArray,
    val pairOrg: IntArray, val pairFrom: IntArray, val pairTo: IntArray, val orgPairStart: IntArray,
    val edges: StageSteps, val boundA: IntArray, val boundB: IntArray,
    /** 1/DT (removeJitterRange), hTick = h · SUBSTEPS, доли запаса за тик (kf — догон, kd — рассеяние), FLOW_MASS. */
    val invDt: Float, val hTick: Float, val kf: Float, val kd: Float, val flowMass: Float,
    /** Сопротивление среды мира (WorldEnvironment) и трение вдоль ребра. */
    val normalDrag: Float, val normalDragQ: Float, val tangentDrag: Float,
)

/**
 * УЧЁТ ИМПУЛЬСА ЗА ТИК (кусок 3 этапа 2): TickMomentum — начало тика (beginGroups, beginTargets: группы и цели импульса в
 * double) и снятие в конце тика (momentumRange/mergeMomentum, centreRange, inertiaRange/mergeInertia, spinRange,
 * applyRange), затем потолок скорости (clampSpeed).
 *
 * ГРУППЫ в начале тика — организмы: живые бодрствующие частицы организма, корень — наименьшая из них (first); мёртвая
 * клетка — группа сама по себе. Касания подшагов сливают группы (noteContacts, кусок 5д): корень связной группы — её
 * наименьшая частица при любом порядке слияний. Суммы групп Kotlin копит кусками (GroupSums куска, PassChunks), карта —
 * так же: в куске частицы группы идут по порядку номеров, частичные суммы кусков — по порядку кусков. Липучек на карте нет.
 */
class MomentumExport(
    /** Мёртвые клетки (cellDead): в группу организма не входят. */
    val outside: ByteArray,
    /**
     * Корни групп у учёта сейчас (TickMomentum.groupRoots: со слияниями организмов этого тика — у карты дерево одно): с
     * этого карта начинает, у спящих он не меняется.
     */
    val parent: IntArray,
    /** Корень группы организма в этом тике (TickMomentum.first; −1 — у организма нет живых бодрствующих частиц). */
    val orgFirst: IntArray,
    /** Порог вращения: квадрат наименьшего радиуса инерции группы, у которой есть вращение (TickMomentum.minArm2). */
    val minArm2: Double,
    /** Куски сумм снятия (PassChunks мира, у куска одна часть; не длиннее PASS_CHUNK): [chunkFrom[k], chunkTo[k]). */
    val chunkFrom: IntArray, val chunkTo: IntArray,
)

/** Куски сумм снятия импульса для карты: куски мира, у каждого одна часть (куски области — острова — не перенесены). */
private fun BodyState.exportChunks(): Pair<IntArray, IntArray> {
    val pc = passChunks()
    for (k in 0 until pc.count) {
        check(pc.partStart[k + 1] - pc.partStart[k] == 1) { "куски области (острова) на карту не перенесены" }
    }
    return IntArray(pc.count) { pc.partFrom[pc.partStart[it]] } to IntArray(pc.count) { pc.partTo[pc.partStart[it]] }
}

/**
 * ОРИЕНТАЦИЯ КОНТУРА (кусок 5а этапа 2): solveBoundaryOrientationStage — после касаний подшага вывернутый треугольник
 * у ребра контура (ребро и его внутренняя вершина, boundOpp) выворачивается обратно (orientEdge,
 * projectBoundaryOrientation). Рёбра — по наборам в порядке dense (edgesByBlocksSerial в режиме ориентации), шаги — уровни
 * этого порядка по трём частицам ребра. У ребра в наборе блока все три вершины в этом блоке (ConstraintBlocks.blockOf):
 * треугольник через границу блока кладётся в набор шва.
 */
class OrientExport(
    val steps: StageSteps, val boundOpp: IntArray, val orientation: ByteArray,
    /** Кости жёсткие (orientationBones): клетку кости ориентация не двигает, пока в треугольнике есть подвижная мягкая. */
    val bonesOn: Boolean,
    /** Стадия касаний идёт (contacts есть и contactsOn): ориентация — её часть. */
    val on: Boolean,
)

/**
 * ВХОД ТИКА (кусок 4 этапа 2): что шаг мышц и дорастание — раз в тик, до решателя, на процессоре (PhysicsWorld.stepInputs:
 * updateMuscles, advanceCellScales, easeNewborn) — оставляют подшагам. Шаг мышц пересчитывает связи и треугольники вокруг
 * сдвинувшихся клеток: волокно и мягкость — сразу, множитель клетки — плавно по подшагам (applyCellScaleLerp, списки
 * «было → станет»); дорастание — длину и площадь покоя молодой ткани по подшагам (applyGrowthLerp) и цели дорастания
 * сразу; мышцы-кластеры — активацию по подшагам (updateMuscleScale).
 *
 * Списки здесь — уже по связям и рабочим номерам треугольников: цепочки связей рёбер развёрнуты, а то, что проходы Kotlin
 * пропускают (у плавности мышцы — треугольник вне рабочих, у дорастания — ещё порванное ребро и мёртвый треугольник), не
 * попадает. Пропуск в Kotlin проверяется на каждом подшаге, но между подшагами без событий топологии он не меняется, а
 * событий карта не исполняет.
 */
class TickInputExport(
    /** Плавность множителя клетки: связь, было, стало; волокно (cos² к волокну) и мягкость этой связи — сразу. */
    val scaleLink: IntArray, val scaleLinkFrom: FloatArray, val scaleLinkTo: FloatArray,
    val scaleLinkC2: FloatArray, val scaleLinkSoft: FloatArray,
    /** Треугольник (рабочий номер), было, стало; постоянный номер, его волокно и мягкость — сразу. */
    val scaleTri: IntArray, val scaleTriFrom: FloatArray, val scaleTriTo: FloatArray,
    val scaleTriId: IntArray, val scaleTriFiber: ByteArray, val scaleTriSoft: FloatArray,
    /** Дорастание: длина покоя связи (было, стало) и её цель дорастания — сразу; площадь покоя треугольника. */
    val growLink: IntArray, val growLinkFrom: FloatArray, val growLinkTo: FloatArray, val growLinkTarget: FloatArray,
    val growTri: IntArray, val growTriFrom: FloatArray, val growTriTo: FloatArray,
    /** Мышцы-кластеры: активация в начале и в конце тика, сокращение при полной активации. */
    val activationPrev: FloatArray, val activation: FloatArray, val contraction: Float,
    /** Волокно и мягкость ведутся (fibersOn, softnessOn): иначе их массивов у карты нет. */
    val fibersOn: Boolean, val softnessOn: Boolean,
)

/** Выгрузка обхода блоков на шаге [h] (см. SubstepExport). */
/**
 * Выгрузка мира для карты. С [cache] (его держит устройство тика между выгрузками, кусок 28) планы шагов связей, площадей,
 * изгибов, створок и вязкости пересобираются только у наборов, чья версия сменилась; без него — у всех.
 */
fun BodyState.exportSubstep(h: Float, cache: SubstepExportCache? = null): SubstepExport {
    val layout = constraintBlocks ?: error("нет раскладки блоков: мир ещё не собран")
    val buckets = layout.buckets
    val hs = h * SLOW_CONSTRAINT_PERIOD
    val lv = layout.layoutVersion; val co = colorOrderOn
    val ca = conA; val cb = conB
    val sc = cache?.scratch
    val links = stepsOver(layout, sc) { b -> linkOrder(layout, b) }
        .build(ca, cb, null, cache?.links?.also { it.prepare(layout.links, lv, co, buckets, layout::shiftsSince) }, layout.links.bucketVersion)
    val ta = triA; val tb = triB; val tc = triC
    val areas = stepsOver(layout, sc) { b -> areaOrder(layout, b) }
        .build(ta, tb, tc, cache?.areas?.also { it.prepare(layout.areas, lv, co, buckets, layout::shiftsSince) }, layout.areas.bucketVersion)
    val ba = bendA; val bb = bendB
    val bends = stepsOver(layout, sc) { b -> listOrder(layout.bends, b, colorOrderOn) { coloredBends(layout, b) } }
        .build(ba, bb, null, cache?.bends?.also { it.prepare(layout.bends, lv, co, buckets, layout::shiftsSince) }, layout.bends.bucketVersion)
    val fa = flapA; val fb = flapB; val fv = flapV
    val flaps = stepsOver(layout, sc) { b -> listOrder(layout.flaps, b, colorOrderOn) { coloredFlaps(layout, b) } }
        .build(fa, fb, fv, cache?.flaps?.also { it.prepare(layout.flaps, lv, co, buckets, layout::shiftsSince) }, layout.flaps.bucketVersion)
    // Пределы длины по наборам — плотные списки (тот же порядок, что у очереди раннего прохода и у общего прохода).
    val limStart = IntArray(buckets + 1)
    for (b in 0 until buckets) { layout.limits.dense(b); limStart[b + 1] = limStart[b] + layout.limits.denseCount[b] }
    val limItems = IntArray(limStart[buckets])
    for (b in 0 until buckets) layout.limits.dense(b).copyInto(limItems, limStart[b], 0, layout.limits.denseCount[b])
    // Вязкость идёт по тому же списку связей набора (в порядке списка, без цветов) — та же версия набора.
    val visc = stepsOver(layout, sc) { b -> viscOrder(layout, b) }.build(ca, cb, null,
        cache?.viscosity?.also { it.prepare(layout.links, lv, false, buckets, layout::shiftsSince) }, layout.links.bucketVersion)
    // Рёбра контура по наборам: среда — два конца ребра, ориентация — ещё и внутренняя вершина.
    val ea = boundA; val eb = boundB; val eo = boundOpp
    val edges = stepsOver(layout, sc) { b -> layout.edges.dense(b).copyOf(layout.edges.denseCount[b]) }
        .build(ea, eb, null, cache?.edges?.also { it.prepare(layout.edges, lv, false, buckets, layout::shiftsSince) }, layout.edges.bucketVersion)
    val orient = stepsOver(layout, sc) { b -> layout.edges.dense(b).copyOf(layout.edges.denseCount[b]) }
        .build(ea, eb, eo, cache?.orient?.also { it.prepare(layout.edges, lv, false, buckets, layout::shiftsSince) }, layout.edges.bucketVersion)
    val e = assembleSubstep(h, layout, null, links, areas, bends, flaps, limStart, limItems, visc, edges, orient, cache?.dragPairs, null)
    // Значения по частицам, связям, треугольникам и местам — теми же функциями, что у заливки по кускам (DeviceRefresh.kt).
    prepareAwakeSpans()
    fillParticles(e, 0, n); fillLinks(e, 0, conCount); fillTriangles(e, 0, triCount)
    fillTriangleIds(e, 0, maxOf(e.triAliveById.size, e.triFiberById.size))
    fillBendSlots(e, 0, e.bendA.size); fillFlapSlots(e, 0, e.flapA.size); fillEdgeSlots(e, 0, e.drag.boundA.size)
    return e
}

/**
 * Выгрузка для ЗАЛИВКИ ПО КУСКАМ (29.11): большие массивы — те же объекты, что у [prev], и в них заново только отрезки [r]
 * (частицы, связи, треугольники, номера треугольников, места изгибов, створок и рёбер контура задетых тел и наборов); малое
 * (кости, организмы, пары среды, куски сумм, наборы и их признаки) и числа — заново целиком. Планы шагов стадий и пределы
 * длины здесь — прежние: на карте их держат места по наборам (PlanPool), и набор с новой версией берёт план из [stagePlan].
 * Звать, только если раскладка наборов та же, что у [prev] (или с дописанными телами — её сдвиги разбирает устройство), а
 * частиц, связей, треугольников не меньше (patchableOnto).
 *
 * НОВОЕ ТЕЛО (29.11): частиц, связей, треугольников больше, чем у [prev], — массивы растут копией с хвостом (ExportGrowth,
 * пары «новый → прежний» — в SubstepExport.grownFrom), а хвосты идут в [r] отрезками: устройство заливает их и задетые тела.
 *
 * [resync] — ПОСЛЕ ТИКА KOTLIN (отказ карты, отброшенный тик, событие посреди тика; 29.11): состояние, которое карта ведёт
 * сама (положения, скорости, длины покоя, множители, выдержки, среда, учёт импульса), посчитал Kotlin, а у карты оно
 * негодно. Тогда частицы, связи и треугольники выгружаются целиком (копией массивов, без планов, касаний и сверки), и
 * устройство заливает целиком только массивы состояния; топология — по журналу, как всегда.
 */
fun BodyState.exportSubstepPatch(h: Float, prev: SubstepExport, r: RefreshRanges, cache: SubstepExportCache? = null,
                                 resync: Boolean = false, grow: ExportGrowth = ExportGrowth(java.util.IdentityHashMap()),
                                 midTick: Boolean = false, bonesKept: Boolean = false): SubstepExport {
    val layout = constraintBlocks ?: error("нет раскладки блоков: мир ещё не собран")
    if (n > prev.n) r.particles.add(prev.n, n)
    if (conCount > prev.conA.size) r.links.add(prev.conA.size, conCount)
    if (triCount > prev.triA.size) r.triangles.add(prev.triA.size, triCount)
    val ids = maxOf(baked.triAlive.size, triFiberById.size); val oldIds = maxOf(prev.triAliveById.size, prev.triFiberById.size)
    if (ids > oldIds) r.triangleIds.add(oldIds, ids)
    val e = assembleSubstep(h, layout, prev, prev.links, prev.areas, prev.bends, prev.flaps, prev.limStart, prev.limItems,
        prev.vel.viscosity, prev.drag.edges, prev.orient.steps, cache?.dragPairs, r.particles, grow, midTick, bonesKept)
    prepareAwakeSpans()
    // После тика Kotlin — сперва всё, что карта ведёт сама, целиком (копией массивов); топология и материал — по журналу.
    if (resync) { fillParticleState(e, 0, n); fillConstraintState(e) }
    r.particles.forEach { a, b -> fillParticles(e, a, b) }
    r.links.forEach { a, b -> fillLinks(e, a, b) }
    r.triangles.forEach { a, b -> fillTriangles(e, a, b) }
    r.triangleIds.forEach { a, b -> fillTriangleIds(e, a, b) }
    r.bends.forEach { a, b -> fillBendSlots(e, a, b) }
    r.flaps.forEach { a, b -> fillFlapSlots(e, a, b) }
    r.edges.forEach { a, b -> fillEdgeSlots(e, a, b) }
    val map = grow.map
    if (map != null && map.isNotEmpty()) e.grownFrom = map
    return e
}

/**
 * Выгрузка из частей: планы и пределы — данные, большие массивы — у [prev] (заливка по кускам; не хватает места — растут,
 * [grow]) или новые пустые (их заполняет вызывающий: fillParticles и соседи), малое и числа — заново.
 */
private fun BodyState.assembleSubstep(h: Float, layout: ConstraintBlocks, prev: SubstepExport?,
                                      links: StageSteps, areas: StageSteps, bends: StageSteps, flaps: StageSteps,
                                      limStart: IntArray, limItems: IntArray,
                                      visc: StageSteps, edges: StageSteps, orient: StageSteps,
                                      pairs: DragPairsCache?, dirty: IndexRuns?, grow: ExportGrowth = ExportGrowth(),
                                      midTick: Boolean = false, bonesKept: Boolean = false): SubstepExport {
    val g = grow
    val buckets = layout.buckets
    val hs = h * SLOW_CONSTRAINT_PERIOD
    // Кости по наборам: бодрствующие, в порядке списка набора (как обходит solveConstraintBlockFrom). Посреди тика
    // ([bonesKept], вариант Б) кости те же, что в прошлой выгрузке: состав кости меняется только между тиками
    // (splitDirtyBones), бодрствование — только пробуждением (его заливка посреди тика выгружает кости заново).
    val keptBones = if (bonesKept && prev != null) prev else null
    val boneStart = keptBones?.boneStart ?: IntArray(buckets + 1)
    var boneList = keptBones?.boneList ?: IntArray(16); var boneN = keptBones?.boneList?.size ?: 0
    if (keptBones == null) for (b in 0 until buckets) {
        boneStart[b] = boneN
        if (!bonesRigid) continue
        var bone = layout.bones.head[b]
        while (bone >= 0) {
            if (!sleep.isAsleep(organismOf[rigidBones[bone][0]])) {
                if (boneN == boneList.size) boneList = boneList.copyOf(2 * boneN)
                boneList[boneN++] = bone
            }
            bone = layout.bones.next[bone]
        }
    }
    boneStart[buckets] = boneN
    val memberStart = keptBones?.memberStart ?: IntArray(rigidBones.size + 1)
    val members: IntArray; val qx: FloatArray; val qy: FloatArray
    if (keptBones != null) { members = keptBones.members; qx = keptBones.boneQx; qy = keptBones.boneQy }
    else {
        for (b in rigidBones.indices) memberStart[b + 1] = memberStart[b] + rigidBones[b].size
        members = IntArray(memberStart[rigidBones.size]); qx = FloatArray(members.size); qy = FloatArray(members.size)
        for (b in rigidBones.indices) {
            rigidBones[b].copyInto(members, memberStart[b]); boneRestQx[b].copyInto(qx, memberStart[b]); boneRestQy[b].copyInto(qy, memberStart[b])
        }
    }
    // Вариант ядра связей — тот же выбор, что в solveBlockLinks.
    val kind = when {
        cellScalesOn && muscleScaleOf.isEmpty() -> if (softnessOn) LinkPassExport.KIND_SOFT_CELLS else LinkPassExport.KIND_CELLS
        softnessOn -> LinkPassExport.KIND_SOFT
        !cellScalesOn -> LinkPassExport.KIND_PLAIN
        else -> LinkPassExport.KIND_SCALED
    }
    val m = conCount
    val t = triCount
    val bendCompliance = bendCompliance()
    return SubstepExport(
        n = n, blockCount = layout.blockCount, seam = layout.seam, bucketCount = buckets,
        firstParticle = layout.firstParticle.copyOf(), active = ByteArray(buckets) { if (layout.active(it)) 1 else 0 },
        px = g.f(prev?.px, n), py = g.f(prev?.py, n), prevX = g.f(prev?.prevX, n),
        prevY = g.f(prev?.prevY, n), vx = g.f(prev?.vx, n), vy = g.f(prev?.vy, n),
        invMass = g.f(prev?.invMass, n), radius = g.f(prev?.radius, n), inContact = g.b(prev?.inContact, n),
        boneOf = g.i(prev?.boneOf, n), contactRadius = g.f(prev?.contactRadius, n),
        conA = g.i(prev?.conA, m), conB = g.i(prev?.conB, m), conRest = g.f(prev?.conRest, m),
        conMuscle = g.i(prev?.conMuscle, m), conDead = g.b(prev?.conDead, m), conBoundary = g.b(prev?.conBoundary, m),
        conCellScale = g.f(prev?.conCellScale, m), conSoftness = g.f(prev?.conSoftness, m),
        // Массивы по номеру записи со своей длиной (окно коротких массивов): целиком, как есть (выросли — хвост из Kotlin).
        conFiberC2 = if (prev == null) (if (fibersOn) conFiberC2.copyOf() else FloatArray(0))
            else if (fibersOn) g.own(prev.conFiberC2, conFiberC2) else prev.conFiberC2,
        muscleScaleOf = muscleScaleOf.copyOf(),
        conGrowTarget = if (prev == null) conGrowTarget.copyOf() else g.own(prev.conGrowTarget, conGrowTarget),
        conTendon = g.b(prev?.conTendon, m),
        links = links, areas = areas, bends = bends, flaps = flaps,
        triA = g.i(prev?.triA, t), triB = g.i(prev?.triB, t), triC = g.i(prev?.triC, t),
        triRest2 = g.f(prev?.triRest2, t), triMuscle = g.i(prev?.triMuscle, t),
        triCellScale = if (prev == null) triCellScale.copyOf(maxOf(t, triCellScale.size))
            else g.own(prev.triCellScale, triCellScale, maxOf(t, triCellScale.size)),
        triSoftness = if (prev == null) triSoftness.copyOf(maxOf(t, triSoftness.size))
            else g.own(prev.triSoftness, triSoftness, maxOf(t, triSoftness.size)),
        triAliveById = g.b(prev?.triAliveById, baked.triAlive.size), triId = g.i(prev?.triId, t),
        triFiberById = g.b(prev?.triFiberById, triFiberById.size),
        // Изгибы, створки и рёбра контура — с запасом мест: их число меняет каждый разрыв и рождение (slotRoom).
        bendA = g.slotsI(prev?.bendA, bendCount), bendB = g.slotsI(prev?.bendB, bendCount),
        bendRest = g.slotsF(prev?.bendRest, bendCount),
        flapA = g.slotsI(prev?.flapA, flapCount), flapB = g.slotsI(prev?.flapB, flapCount),
        flapV = g.slotsI(prev?.flapV, flapCount), flapRest = g.slotsF(prev?.flapRest, flapCount),
        contactRamp = if (prev == null) contactRamp.copyOf() else g.own(prev.contactRamp, contactRamp),
        bodyX = if (prev == null) body.x.copyOf() else g.own(prev.bodyX, body.x),
        bodyY = if (prev == null) body.y.copyOf() else g.own(prev.bodyY, body.y),
        boneStart = boneStart, boneList = if (keptBones != null) boneList else boneList.copyOf(boneN), memberStart = memberStart, members = members,
        boneQx = qx, boneQy = qy, matchWeight = g.f(prev?.matchWeight, n),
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
        vel = exportVelocity(h, prev?.vel, visc, g),
        drag = exportDrag(h, prev?.drag, edges, pairs, dirty, g),
        momentum = exportChunks().let { (from, to) ->
            MomentumExport(
                // Корни групп ставит начало тика у бодрствующих (у новых частиц — тоже), спящих не читает ни одно ядро.
                outside = g.b(prev?.momentum?.outside, n), parent = prev?.momentum?.parent?.let { g.i(it, n) } ?: tickMomentum.groupRoots(),
                orgFirst = tickMomentum.firstArray.copyOf(organismCount), minArm2 = tickMomentum.minArm2,
                chunkFrom = from, chunkTo = to,
            )
        },
        // Посреди тика ([midTick], вариант Б) вход тика уже на карте и применён (заливка его не берёт): прежний, без сборки
        // списков плавности (у мира, где мышцы двигают каждый тик, — сотни тысяч записей).
        tick = if (midTick && prev != null) prev.tick else exportTickInput(),
        orient = OrientExport(orient, g.slotsI(prev?.orient?.boundOpp, boundCount),
            g.slotsB(prev?.orient?.orientation, boundCount), bonesOn = bonesRigid, on = contacts != null && contactsOn),
    )
}

/** Вход тика для карты (см. TickInputExport): звать после входов тика (PhysicsWorld.stepInputs), до подшагов. */
fun BodyState.exportTickInput(): TickInputExport {
    val slot = constraintBlocks?.triangleSlot ?: error("нет раскладки блоков: мир ещё не собран")
    // Списки — в два прохода (счёт, затем запись в массивы точной длины). Через ArrayList<Int>/<Float> каждое число
    // упаковывалось в объект: 4–5 мс на тик у мира, где мышцы двигают каждый тик (упакованные миры, замер 28.11).
    // Плавность мышцы клетки: связи цепочки ребра получают одно значение (lerpEdgeRange), треугольник — если он рабочий.
    var count = 0
    for (k in 0 until lerpEdgeN) { var c = conOfEdge[lerpEdgeIds[k]]; while (c >= 0) { count++; c = conNextForEdge[c] } }
    val sl = IntArray(count); val sf = FloatArray(count); val st = FloatArray(count)
    var at = 0
    for (k in 0 until lerpEdgeN) {
        var c = conOfEdge[lerpEdgeIds[k]]
        while (c >= 0) { sl[at] = c; sf[at] = lerpEdgeFrom[k]; st[at] = lerpEdgeTo[k]; at++; c = conNextForEdge[c] }
    }
    count = 0
    for (k in 0 until lerpTriN) if (slot[lerpTriIds[k]] in 0 until triCount) count++
    val tw = IntArray(count); val tf = FloatArray(count); val tt = FloatArray(count)
    at = 0
    for (k in 0 until lerpTriN) {
        val w = slot[lerpTriIds[k]]
        if (w !in 0 until triCount) continue
        tw[at] = w; tf[at] = lerpTriFrom[k]; tt[at] = lerpTriTo[k]; at++
    }
    // Дорастание: записи ребра — по его цепочке связей подряд; порванное ребро — целиком мимо (applyGrowthLerp).
    count = 0
    var k = 0
    while (k < growLerpN) {
        val e = growLerpEdge[k]
        var c = if (baked.edgeDead[e]) -1 else conOfEdge[e]
        while (k < growLerpN && growLerpEdge[k] == e) {
            if (c >= 0) { count++; c = conNextForEdge[c] }
            k++
        }
    }
    val gl = IntArray(count); val gf = FloatArray(count); val gt = FloatArray(count)
    at = 0; k = 0
    while (k < growLerpN) {
        val e = growLerpEdge[k]
        var c = if (baked.edgeDead[e]) -1 else conOfEdge[e]
        while (k < growLerpN && growLerpEdge[k] == e) {
            if (c >= 0) { gl[at] = c; gf[at] = growLerpFrom[k]; gt[at] = growLerpTo[k]; at++; c = conNextForEdge[c] }
            k++
        }
    }
    count = 0
    for (q in 0 until growLerpTriN) {
        val id = growLerpTri[q]
        if (slot[id] in 0 until triCount && baked.triAlive[id]) count++
    }
    val gw = IntArray(count); val gwf = FloatArray(count); val gwt = FloatArray(count)
    at = 0
    for (q in 0 until growLerpTriN) {
        val id = growLerpTri[q]
        val w = slot[id]
        if (w !in 0 until triCount || !baked.triAlive[id]) continue
        gw[at] = w; gwf[at] = growLerpTriFrom[q]; gwt[at] = growLerpTriTo[q]; at++
    }
    check(muscleScaleOf.size == muscleActivation.size) { "мышц-кластеров ${muscleActivation.size}, а множителей ${muscleScaleOf.size}" }
    val prev = if (muscleActivationPrev.size == muscleActivation.size) muscleActivationPrev.copyOf() else FloatArray(muscleActivation.size)
    val fibers = fibersOn; val soft = softnessOn
    return TickInputExport(
        scaleLink = sl, scaleLinkFrom = sf, scaleLinkTo = st,
        scaleLinkC2 = if (fibers) FloatArray(sl.size) { conFiberC2[sl[it]] } else FloatArray(0),
        scaleLinkSoft = if (soft) FloatArray(sl.size) { conSoftness[sl[it]] } else FloatArray(0),
        scaleTri = tw, scaleTriFrom = tf, scaleTriTo = tt,
        scaleTriId = IntArray(tw.size) { triId[tw[it]] },
        scaleTriFiber = if (fibers) ByteArray(tw.size) { if (triFiberById[triId[tw[it]]]) 1 else 0 } else ByteArray(0),
        scaleTriSoft = if (soft) FloatArray(tw.size) { triSoftness[tw[it]] } else FloatArray(0),
        growLink = gl, growLinkFrom = gf, growLinkTo = gt,
        growLinkTarget = FloatArray(gl.size) { conGrowTarget[gl[it]] },
        growTri = gw, growTriFrom = gwf, growTriTo = gwt,
        activationPrev = prev, activation = muscleActivation.copyOf(), contraction = muscleContraction,
        fibersOn = fibers, softnessOn = soft,
    )
}

/**
 * Пары «кусок × организм» прошлой выгрузки по кускам (заливка по кускам, 29.11): кусок с теми же границами и без задетых
 * частиц даёт те же пары — их не пересчитывают проходом по частицам куска.
 */
class DragPairsCache {
    internal var count = 0
    internal var from = IntArray(0); internal var to = IntArray(0); internal var start = IntArray(1)
    internal var org = IntArray(0); internal var qFrom = IntArray(0); internal var qTo = IntArray(0)
    /** Пары по организму, собранные с этим кэшем (DragExport.pairOrg): кэш и прежняя выгрузка — об одном и том же. */
    internal var made: IntArray? = null
    /** Кусков, взятых из кэша и пройденных заново, с начала — для отчёта о цене. */
    var reused = 0L; internal set
    var scanned = 0L; internal set
}

/**
 * Пары «кусок × организм» прежней выгрузки [prev] годны для заливки по кускам (30.11): куски те же (их число и границы —
 * значит, и бодрствующие те же), организмов столько же, и у задетых частиц [dirty] организм тот же, что в прежней выгрузке
 * (её организмы по частице fillParticles перепишет уже после). Организм частицы вне задетых сменить нечему: его меняют
 * деление (организмов больше) и новое тело (частиц больше). Кэш [cache] должен быть собран вместе с [prev] (made).
 */
private fun BodyState.dragPairsSame(pc: PassChunks, prev: DragExport, cache: DragPairsCache, dirty: IndexRuns): Boolean {
    if (cache.made !== prev.pairOrg || prev.organismCount != organismCount || prev.organismOf.size < n || cache.count != pc.count) return false
    for (k in 0 until pc.count) {
        val p = pc.partStart[k]
        if (pc.partStart[k + 1] - p != 1 || cache.from[k] != pc.partFrom[p] || cache.to[k] != pc.partTo[p]) return false
    }
    val was = prev.organismOf; val now = organismOf
    var same = true
    dirty.forEach { a, b -> if (same) for (i in a until minOf(b, n)) if (was[i] != now[i]) { same = false; break } }
    return same
}

private fun BodyState.exportDrag(h: Float, prev: DragExport?, edges: StageSteps, cache: DragPairsCache? = null,
                                 dirty: IndexRuns? = null, g: ExportGrowth = ExportGrowth()): DragExport {
    // Пары «кусок × организм» (см. DragExport): куски — те же, что у comSumsSerial.
    val pc = passChunks()
    // Заливка по кускам, куски и организмы задетых частиц те же — пары прежней выгрузки (30.11: у миллиона пересборка пар
    // всего мира на каждую остановку варианта Б была больше половины выгрузки мира посреди тика).
    val pairOrg: IntArray; val pairFrom: IntArray; val pairTo: IntArray; val orgPairStart: IntArray
    if (prev != null && cache != null && dirty != null && dragPairsSame(pc, prev, cache, dirty)) {
        pairOrg = prev.pairOrg; pairFrom = prev.pairFrom; pairTo = prev.pairTo; orgPairStart = prev.orgPairStart
        cache.reused += pc.count
    } else {
        // Пары (организм, от, до) в порядке кусков, в куске — в порядке первой частицы организма; от — первая его частица в
        // куске, до — последняя + 1. Массивами по организму с меткой куска, без словаря и упаковки чисел (~9 мс на заливку
        // мира в 36 тыс. частиц, замер 28.11).
        val seenIn = IntArray(organismCount) { -1 }
        val slotOf = IntArray(organismCount)
        var qOrg = IntArray(64); var qFrom = IntArray(64); var qTo = IntArray(64); var qN = 0
        // Заливка по кускам ([dirty] — задетые частицы): кусок с прежними границами и без задетых частиц — пары из [cache].
        val runs = dirtyArray(dirty)
        var old = 0; var run = 0
        val chunkStart = IntArray(pc.count + 1)
        for (k in 0 until pc.count) {
            check(pc.partStart[k + 1] - pc.partStart[k] == 1) { "кусок из нескольких частей (острова): выгрузка — только мира целиком" }
            chunkStart[k] = qN
            val p = pc.partStart[k]
            val from = pc.partFrom[p]; val to = pc.partTo[p]
            if (cache != null && runs != null) {
                while (old < cache.count && cache.from[old] < from) old++
                while (2 * run < runs.size && runs[2 * run + 1] <= from) run++
                val clean = 2 * run >= runs.size || runs[2 * run] >= to
                if (clean && old < cache.count && cache.from[old] == from && cache.to[old] == to) {
                    for (q in cache.start[old] until cache.start[old + 1]) {
                        if (qN == qOrg.size) { qOrg = qOrg.copyOf(2 * qN); qFrom = qFrom.copyOf(2 * qN); qTo = qTo.copyOf(2 * qN) }
                        qOrg[qN] = cache.org[q]; qFrom[qN] = cache.qFrom[q]; qTo[qN] = cache.qTo[q]; qN++
                    }
                    cache.reused++
                    continue
                }
            }
            if (cache != null) cache.scanned++
            for (i in from until to) {
                val o = organismOf[i]
                check(o in 0 until organismCount) { "бодрствующая частица $i без организма ($o)" }
                if (seenIn[o] == k) { qTo[slotOf[o]] = i + 1; continue }
                if (qN == qOrg.size) { qOrg = qOrg.copyOf(2 * qN); qFrom = qFrom.copyOf(2 * qN); qTo = qTo.copyOf(2 * qN) }
                seenIn[o] = k; slotOf[o] = qN
                qOrg[qN] = o; qFrom[qN] = i; qTo[qN] = i + 1; qN++
            }
        }
        chunkStart[pc.count] = qN
        if (cache != null) {
            cache.count = pc.count
            cache.from = IntArray(pc.count) { pc.partFrom[pc.partStart[it]] }; cache.to = IntArray(pc.count) { pc.partTo[pc.partStart[it]] }
            cache.start = chunkStart; cache.org = qOrg.copyOf(qN); cache.qFrom = qFrom.copyOf(qN); cache.qTo = qTo.copyOf(qN)
        }
        // Устойчиво по организму (у организма — в порядке кусков): раскладкой подсчётом.
        orgPairStart = IntArray(organismCount + 1)
        for (q in 0 until qN) orgPairStart[qOrg[q] + 1]++
        for (o in 0 until organismCount) orgPairStart[o + 1] += orgPairStart[o]
        pairOrg = IntArray(qN); pairFrom = IntArray(qN); pairTo = IntArray(qN)
        val fill = orgPairStart.copyOf()
        for (q in 0 until qN) { val at = fill[qOrg[q]]++; pairOrg[at] = qOrg[q]; pairFrom[at] = qFrom[q]; pairTo[at] = qTo[q] }
        if (cache != null) cache.made = pairOrg
    }
    val hTick = h * SUBSTEPS // как в solveSubsteps: applyNormalDrag(h * SUBSTEPS)
    // Доли запаса — те же выражения, что в applyNormalDrag.
    var kd = FLOW_DECAY * hTick
    if (kd > 1.0f) kd = 1.0f
    var kf = FLOW_ENTRAIN * hTick
    val limit = 0.9f / (1.0f + FLOW_MASS)
    if (kf > limit) kf = limit
    val calm = sleep.calmTicks
    return DragExport(
        dragOn = !dbgDragOff, flowOn = FLOW_ENTRAIN > 0.0f && FLOW_MASS > 0.0f, calmOn = calm.isNotEmpty(),
        organismCount = organismCount,
        // По частице — у прежней выгрузки (заливка по кускам; новое тело — выросшие) или новые: их заполняет fillParticles.
        organismOf = g.i(prev?.organismOf, n), tickJitterX = g.f(prev?.tickJitterX, n),
        tickJitterY = g.f(prev?.tickJitterY, n),
        sleepAnchorX = g.f(prev?.sleepAnchorX, n), sleepAnchorY = g.f(prev?.sleepAnchorY, n),
        organismMass = organismMass.copyOf(organismCount), flowVX = flowVX.copyOf(organismCount),
        flowVY = flowVY.copyOf(organismCount),
        calmZero = ByteArray(organismCount) { if (calm.isNotEmpty() && calm[it] == 0) 1 else 0 },
        pairOrg = pairOrg, pairFrom = pairFrom, pairTo = pairTo, orgPairStart = orgPairStart,
        // Рёбра контура по местам с запасом — их заполняет fillEdgeSlots.
        edges = edges, boundA = g.slotsI(prev?.boundA, boundCount), boundB = g.slotsI(prev?.boundB, boundCount),
        invDt = 1.0f / DT, hTick = hTick, kf = kf, kd = kd, flowMass = FLOW_MASS,
        normalDrag = environment.normalDrag, normalDragQ = environment.normalDragQuadratic, tangentDrag = tangentDrag,
    )
}

private fun BodyState.exportVelocity(h: Float, prev: VelocityExport?, viscosity: StageSteps, g: ExportGrowth = ExportGrowth()): VelocityExport {
    val gripOn = gripCountNow() > 0
    val hTick = h * SUBSTEPS // как в solveSubsteps: velocityPassAfter(..., h * SUBSTEPS), applyViscosity(h * SUBSTEPS)
    var keep = 1.0f - environment.mediumDrag * hTick
    if (keep < 0.0f) keep = 0.0f
    var viscK = VISCOSITY * hTick
    if (viscK > 0.5f) viscK = 0.5f
    val maxV = MAX_SPEED_CELLS_PER_TICK * linkScale / DT
    return VelocityExport(
        // По частице — у прежней выгрузки (заливка по кускам; новое тело — выросшие) или новые: их заполняет fillParticles.
        awake = g.b(prev?.awake, n), dragScale = g.f(prev?.dragScale, n),
        cellGrip = g.f(prev?.cellGrip, n), cellHomeCompliance = g.f(prev?.cellHomeCompliance, n),
        cellHomeX = g.f(prev?.cellHomeX, n), cellHomeY = g.f(prev?.cellHomeY, n),
        beforeX = g.f(prev?.beforeX, n), beforeY = g.f(prev?.beforeY, n),
        targetX = g.d(prev?.targetX, n), targetY = g.d(prev?.targetY, n), targetL = g.d(prev?.targetL, n),
        viscosity = viscosity,
        gripOn = gripOn, clampOn = !dbgNoClamp, mediumOn = !dbgIsoDragOff, gravityOn = environment.gravityY != 0.0f,
        invH = 1.0f / h, maxV = maxV, maxV2 = maxV * maxV, gravityDv = environment.gravityY * h,
        keep = keep, dragHTick = environment.mediumDrag * hTick, viscK = viscK,
    )
}

/** Связи набора [b] в порядке обхода вязкости (applyViscosity, viscousLinksOf): по списку набора, без пустых мест. */
private fun viscOrder(layout: ConstraintBlocks, b: Int): IntArray {
    val list = layout.links
    return liveItems(list.items, list.start[b], list.count[b])
}

/** Номера [items] с [from] по [from] + [count] без пустых мест (< 0), по порядку — без упаковки чисел в объекты. */
private fun liveItems(items: IntArray, from: Int, count: Int): IntArray {
    var m = 0
    for (i in from until from + count) if (items[i] >= 0) m++
    val out = IntArray(m)
    var at = 0
    for (i in from until from + count) { val v = items[i]; if (v >= 0) out[at++] = v }
    return out
}

/** Связи набора [b] в порядке решателя (solveBlockLinks): по цветам или по списку, без пустых мест. */
private fun BodyState.linkOrder(layout: ConstraintBlocks, b: Int): IntArray {
    val list = layout.links; val from = list.start[b]
    if (colorOrderOn) { val ids = coloredLinks(layout, b); return ids.copyOfRange(from, from + list.colorCount[b]) }
    return liveItems(list.items, from, list.count[b])
}

/** Площади набора [b] в порядке решателя (solveBlockAreas). */
private fun BodyState.areaOrder(layout: ConstraintBlocks, b: Int): IntArray {
    val list = layout.areas; val from = list.start[b]
    if (colorOrderOn) { val ids = coloredAreas(layout, b); return ids.copyOfRange(from, from + list.colorCount[b]) }
    return liveItems(list.items, from, list.count[b])
}

/** Изгибы или створки набора [b] в порядке решателя: по цветам ([colored]) или по связному списку набора. */
private inline fun listOrder(index: BlockIndex, b: Int, colorOn: Boolean, colored: () -> IntArray): IntArray {
    if (colorOn) { val ids = colored(); return ids.copyOf(index.colorCount[b]) }
    return index.dense(b).copyOf(index.denseCount[b])
}

/** Шаги стадии по всем наборам: номера набора — в порядке [order]. */
/**
 * Кэш планов шагов выгрузки по наборам (кусок 28, задача «без пересборок мира»). Шаги набора зависят только от его списка
 * (состав и порядок; при порядке по цветам — раскраска, а её Kotlin считает по одному набору: маска цветов на входе и на
 * выходе нулевая) и от концов ограничений, которые при жизни ограничения не меняются (перенос записи — тоже смена
 * набора). Kotlin двигает версию набора (bucketVersion) на любой смене его состава или порядка, поэтому набор с прежней
 * версией берёт шаги отсюда, без подсчёта уровней. Смена раскладки — новый объект списка или порядка по цветам — кэш
 * заново целиком. Дописанное тело (layoutVersion, 29.11): новые наборы и номера швов сдвинуты — кэш переносит планы швов
 * на новые номера по журналу сдвигов раскладки (ConstraintBlocks.shiftsSince) с версией + 1, как сдвигает их Kotlin; без
 * журнала версия по номеру набора после сдвига могла бы случайно совпасть с версией прежнего набора с этим номером.
 */
class StepsCache {
    private var list: Any? = null
    private var layoutVersion = -1
    private var colors = false
    internal var version = IntArray(0); private set
    internal var levels = arrayOfNulls<IntArray>(0); private set
    internal var items = arrayOfNulls<IntArray>(0); private set
    /** Наборов, взятых из кэша и посчитанных заново, с начала — для отчёта о цене выгрузки. */
    var reused = 0L; internal set
    var built = 0L; internal set

    /**
     * Кэш под список [list] раскладки версии [layoutVersion] из [buckets] наборов; другой — заново пустой. Та же раскладка с
     * дописанными телами — планы переезжают по сдвигам [shifts] (от прежней версии; ConstraintBlocks.shiftsSince).
     */
    internal fun prepare(list: Any, layoutVersion: Int, colors: Boolean, buckets: Int, shifts: ((Int) -> IntArray?)? = null) {
        if (this.list === list && this.layoutVersion == layoutVersion && this.colors == colors && levels.size == buckets) return
        if (this.list === list && this.colors == colors && layoutVersion > this.layoutVersion) {
            val log = shifts?.invoke(this.layoutVersion)
            if (log != null && applyShifts(log) && levels.size == buckets) { this.layoutVersion = layoutVersion; return }
        }
        this.list = list; this.layoutVersion = layoutVersion; this.colors = colors
        version = IntArray(buckets); levels = arrayOfNulls(buckets); items = arrayOfNulls(buckets)
    }

    /** Сдвиги наборов (по четыре числа: oldSeam, oldBuckets, delta, newBuckets) — те же переносы, что у ConstraintBlocks. */
    private fun applyShifts(log: IntArray): Boolean {
        for (k in 0 until log.size / 4) {
            val oldSeam = log[4 * k]; val oldBuckets = log[4 * k + 1]; val delta = log[4 * k + 2]; val newBuckets = log[4 * k + 3]
            if (levels.size != oldBuckets) return false
            version = shiftVersions(version, oldSeam, oldBuckets, delta, newBuckets)
            levels = shiftPlans(levels, oldSeam, oldBuckets, delta, newBuckets)
            items = shiftPlans(items, oldSeam, oldBuckets, delta, newBuckets)
        }
        return true
    }
}

/**
 * Версии наборов после сдвига швов [oldSeam, oldBuckets) на [delta] (ConstraintBlocks.appendParticles): у переехавшего — его
 * версия + 1, как у Kotlin (shiftBuckets: версия растёт на 1 только у переехавших при delta > 0), у освободившихся и новых —
 * −1 (такой версии у Kotlin нет: план заново). Для кэшей планов по номеру набора — у выгрузки и на карте.
 */
fun shiftVersions(v: IntArray, oldSeam: Int, oldBuckets: Int, delta: Int, newBuckets: Int): IntArray {
    val r = v.copyOf(newBuckets)
    for (b in oldBuckets until newBuckets) r[b] = -1
    if (delta > 0) for (b in oldBuckets - 1 downTo oldSeam) { r[b + delta] = v[b] + 1; r[b] = -1 }
    return r
}

/** Планы по номеру набора после того же сдвига: переехавшие — на новые номера, освободившиеся и новые — пусто. */
fun <T> shiftPlans(a: Array<T?>, oldSeam: Int, oldBuckets: Int, delta: Int, newBuckets: Int): Array<T?> {
    val r = a.copyOf(newBuckets)
    for (b in oldBuckets until newBuckets) r[b] = null
    if (delta > 0) for (b in oldBuckets - 1 downTo oldSeam) { r[b + delta] = a[b]; r[b] = null }
    return r
}

/** Кэши планов шагов выгрузки по стадиям (кусок 28): держит устройство тика между выгрузками. */
class SubstepExportCache {
    val links = StepsCache(); val areas = StepsCache(); val bends = StepsCache(); val flaps = StepsCache(); val viscosity = StepsCache()
    /** Рёбра контура по наборам: среда (два конца ребра) и ориентация (ещё и внутренняя вершина) — заливка по кускам, 29.11. */
    val edges = StepsCache(); val orient = StepsCache()
    /** Пары «кусок × организм» среды прошлой выгрузки по кускам (заливка по кускам пересчитывает только задетые куски). */
    val dragPairs = DragPairsCache()
    /** Рабочие массивы построителя шагов — одни на все стадии и выгрузки (StepsScratch). */
    internal val scratch = StepsScratch()
    /** Наборов из кэша и посчитанных заново — по всем стадиям. */
    val reused: Long get() = links.reused + areas.reused + bends.reused + flaps.reused + viscosity.reused + edges.reused + orient.reused
    val built: Long get() = links.built + areas.built + bends.built + flaps.built + viscosity.built + edges.built + orient.built

    /** Кэш стадии [stage] (PLAN_*). */
    fun stage(stage: Int): StepsCache = when (stage) {
        PLAN_LINKS -> links; PLAN_AREAS -> areas; PLAN_BENDS -> bends; PLAN_FLAPS -> flaps; PLAN_VISC -> viscosity
        PLAN_EDGES -> edges; else -> orient
    }
}

// Стадии с планами шагов по наборам (заливка по кускам, 29.11): связи, площади, изгибы, створки, вязкость, рёбра контура
// для среды и для ориентации. Номера — у планов на карте (PlanPool в physics-cuda).
const val PLAN_LINKS = 0
const val PLAN_AREAS = 1
const val PLAN_BENDS = 2
const val PLAN_FLAPS = 3
const val PLAN_VISC = 4
const val PLAN_EDGES = 5
const val PLAN_ORIENT = 6
const val PLAN_STAGES = 7

/**
 * Версии наборов стадии [stage] у Kotlin (bucketVersion её списка): набор сменил версию — у него может быть другой план.
 * Список стадии — тот же объект, пока не сменилась раскладка ([planLayoutKey]).
 */
fun BodyState.stageVersions(stage: Int): IntArray {
    val layout = constraintBlocks ?: error("нет раскладки блоков: мир ещё не собран")
    return when (stage) {
        PLAN_LINKS, PLAN_VISC -> layout.links.bucketVersion
        PLAN_AREAS -> layout.areas.bucketVersion
        PLAN_BENDS -> layout.bends.bucketVersion
        PLAN_FLAPS -> layout.flaps.bucketVersion
        else -> layout.edges.bucketVersion
    }
}

/**
 * Раскладка планов: другой объект раскладки, layoutVersion или порядок по цветам — планы по наборам на карте заново целиком:
 * версия набора по номеру после сдвига швов может совпасть с чужой.
 */
fun BodyState.planLayout(): Any? = constraintBlocks
fun BodyState.planLayoutVersion(): Int = constraintBlocks?.layoutVersion ?: -1

/**
 * Сдвиги наборов раскладки от версии [from] (дописанные тела, ConstraintBlocks.shiftsSince): по четыре числа на тело —
 * oldSeam, oldBuckets, delta, newBuckets; null — неизвестно (раскладка другая): планы на карте заново целиком.
 */
fun BodyState.planShifts(from: Int): IntArray? = constraintBlocks?.shiftsSince(from)
fun BodyState.planBuckets(): Int = constraintBlocks?.buckets ?: 0

/**
 * План набора [b] стадии [stage] (PLAN_*): уровни — начала шагов от начала набора — и номера ограничений по шагам; через
 * кэш выгрузки [cache] (тот же построитель, что у exportSubstep: план совпадает с отрезком набора в StageSteps выгрузки
 * целиком). Для заливки по кускам: набор с новой версией.
 */
fun BodyState.stagePlan(stage: Int, b: Int, cache: SubstepExportCache): Pair<IntArray, IntArray> {
    val layout = constraintBlocks ?: error("нет раскладки блоков: мир ещё не собран")
    val buckets = layout.buckets; val lv = layout.layoutVersion; val co = colorOrderOn
    val sc = cache.scratch
    return when (stage) {
        PLAN_LINKS -> stepsOver(layout, sc) { linkOrder(layout, it) }
            .planCached(b, conA, conB, null, cache.links.also { it.prepare(layout.links, lv, co, buckets, layout::shiftsSince) }, layout.links.bucketVersion)
        PLAN_AREAS -> stepsOver(layout, sc) { areaOrder(layout, it) }
            .planCached(b, triA, triB, triC, cache.areas.also { it.prepare(layout.areas, lv, co, buckets, layout::shiftsSince) }, layout.areas.bucketVersion)
        PLAN_BENDS -> stepsOver(layout, sc) { listOrder(layout.bends, it, colorOrderOn) { coloredBends(layout, it) } }
            .planCached(b, bendA, bendB, null, cache.bends.also { it.prepare(layout.bends, lv, co, buckets, layout::shiftsSince) }, layout.bends.bucketVersion)
        PLAN_FLAPS -> stepsOver(layout, sc) { listOrder(layout.flaps, it, colorOrderOn) { coloredFlaps(layout, it) } }
            .planCached(b, flapA, flapB, flapV, cache.flaps.also { it.prepare(layout.flaps, lv, co, buckets, layout::shiftsSince) }, layout.flaps.bucketVersion)
        PLAN_VISC -> stepsOver(layout, sc) { viscOrder(layout, it) }
            .planCached(b, conA, conB, null, cache.viscosity.also { it.prepare(layout.links, lv, false, buckets, layout::shiftsSince) }, layout.links.bucketVersion)
        PLAN_EDGES -> stepsOver(layout, sc) { layout.edges.dense(it).copyOf(layout.edges.denseCount[it]) }
            .planCached(b, boundA, boundB, null, cache.edges.also { it.prepare(layout.edges, lv, false, buckets, layout::shiftsSince) }, layout.edges.bucketVersion)
        else -> stepsOver(layout, sc) { layout.edges.dense(it).copyOf(layout.edges.denseCount[it]) }
            .planCached(b, boundA, boundB, boundOpp, cache.orient.also { it.prepare(layout.edges, lv, false, buckets, layout::shiftsSince) }, layout.edges.bucketVersion)
    }
}

/**
 * Рабочие массивы построителя шагов по частице: уровень, на котором частица встретилась последней, и метка набора, в котором
 * это было. Метка у каждого посчитанного набора своя (растущий счётчик), поэтому массивы не чистятся между наборами, стадиями
 * и выгрузками. Прежде каждая стадия каждой выгрузки заводила два массива на всё число частиц (семь стадий — 14 массивов
 * по n на событие), даже когда все наборы брались из кэша.
 */
internal class StepsScratch {
    var lastLevel = IntArray(0); private set
    var stamp = IntArray(0); private set
    private var tag = 0

    /** Массивы не меньше [n] частиц и новая метка набора. */
    fun next(n: Int): Int {
        if (stamp.size < n || tag == Int.MAX_VALUE) {
            val cap = maxOf(n, stamp.size)
            lastLevel = IntArray(cap); stamp = IntArray(cap) { -1 }; tag = 0
        }
        return tag++
    }
}

private class StepsBuilder(val n: Int, val buckets: Int, val order: (Int) -> IntArray, val scratch: StepsScratch? = null) {
    /**
     * Частицы ограничения id — [pa][id], [pb][id] и третья [pc][id], если [pc] есть и pc[id] >= 0. Одна небольшая функция
     * на все стадии (не встраиваемая, без лямбды на элемент): так её быстро компилирует JIT — встроенная в огромную
     * exportSubstep, выгрузка мира в 142 тыс. частиц шла ~230 мс (замер 28.11, заливка после каждого события).
     * С [cache] (и версиями наборов [versions]) набор с прежней версией берёт шаги из кэша (кусок 28).
     */
    fun build(pa: IntArray, pb: IntArray, pc: IntArray? = null, cache: StepsCache? = null, versions: IntArray? = null): StageSteps {
        // Без общих рабочих массивов (сверки без устройства) — свои на этот вызов, заводятся при первом наборе не из кэша.
        val sc = scratch ?: StepsScratch()
        val bucketGroup = IntArray(buckets + 1)
        // Растущие массивы без упаковки чисел и раскладка набора по уровням подсчётом, а не перебор набора на каждый
        // уровень: у вязкости в порядке списка уровней сотни, и перебор стоил 23.6 мс из 103 мс выгрузки мира в 36 тыс.
        // частиц (с подсчётом — 2.5 мс; связи и площади 46 → 34 мс; замер 28.11 — выгрузка идёт при каждой заливке).
        var starts = IntArray(256); var startN = 0
        var items = IntArray(1024); var itemN = 0
        for (b in 0 until buckets) {
            bucketGroup[b] = startN
            if (cache != null) {
                val lv = cache.levels[b]
                if (lv != null && cache.version[b] == versions!![b]) {
                    // Набор не менялся с прошлой выгрузки: его шаги — из кэша (начала шагов — от начала набора).
                    val its = cache.items[b]!!
                    if (starts.size < startN + lv.size + 1) starts = starts.copyOf(maxOf(startN + lv.size + 1, 2 * starts.size))
                    for (l in lv.indices) starts[startN++] = itemN + lv[l]
                    if (items.size < itemN + its.size) items = items.copyOf(maxOf(itemN + its.size, 2 * items.size))
                    System.arraycopy(its, 0, items, itemN, its.size)
                    itemN += its.size
                    cache.reused++
                    continue
                }
            }
            val built = planOne(b, pa, pb, pc, sc, cache, versions)
            val lv = built.first; val its = built.second
            if (starts.size < startN + lv.size + 1) starts = starts.copyOf(maxOf(startN + lv.size + 1, 2 * starts.size))
            for (l in lv.indices) starts[startN++] = itemN + lv[l]
            if (items.size < itemN + its.size) items = items.copyOf(maxOf(itemN + its.size, 2 * items.size))
            System.arraycopy(its, 0, items, itemN, its.size)
            itemN += its.size
        }
        bucketGroup[buckets] = startN
        if (starts.size < startN + 1) starts = starts.copyOf(startN + 1)
        starts[startN++] = itemN
        return StageSteps(bucketGroup, starts.copyOf(startN), items.copyOf(itemN))
    }

    private var levelOf = IntArray(64)
    private var levelAt = IntArray(16)

    /**
     * Шаги набора [b] заново: уровни (начала шагов от начала набора) и номера по шагам; с [cache] — и в кэш с версией набора.
     * Одна правда для выгрузки целиком ([build]) и для заливки по кускам ([BodyState.stagePlan]).
     */
    fun planOne(b: Int, pa: IntArray, pb: IntArray, pc: IntArray?, sc: StepsScratch, cache: StepsCache?, versions: IntArray?): Pair<IntArray, IntArray> {
        val parts = IntArray(4)
        val ids = order(b)
        if (levelOf.size < ids.size) levelOf = IntArray(maxOf(ids.size, 2 * levelOf.size))
        var levels = 0
        val tag = sc.next(n)
        val stamp = sc.stamp; val lastLevel = sc.lastLevel
        for (k in ids.indices) {
            val id = ids[k]
            parts[0] = pa[id]; parts[1] = pb[id]
            var p = 2
            if (pc != null) { val v = pc[id]; if (v >= 0) { parts[2] = v; p = 3 } }
            var level = 0
            for (q in 0 until p) { val v = parts[q]; if (stamp[v] == tag) level = maxOf(level, lastLevel[v] + 1) }
            for (q in 0 until p) { val v = parts[q]; stamp[v] = tag; lastLevel[v] = level }
            levelOf[k] = level
            if (level + 1 > levels) levels = level + 1
        }
        // Устойчиво по уровню: внутри шага — порядок решателя.
        if (levelAt.size < levels + 1) levelAt = IntArray(maxOf(levels + 1, 2 * levelAt.size))
        levelAt.fill(0, 0, levels + 1)
        for (k in ids.indices) levelAt[levelOf[k] + 1]++
        for (l in 0 until levels) levelAt[l + 1] += levelAt[l]
        val lv = IntArray(levels) { levelAt[it] }
        val its = IntArray(ids.size)
        for (k in ids.indices) { val l = levelOf[k]; its[levelAt[l]] = ids[k]; levelAt[l]++ }
        if (cache != null) {
            cache.levels[b] = lv; cache.items[b] = its
            cache.version[b] = versions!![b]
            cache.built++
        }
        return lv to its
    }

    /**
     * План набора [b] через кэш [cache] (обязателен): с прежней версией набора — из кэша, иначе заново ([planOne]). Для
     * заливки по кускам: набор, у которого версия сменилась, получает тот же план, что дала бы выгрузка целиком.
     */
    fun planCached(b: Int, pa: IntArray, pb: IntArray, pc: IntArray?, cache: StepsCache, versions: IntArray): Pair<IntArray, IntArray> {
        val lv = cache.levels[b]
        if (lv != null && cache.version[b] == versions[b]) { cache.reused++; return lv to cache.items[b]!! }
        return planOne(b, pa, pb, pc, scratch ?: StepsScratch(), cache, versions)
    }
}

private fun BodyState.stepsOver(layout: ConstraintBlocks, scratch: StepsScratch? = null, order: (Int) -> IntArray) =
    StepsBuilder(n, layout.buckets, order, scratch)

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
 * Обход блоков подшага целиком, как в solveSubsteps: solveBlockedIteration с интегрированием (общий проход пределов —
 * внутри, если есть швы), липучки (временные связи, мир без островов), затем общий проход ещё раз, если есть липучки или
 * нет швов. Направление обхода связей (sweepBackwards) и медленный подшаг (slowConstraintsNow) ставит вызывающий.
 */
fun BodyState.blockIterationReference(h: Float) {
    solveBlockedIteration(h, integrate = true)
    solveJoints(h)
    if (jointActiveN > 0 || constraintBlocks?.hasSeams() != true) solveLinkMaxLength()
}

/** Быстрый ли проход скоростей на подшаге [step] — тот же выбор, что в solveSubsteps. */
fun BodyState.velocityFastNow(step: Int): Boolean = step != SUBSTEPS - 1 && velocityFastAllowed()

/**
 * Начало скоростей подшага, как в solveSubsteps: восстановление скоростей (со снимком для учёта импульса), хватка и
 * гравитация — или быстрый проход ([fast]). Касаний на карте ещё нет: эталон требует, чтобы их не было в списке подшага
 * (выключены или ни одного), иначе быстрый проход доделывал бы частицы касаний. Тяги мышью на карте тоже нет.
 */
fun BodyState.velocityBeginReference(h: Float, fast: Boolean) {
    check(!contactsOn || (contacts?.contactCount ?: 0) == 0) { "эталон скоростей — без касаний в списке подшага" }
    check(dragId < 0) { "тяга мышью на карту не перенесена" }
    if (fast) { markVelocityTouched(); velocityPassFast(h) } else { velocityPassBefore(h); applyGrip(h); applyGravity(h) }
}

/** Конец скоростей подшага: проход после редких стадий (отскок от пола, среда на последнем, учёт импульса, потолок). */
fun BodyState.velocityEndReference(h: Float, fast: Boolean, lastStep: Boolean) {
    if (fast) finishVelocityTouched() else velocityPassAfter(lastStep, h * SUBSTEPS)
}

/** Вязкость последнего подшага (раз в тик), как в solveSubsteps. */
fun BodyState.viscosityReference(h: Float) = applyViscosity(h * SUBSTEPS)

/** Начало тика: положения бодрствующих частиц для средней скорости за тик (beginTickMotion), как в solveTick. */
fun BodyState.tickMotionReference() = beginTickMotion()

/** Сопротивление среды последнего подшага, как в solveSubsteps: дрожь снята, applyNormalDrag(h · SUBSTEPS), дрожь возвращена. */
fun BodyState.normalDragReference(h: Float) { removeTickJitter(); applyNormalDrag(h * SUBSTEPS); restoreTickJitter() }

/** Состояние сопротивления среды для сверки с картой (копии): по частице и по организму. */
class DragSnapshot(val tickJitterX: FloatArray, val tickJitterY: FloatArray, val sleepAnchorX: FloatArray,
                   val sleepAnchorY: FloatArray, val orgSleepDrift2: FloatArray, val flowVX: FloatArray, val flowVY: FloatArray,
                   val comAccX: FloatArray, val comAccY: FloatArray)

fun BodyState.dragSnapshot(): DragSnapshot {
    fun take(a: FloatArray, size: Int) = if (a.size >= size) a.copyOf(size) else FloatArray(size) { if (it < a.size) a[it] else 0.0f }
    val m = organismCount
    return DragSnapshot(take(tickJitterX, n), take(tickJitterY, n), take(sleepAnchorX, n), take(sleepAnchorY, n),
        take(orgSleepDrift2, m), flowVX.copyOf(m), flowVY.copyOf(m), comAccX.copyOf(m), comAccY.copyOf(m))
}

/** Учёт импульса за тик для сверки с картой (копии). */
class MomentumSnapshot(val beforeX: FloatArray, val beforeY: FloatArray, val targetX: DoubleArray, val targetY: DoubleArray,
                       val targetL: DoubleArray, val blocked: BooleanArray, val parent: IntArray)

fun BodyState.momentumSnapshot(): MomentumSnapshot {
    val tm = tickMomentum
    return MomentumSnapshot(tm.beforeX.copyOf(n), tm.beforeY.copyOf(n), tm.targetX.copyOf(n), tm.targetY.copyOf(n),
        tm.targetL.copyOf(n), tm.blocked.copyOf(n), tm.parentArray.copyOf(n))
}

/** Начало учёта импульса за тик, как в solveTick (после beginTickMotion): группы и цели, слияние групп липучками. */
fun BodyState.momentumBeginReference() {
    if (!cancelSpinOn) return
    prepareAwakeSpans(); momentumBegin()
    noteJointsMomentum()
}

/** Снятие импульса в конце тика и потолок скорости, как в solveSubsteps на последнем подшаге (после velocityPassAfter). */
fun BodyState.momentumCancelReference() {
    if (!cancelSpinOn) return
    momentumCancel(); clampSpeed()
}

/** Начало подшага [step], как в solveSubsteps: активация мышц-кластеров, плавность мышц клеток и дорастания. */
fun BodyState.substepLerpsReference(step: Int) {
    updateMuscleScale((step + 1).toFloat() / SUBSTEPS)
    applyCellScaleLerp(step, SUBSTEPS)
    applyGrowthLerp(step, SUBSTEPS)
}

/** Номер структуры мира: меняется с каждым событием топологии (рождение, разрыв) — тогда карте нужна полная заливка. */
fun BodyState.structureStamp(): Int = structureVersion

/** Касания подшага [step], как в solveSubsteps: та же функция решателя (solveContactStage). */
fun BodyState.contactStageReference(step: Int, h: Float) = solveContactStage(step, h)

/**
 * Ловушка сверки касаний на карте (BodyState.dbgContactHook), точки подшага [step]: в подготовке касаний до обновления
 * списка пар и после него (до CCD), перед отметкой касаний в учёте импульса (подготовка прошла), до и после solveContacts, в конце скоростей
 * (после velocityPassAfter / finishVelocityTouched, до снятия импульса) и после снятия импульса с потолком скорости
 * (последний подшаг тика).
 */
interface ContactSolveHook {
    fun beforePairs(state: BodyState, step: Int)
    fun beforeCcd(state: BodyState, step: Int)
    fun beforeNote(state: BodyState, step: Int)
    fun before(state: BodyState, step: Int)
    fun after(state: BodyState, step: Int)
    fun afterVelocities(state: BodyState, step: Int)
    fun afterCancel(state: BodyState, step: Int)
}

/** Корни групп учёта импульса, какими их сделает конец тика (TickMomentum.groupRoots) — для сверки посреди тика. */
fun BodyState.momentumGroupRoots(): IntArray = tickMomentum.groupRoots()

/**
 * Итог CCD подшага у Kotlin (после подготовки касаний): клетки, глубокие уже с начала подшага (startDeep — множество, в
 * порядке первой встречи), и число обрезанных клеток (lastToiClamps).
 */
fun BodyState.ccdResult(): Pair<IntArray, Int> {
    val ct = contacts ?: error("нет касаний")
    return ct.startDeep.ids.copyOf(ct.startDeep.count) to ct.lastToiClamps
}

/**
 * КАСАНИЯ ПОДШАГА ДЛЯ РЕШЕНИЯ НА КАРТЕ (кусок 5в): список после подготовки (prepareContactStage — пары, CCD, сборка, массы
 * костей) и всё, что читает позиционный проход solveContacts, с упорами в неподвижное (их проходы — кусок 5к).
 */
class ContactExport(
    val count: Int,
    val cI: IntArray, val cJ: IntArray, val nx: FloatArray, val ny: FloatArray, val rr: FloatArray,
    val lamTot: FloatArray, val lamInit: FloatArray, val kind: ByteArray, val bone: ByteArray,
    /** Направление обхода до переключения в solveContacts и само переключение (CT_SWEEP_FLIP). */
    val backwards: Boolean, val sweepFlip: Boolean,
    /** Гибель от глубокого касания: включена, порог в долях радиуса касания; неуязвимые клетки; глубокие с начала подшага. */
    val killOn: Boolean, val killDepth: Float, val immune: ByteArray, val startDeep: IntArray,
    /** Радиус касания по частице; ключ организма частицы для счёта касаний кости (organismOf касаний или сама частица). */
    val contactRadius: FloatArray, val orgKey: IntArray,
    /** Кости касаний (bindBones): есть ли; массы, центры, моменты кластеров у Kotlin после updateBones. */
    val bonesOn: Boolean, val boneM: FloatArray, val boneCx: FloatArray, val boneCy: FloatArray, val boneI: FloatArray,
    val minBoneArm2: Float,
    /** Потолок поправки за подшаг, частота пары и податливость (если частота не задана). */
    val cap: Float, val omegaPair: Float, val compliance: Float,
    /** Давление касаний по частице за тик (копится до конца тика) и число толчков; копить ли вообще. */
    val pressureOn: Boolean, val pressure: FloatArray, val pressureN: IntArray,
    /** Упоров в неподвижное в списке (KIND_FIXED) — для сверки их числа на карте. */
    val fixedCount: Int,
    /** Скорость сближения пары, снятая при сборке (cVn), и доля отскока (restitution) — для отскока (кусок 5г). */
    val vn: FloatArray, val restitution: Float,
    /** Пробитых рёбер этого подшага (подготовка нашла): их разрыв — событие топологии. */
    val pierceN: Int,
)

/**
 * Список касаний подшага для карты: звать из ловушки сверки (ContactSolveHook.before), до solveContacts. [chain] — для
 * цепочки тика (кусок 7, между тиками): кости касаниям привязывает каждый подшаг (bindBones), поэтому «есть ли кости» —
 * по самому миру (bonesRigid), а не по последней привязке (у свежего мира её ещё не было).
 */
fun BodyState.exportContacts(chain: Boolean = false): ContactExport {
    val ct = contacts ?: error("нет касаний")
    check(!ct.abLegacy) { "старый закон касаний (abLegacy) на карту не перенесён" }
    if (chain) {
        // Цепочке список касаний Kotlin не нужен (она собирает свой): только по частице и малое (chainContacts).
        val stamp = ct.immuneStamp; val pr = ct.pressure; val pn = ct.pressureN; val org = ct.organismOf
        return chainContacts(ByteArray(n) { if (it < stamp.size && stamp[it] == ct.immuneNow) 1 else 0 },
            FloatArray(n) { ct.contactRadiusOf(it) }, IntArray(n) { org?.get(it) ?: it },
            if (pr != null) pr.copyOf(n) else FloatArray(0), if (pn != null) pn.copyOf(n) else IntArray(0))
    }
    val m = ct.cN
    val bo = ct.boneOf
    val nb = rigidBones.size
    fun bones(a: FloatArray) = FloatArray(nb) { if (it < a.size) a[it] else 0.0f }
    val stamp = ct.immuneStamp
    val pr = ct.pressure; val pn = ct.pressureN
    val org = ct.organismOf
    var fixed = 0
    for (c in 0 until m) if (ct.cFixed[c] == BoundaryContacts.KIND_FIXED) fixed++
    return ContactExport(
        count = m, cI = ct.cI.copyOf(m), cJ = ct.cJ.copyOf(m), nx = ct.cNx.copyOf(m), ny = ct.cNy.copyOf(m),
        rr = ct.cRR.copyOf(m), lamTot = ct.cLamTot.copyOf(m), lamInit = ct.cLamInit.copyOf(m), kind = ct.cFixed.copyOf(m),
        bone = ByteArray(m) { if (ct.cBone[it]) 1 else 0 },
        backwards = ct.ctBackwards, sweepFlip = ct.optionCtSweepFlip,
        killOn = ct.killOnDeep, killDepth = ct.killDepth,
        immune = ByteArray(n) { if (it < stamp.size && stamp[it] == ct.immuneNow) 1 else 0 },
        startDeep = ct.startDeep.ids.copyOf(ct.startDeep.count),
        contactRadius = FloatArray(n) { ct.contactRadiusOf(it) }, orgKey = IntArray(n) { org?.get(it) ?: it },
        bonesOn = if (chain) bonesRigid else bo != null, boneM = bones(ct.boneM), boneCx = bones(ct.boneCx), boneCy = bones(ct.boneCy),
        boneI = bones(ct.boneI), minBoneArm2 = ct.minBoneArm2,
        cap = ct.forceCapPerSubstep, omegaPair = ct.optionContactOmegaPair, compliance = ct.optionContactCompliance,
        pressureOn = pr != null, pressure = if (pr != null) pr.copyOf(n) else FloatArray(0),
        pressureN = if (pn != null) pn.copyOf(n) else IntArray(0),
        fixedCount = fixed,
        vn = ct.cVn.copyOf(m), restitution = ct.restitution, pierceN = ct.pierceN,
    )
}

/**
 * Касания цепочки тика (кусок 7): массивы по частице — данные (выгрузка целиком или по кускам), списка касаний нет (цепочка
 * собирает его на карте — у заливки на его месте нули), малое и числа — заново.
 */
internal fun BodyState.chainContacts(immune: ByteArray, contactRadius: FloatArray, orgKey: IntArray,
                                     pressure: FloatArray, pressureN: IntArray): ContactExport {
    val ct = contacts ?: error("нет касаний")
    val nb = rigidBones.size
    fun bones(a: FloatArray) = FloatArray(nb) { if (it < a.size) a[it] else 0.0f }
    var fixed = 0
    for (c in 0 until ct.cN) if (ct.cFixed[c] == BoundaryContacts.KIND_FIXED) fixed++
    return ContactExport(
        count = 0, cI = IntArray(0), cJ = IntArray(0), nx = FloatArray(0), ny = FloatArray(0), rr = FloatArray(0),
        lamTot = FloatArray(0), lamInit = FloatArray(0), kind = ByteArray(0), bone = ByteArray(0),
        backwards = ct.ctBackwards, sweepFlip = ct.optionCtSweepFlip,
        killOn = ct.killOnDeep, killDepth = ct.killDepth,
        immune = immune, startDeep = ct.startDeep.ids.copyOf(ct.startDeep.count),
        contactRadius = contactRadius, orgKey = orgKey,
        bonesOn = bonesRigid, boneM = bones(ct.boneM), boneCx = bones(ct.boneCx), boneCy = bones(ct.boneCy),
        boneI = bones(ct.boneI), minBoneArm2 = ct.minBoneArm2,
        cap = ct.forceCapPerSubstep, omegaPair = ct.optionContactOmegaPair, compliance = ct.optionContactCompliance,
        pressureOn = ct.pressure != null, pressure = pressure, pressureN = pressureN,
        fixedCount = fixed, vn = FloatArray(0), restitution = ct.restitution, pierceN = ct.pierceN,
    )
}

/**
 * ПОДГОТОВКА КАСАНИЙ ПОДШАГА НА КАРТЕ: CCD (кусок 5ж) и сборка списка (кусок 5е) — ближние пары широкой фазы и что
 * читают CCD и сборка сверх мира и касаний (ContactExport). CCD: вершины контура в их порядке (по нему копятся суммы
 * островов обрезки), ядро и порог CCD. Сборка: записи покоя — бывшие соседи упираются на расстоянии покоя
 * (CONTACT_REST_SPACING), признаки организмов и плавного старта (сам contactRamp — в мире карты). Перенос множителей
 * (CT_WARM=1) не перенесён: выгрузка его не берёт.
 */
class ContactPrepareExport(
    /** Вершины контура (BoundaryContacts.verts) — в контактах только они. */
    val verts: IntArray,
    /** Ядро CCD (доля суммы радиусов, ccdCore) и порог пути, после которого пара проверяется всегда (CCD_GATE). */
    val ccdCore: Float, val ccdGate: Float,
    val nearA: IntArray, val nearB: IntArray,
    /** Запись покоя пары (BoundaryContacts.nearRestSlot): −2 — ещё не искали (карта ищет сама), −1 — записи нет. */
    val nearRestSlot: IntArray,
    /** Записи покоя по клетке: [restStart[i], restStart[i + 1]) в restOther/restDist (RestPairs). */
    val restStart: IntArray, val restOther: IntArray, val restDist: FloatArray,
    /** Запись покоя — упор на расстоянии покоя (restState == REST_SPACING). */
    val restSpacing: ByteArray,
    /** Расстояние покоя в силе: CONTACT_REST_SPACING, не старый закон, и хоть одна запись — упор на расстоянии покоя. */
    val restOn: Boolean,
    /** Организмы известны (BoundaryContacts.organismOf): иначе вид касания обычный, а плавный старт — без проверки организма. */
    val orgOn: Boolean,
    /** Плавный старт в силе (BoundaryContacts.contactRamp не null). */
    val rampOn: Boolean,
    /** Поиск пробоя (кусок 5з) идёт: CT_PIERCE, рёбра контура на каждую клетку, организмы известны. */
    val pierceOn: Boolean,
    /** Рёбра контура клетки: [bndStart[i], bndEnd[i]) в bndOther (второй конец) и bndOpp (внутренняя вершина, −1 у голого). */
    val bndStart: IntArray, val bndEnd: IntArray, val bndOther: IntArray, val bndOpp: IntArray,
    /** Подвижные вершины контура: их границы отсева пробоя пересчитываются, когда обновляется список пар. */
    val movers: IntArray,
    /** Границы отсева пробоя сейчас (pierceReach, pierceMove): в подшаге без пересчёта поиск идёт по ним. */
    val pierceReach: FloatArray, val pierceMove: FloatArray,
    /** Границы пересчитываются в этом подшаге: у Kotlin с 01.12.2026 — на каждом (поле — для карты, см. ContactPairsExport.update). */
    val boundsNow: Boolean,
    /** Группы касаний (террейн) и клетки без касаний; null — нет ни у кого. */
    val cellGroup: IntArray?, val noContact: ByteArray?,
    /** Наименьший сдвиг клетки за подшаг, при котором она ищет пробой (1e-3 средней длины связи). */
    val minMove: Float,
    /** Пробитые рёбра, уже лежащие в списке (до разбора хозяином тела; обычно их нет). */
    val pierceA: IntArray, val pierceB: IntArray,
) {
    val nearN: Int get() = nearA.size
}

/** Итог поиска пробоя у Kotlin после подготовки (кусок 5з): список пробитых рёбер и границы отсева. */
class PierceSnapshot(val pierceA: IntArray, val pierceB: IntArray, val reach: FloatArray, val move: FloatArray)

fun BodyState.pierceSnapshot(): PierceSnapshot {
    val ct = contacts ?: error("нет касаний")
    // Kotlin с 01.12.2026 считает границы по требованию (BoundaryContacts.moverReach): массивы — только для карты.
    ct.exportPierceBounds(px, py, prevX, prevY)
    fun take(a: FloatArray) = FloatArray(n) { if (it < a.size) a[it] else 0.0f }
    return PierceSnapshot(ct.pierceA.copyOf(ct.pierceN), ct.pierceB.copyOf(ct.pierceN), take(ct.pierceReach), take(ct.pierceMove))
}

/**
 * Входы CCD и сборки касаний для карты: звать после списка пар (ContactSolveHook.beforeCcd или позже — список ближних
 * до конца подготовки тот же). [chain] — для цепочки тика (кусок 7): ближние там — пары широкой фазы карты, список
 * Kotlin не нужен (у свежего мира и после островов он и не совпадает с парами мира).
 */
fun BodyState.exportContactPrepare(chain: Boolean = false): ContactPrepareExport {
    val ct = contacts ?: error("нет касаний")
    check(!ct.abLegacy) { "старый закон касаний (abLegacy) на карту не перенесён" }
    check(!ct.optionXpbdWarmStart) { "перенос множителей касаний (CT_WARM=1) на карту не перенесён" }
    check(chain || ct.nearIsPairs) { "список пар острова (IslandBroadphase) на карту не перенесён" }
    val nn = if (chain) 0 else ct.nearN
    val rp = ct.rest
    val pierceOn = ct.pierceSearchOn
    // Границы отсева пробоя для карты (у Kotlin с 01.12.2026 — по требованию, массивы заполняет только выгрузка).
    if (pierceOn) ct.exportPierceBounds(px, py, prevX, prevY)
    fun take(a: FloatArray) = FloatArray(n) { if (it < a.size) a[it] else 0.0f }
    val nc = ct.noContact
    // Записи покоя заводятся на клетки при сборке контура: у клетки без них пустой отрезок.
    val start = IntArray(n + 1) { rp.start[minOf(it, rp.start.size - 1)] }
    val state = ct.restState
    if (chain) return chainPrepare(start, rp.other.copyOf(), rp.dist.copyOf(),
        ByteArray(state.size) { if (state[it].toInt() == BoundaryContacts.REST_SPACING) 1 else 0 },
        if (pierceOn) ct.bndStart.copyOf(n + 1) else IntArray(0),
        if (pierceOn) IntArray(n) { if (it < ct.bndEnd.size) ct.bndEnd[it] else ct.bndStart[it] } else IntArray(0),
        if (pierceOn) ct.bndOther.copyOf() else IntArray(0), if (pierceOn) ct.bndOpp.copyOf() else IntArray(0),
        take(ct.pierceReach), take(ct.pierceMove),
        ct.group?.let { g -> IntArray(n) { if (it < g.size) g[it] else 0 } },
        nc?.let { a -> ByteArray(n) { if (it < a.size && a[it]) 1 else 0 } })
    return ContactPrepareExport(
        verts = ct.verts.copyOf(ct.vertCount), ccdCore = ct.ccdCore, ccdGate = ct.optionCcdGate,
        nearA = ct.nearA.copyOf(nn), nearB = ct.nearB.copyOf(nn), nearRestSlot = ct.nearRestSlot.copyOf(nn),
        restStart = start, restOther = rp.other.copyOf(), restDist = rp.dist.copyOf(),
        restSpacing = ByteArray(state.size) { if (state[it].toInt() == BoundaryContacts.REST_SPACING) 1 else 0 },
        restOn = BoundaryContacts.CONTACT_REST_SPACING && !ct.abLegacy && ct.restSpacingN > 0,
        orgOn = ct.organismOf != null, rampOn = ct.contactRamp != null,
        pierceOn = pierceOn,
        bndStart = if (pierceOn) ct.bndStart.copyOf(n + 1) else IntArray(0),
        bndEnd = if (pierceOn) IntArray(n) { if (it < ct.bndEnd.size) ct.bndEnd[it] else ct.bndStart[it] } else IntArray(0),
        bndOther = if (pierceOn) ct.bndOther.copyOf() else IntArray(0), bndOpp = if (pierceOn) ct.bndOpp.copyOf() else IntArray(0),
        movers = ct.movers.copyOf(ct.moverCount), pierceReach = take(ct.pierceReach), pierceMove = take(ct.pierceMove),
        boundsNow = true,
        cellGroup = ct.group?.let { g -> IntArray(n) { if (it < g.size) g[it] else 0 } },
        noContact = nc?.let { a -> ByteArray(n) { if (it < a.size && a[it]) 1 else 0 } },
        minMove = 1e-3f * ct.meanLink,
        pierceA = ct.pierceA.copyOf(ct.pierceN), pierceB = ct.pierceB.copyOf(ct.pierceN),
    )
}

/**
 * Подготовка касаний цепочки тика (кусок 7): массивы по частице и строки пар покоя и рёбер контура — данные (выгрузка целиком
 * или по кускам); ближних пар нет (у цепочки это пары широкой фазы на карте); вершины контура, подвижные и малое — заново.
 */
internal fun BodyState.chainPrepare(restStart: IntArray, restOther: IntArray, restDist: FloatArray, restSpacing: ByteArray,
                                    bndStart: IntArray, bndEnd: IntArray, bndOther: IntArray, bndOpp: IntArray,
                                    pierceReach: FloatArray, pierceMove: FloatArray,
                                    cellGroup: IntArray?, noContact: ByteArray?): ContactPrepareExport {
    val ct = contacts ?: error("нет касаний")
    return ContactPrepareExport(
        verts = ct.verts.copyOf(ct.vertCount), ccdCore = ct.ccdCore, ccdGate = ct.optionCcdGate,
        nearA = IntArray(0), nearB = IntArray(0), nearRestSlot = IntArray(0),
        restStart = restStart, restOther = restOther, restDist = restDist, restSpacing = restSpacing,
        restOn = BoundaryContacts.CONTACT_REST_SPACING && !ct.abLegacy && ct.restSpacingN > 0,
        orgOn = ct.organismOf != null, rampOn = ct.contactRamp != null,
        pierceOn = ct.pierceSearchOn,
        bndStart = bndStart, bndEnd = bndEnd, bndOther = bndOther, bndOpp = bndOpp,
        movers = ct.movers.copyOf(ct.moverCount), pierceReach = pierceReach, pierceMove = pierceMove,
        boundsNow = true,
        cellGroup = cellGroup, noContact = noContact,
        minMove = 1e-3f * ct.meanLink,
        pierceA = ct.pierceA.copyOf(ct.pierceN), pierceB = ct.pierceB.copyOf(ct.pierceN),
    )
}

/** Итог решения касаний у Kotlin для сверки с картой (копии). */
class ContactSolveSnapshot(val nx: FloatArray, val ny: FloatArray, val lam: FloatArray, val lamTot: FloatArray,
                           val lamInit: FloatArray, val kind: ByteArray, val boneCx: FloatArray, val boneCy: FloatArray,
                           val kills: IntArray, val pressure: FloatArray, val pressureN: IntArray)

fun BodyState.contactSolveSnapshot(): ContactSolveSnapshot {
    val ct = contacts!!
    val m = ct.cN
    val nb = rigidBones.size
    fun bones(a: FloatArray) = FloatArray(nb) { if (it < a.size) a[it] else 0.0f }
    return ContactSolveSnapshot(ct.cNx.copyOf(m), ct.cNy.copyOf(m), ct.cLam.copyOf(m), ct.cLamTot.copyOf(m),
        ct.cLamInit.copyOf(m), ct.cFixed.copyOf(m), bones(ct.boneCx), bones(ct.boneCy),
        ct.killList.copyOf(ct.killN).sortedArray(), ct.pressure?.copyOf(n) ?: FloatArray(0), ct.pressureN?.copyOf(n) ?: IntArray(0))
}

/** Ориентация контура отдельно — последняя часть стадии касаний (solveBoundaryOrientationStage). */
fun BodyState.orientationReference() = solveBoundaryOrientationStage()

/** Отскок касаний, как в solveSubsteps: после начала скоростей (с хваткой и гравитацией), до тяги мышью и вязкости. */
fun BodyState.restitutionReference() {
    val cr = contacts
    if (cr != null && contactsOn) cr.solveRestitution(px, py, vx, vy, invMass)
}

/**
 * Что касания сделали в этом подшаге: касаний в списке, обрезок CCD, заявок на гибель, пробоев. Карта касаний пока не
 * решает: сверка с включёнными касаниями годна, только пока все четыре — ноль.
 */
fun BodyState.contactActivity(): IntArray {
    val ct = contacts ?: return IntArray(4)
    return intArrayOf(ct.contactCount, ct.lastToiClamps, ct.killN, ct.pierceN)
}

/**
 * Касания последнего подшага по видам — для разбора, что из касаний нужно карте: всего, с клеткой кости, с неподвижной
 * частицей (упор), пары одного организма, остальные; и сколько из них перекрыты сейчас.
 */
fun BodyState.contactStats(): IntArray {
    val ct = contacts ?: return IntArray(6)
    var bone = 0; var fixed = 0; var own = 0; var soft = 0; var overlapped = 0
    for (c in 0 until ct.cN) {
        val i = ct.cI[c]; val j = ct.cJ[c]
        when {
            invMass[i] <= 0.0f || invMass[j] <= 0.0f -> fixed++
            organismOf[i] == organismOf[j] -> own++
            else -> soft++
        }
        if (boneOf[i] >= 0 || boneOf[j] >= 0) bone++
        val dx = px[i] - px[j]; val dy = py[i] - py[j]
        val r = ct.contactRadiusOf(i) + ct.contactRadiusOf(j)
        if (dx * dx + dy * dy < r * r) overlapped++
    }
    return intArrayOf(ct.cN, bone, fixed, own, soft, overlapped)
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
