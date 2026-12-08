package io.github.some_example_name.physics.cuda

import io.github.some_example_name.physics.BodyState
import io.github.some_example_name.physics.ContactExport
import io.github.some_example_name.physics.ContactSolveHook
import io.github.some_example_name.physics.DT
import io.github.some_example_name.physics.PhysicsWorkers
import io.github.some_example_name.physics.SLOW_CONSTRAINT_PERIOD
import io.github.some_example_name.physics.SUBSTEPS
import io.github.some_example_name.physics.SubstepExport
import io.github.some_example_name.physics.blockIterationReference
import io.github.some_example_name.physics.bucketStageReference
import io.github.some_example_name.physics.contactActivity
import io.github.some_example_name.physics.contactStageReference
import io.github.some_example_name.physics.contactSolveSnapshot
import io.github.some_example_name.physics.contactStats
import io.github.some_example_name.physics.ContactPrepareExport
import io.github.some_example_name.physics.ContactPairsExport
import io.github.some_example_name.physics.ContactPairsSnapshot
import io.github.some_example_name.physics.ccdResult
import io.github.some_example_name.physics.contactPairsSnapshot
import io.github.some_example_name.physics.exportContactPairs
import io.github.some_example_name.physics.pierceSnapshot
import io.github.some_example_name.physics.exportContactPrepare
import io.github.some_example_name.physics.exportContacts
import io.github.some_example_name.physics.exportJoints
import io.github.some_example_name.physics.jointsSnapshot
import io.github.some_example_name.physics.PLASTIC_HOLD
import io.github.some_example_name.physics.noSleepers
import io.github.some_example_name.physics.plasticHolds
import io.github.some_example_name.physics.dragSnapshot
import io.github.some_example_name.physics.drainIntegrateMarks
import io.github.some_example_name.physics.exportSubstep
import io.github.some_example_name.physics.exportTickInput
import io.github.some_example_name.physics.lab.stands.GenomeBodies
import io.github.some_example_name.physics.lab.stands.StandBody
import io.github.some_example_name.physics.lab.stands.StandWorld
import io.github.some_example_name.physics.lab.stands.TERRAIN_FACE
import io.github.some_example_name.physics.lab.stands.TERRAIN_JITTER
import io.github.some_example_name.physics.lab.stands.TERRAIN_RADIUS
import io.github.some_example_name.physics.lab.stands.TERRAIN_STEP
import io.github.some_example_name.physics.momentumBeginReference
import io.github.some_example_name.physics.momentumCancelReference
import io.github.some_example_name.physics.momentumGroupRoots
import io.github.some_example_name.physics.momentumSnapshot
import io.github.some_example_name.physics.nearListOf
import io.github.some_example_name.physics.normalDragReference
import io.github.some_example_name.physics.orientationReference
import io.github.some_example_name.physics.restitutionReference
import io.github.some_example_name.physics.structureStamp
import io.github.some_example_name.physics.substepLerpsReference
import io.github.some_example_name.physics.tickMotionReference
import io.github.some_example_name.physics.velocityBeginReference
import io.github.some_example_name.physics.velocityEndReference
import io.github.some_example_name.physics.velocityFastNow
import io.github.some_example_name.physics.viscosityReference
import java.util.Locale
import kotlin.system.exitProcess

/**
 * ЭТАП 2: ПОДШАГ НА КАРТЕ ПРОТИВ KOTLIN (27.11.2026, docs/CUDA_PORT.md).
 *
 * Мир — как у cudaLinkBench (тела геномов, дыхание, закон цветов), встряхнут; изгиб включён (уровень 4), чтобы его ядро
 * работало. Части:
 * 1. По стадиям, в порядке подшага: блоки — интегрирование, связи, створки, ранние пределы, площади, изгибы, кости,
 *    поздние пределы; швы — те же без интегрирования; общий предел — блоки, затем швы. После каждой стадии — все x и y
 *    побитово (после интегрирования ещё prevX, prevY, vy и касание пола), после ранних пределов — списки у порога, в конце
 *    — число поправок пределом (linkCapHits).
 * 1б. Ориентация контура стадией — на копии положений с нарочно вывернутыми треугольниками у контура.
 * 2. Обход целиком [passes] раз (направление связей чередуется, как по подшагам): Kotlin — solveBlockedIteration с общим
 *    пределом, карта — блоки одним запуском, швы, общий предел; после каждого — те же сверки.
 * 3. Скорости по отдельности (касания выключены: на карте их ещё нет) — начало тика (с началом учёта импульса), быстрый
 *    проход, начало, конец, последний подшаг (начало, вязкость, сопротивление среды, конец со средой, снятие импульса):
 *    x, y, vx, vy, учёт импульса (снимок, внешний импульс в double, удержанные, корни групп), сопротивление среды (дрожь
 *    тика, места и удаление покоя, запас среды, суммы).
 * 4. Подшаги без касаний подряд (2 тика): начало тика, плавность мышц и роста, обход блоков, скорости, на последнем
 *    подшаге — вязкость, сопротивление среды и снятие импульса; всё то же после каждого подшага, и множители и длины
 *    покоя, которые ведёт вход тика.
 * 5. Тики со входами на дышащем мире (-Dcuda.ticks, по умолчанию 3): у Kotlin — входы тика (дыхание, шаг мышц клеток), у
 *    карты — только вход тика, её мир живёт через тики; затем подшаги тика.
 * 6. Рост: небольшой мир растущих тел геномов, 8 тиков; в тике с рождением клетки мир заливается целиком.
 * 7. fdlibm (StrictMath sin и cos на карте) и касания на сцене со столкновением (contactWorld): Kotlin идёт настоящими
 *    тиками, ловушка перед solveContacts решает те же касания на карте и сверяет итог; затем карта ведёт подшаг сама
 *    (ориентация, скорости с частицами касаний, отскок, на последнем подшаге вязкость и среда) до конца скоростей, где
 *    ловушка сверяет положения, скорости, учёт импульса и среду. До того в каждом подшаге карта сама делает CCD из мира
 *    Kotlin до CCD (кусок 5ж), собирает список касаний из ближних пар Kotlin (5е) и на нём отмечает касания в учёте
 *    импульса (5д); в конце тика — снятие импульса.
 *    7б. Подготовка касаний (CCD и сборка) на растущих телах: плавный старт новорождённых клеток.
 *    7в. Подготовка касаний на быстром столкновении (-Dcuda.ccdSpeed, по умолчанию 10 связей за тик): обрезка CCD мягких
 *    клеток и костей целиком.
 *    7г. Касания на поезде в стенку рельефа (кусок 5к): упоры в неподвижное — проходы с делением массы и их отскок;
 *    широкая фаза со сеткой неподвижных, группа касаний рельефа.
 * 8. Время: обход, скорости, сопротивление среды, снятие импульса, подшаг без касаний — Kotlin в один поток и на
 *    воркерах, карта.
 * Часть 5б (после части 5, на её мире): липучки — временные связи между телами (кусок 6), разрыв, учёт импульса.
 * Флаги ядер — ноль; событие топологии (разрыв) — провал сверки: его карта не исполняет.
 *
 * gradlew --no-daemon :physics-cuda:cudaSubstepCheck -Pcells=20000 -PmaxBody=1000   (нужен substep.ptx — compileCudaKernels)
 * -Dcuda.bounds=1 — рамка мира впритык к телам: интегрирование упирается в неё (частицы, кости).
 * -Dcuda.gravity=-0.5 — гравитация мира: быстрый проход скоростей не допущен, проверяется обычный с гравитацией.
 * -Dcuda.soft=1 — мягкость у каждой третьей клетки: мягкие ядра и мягкость во входе тика.
 * -Dcuda.contacts=1 — подшаги со стадией касаний (у карты из неё — ориентация); на мире сверки у Kotlin касания, и сверка
 *   остановится на первом (ждёт сцены с касаниями).
 * -Dcuda.only=contacts — только fdlibm и касания (части 0, 7, 7б, 7в, 7г), без большого мира; -Dcuda.contactSpeed=3 —
 *   сближение тел быстрее (гибель).
 * -Dcuda.contactScene=N — разбор сцены со столкновением: N тиков Kotlin, касания по видам.
 */
fun main(args: Array<String>) {
    Locale.setDefault(Locale.ROOT)
    val cells = args.getOrNull(0)?.toIntOrNull() ?: 20_000
    val maxBody = args.getOrNull(1)?.toIntOrNull() ?: 1000
    val passes = (args.getOrNull(2)?.toIntOrNull() ?: 10).coerceAtLeast(1)
    val workers = args.getOrNull(3)?.toIntOrNull() ?: 8
    val warm = args.getOrNull(4)?.toIntOrNull() ?: 30
    val ptx = CudaDriver::class.java.getResource("/cuda/substep.ptx")?.readText()
        ?: run { println("CUDA_SUBSTEP нет substep.ptx: сначала compileCudaKernels"); exitProcess(2) }
    val pool = if (workers > 1) PhysicsWorkers.shared(workers) else null
    System.getProperty("cuda.contactScene")?.toIntOrNull()?.let { contactSceneReport(pool, it); exitProcess(0) }
    // -Dcuda.only=contacts — только fdlibm и касания (части 0, 7, 7б, 7в), без большого мира: быстрая сверка куска 5.
    // -Dcuda.only=wall — только поезд в стенку (часть 7г); -Dcuda.only=chain — только тики целиком на карте (часть 9) на
    // сценах со столкновением и со стенкой.
    val only = System.getProperty("cuda.only")
    // -Dcuda.only=device — только часть 10: мир с устройством тика на карте рядом с миром Kotlin (CudaDeviceCheck.kt).
    // -Dcuda.only=worlds — только часть 11: много миров (существа отбора) на карте разом (CudaWorldsCheck.kt).
    // -Dcuda.only=packed — только часть 12: существа упакованы в один мир на карте против одиночных миров Kotlin.
    if (only == "device" || only == "worlds" || only == "packed") {
        val ok = when (only) { "device" -> deviceScenes(pool); "worlds" -> worldsCheck(); else -> packedWorldsCheck() }
        println("CUDA_SUBSTEP ИТОГ: " + if (ok) "всё побитово" else "РАСХОЖДЕНИЯ")
        exitProcess(if (ok) 0 else 1)
    }
    if (only == "contacts" || only == "wall" || only == "chain") {
        val ok = CudaDriver.open().use { cu ->
            cu.usePrimaryContext(cu.device(0))
            CudaSubstep(cu, ptx).use { gpu ->
                if (only == "wall") contactSolveCheck(pool, gpu, DT / SUBSTEPS, WALL_TICKS, wall = true)
                else if (only == "chain") chainScenes(pool, gpu, DT / SUBSTEPS)
                else fdlibmCheck(gpu) && contactSolveCheck(pool, gpu, DT / SUBSTEPS, CONTACT_TICKS) &&
                    growthBuildCheck(pool, gpu, DT / SUBSTEPS, GROW_BUILD_TICKS) && ccdCheck(pool, gpu, DT / SUBSTEPS, CONTACT_TICKS) &&
                    contactSolveCheck(pool, gpu, DT / SUBSTEPS, WALL_TICKS, wall = true)
            }
        }
        println("CUDA_SUBSTEP ИТОГ: " + if (ok) "всё побитово" else "РАСХОЖДЕНИЯ")
        exitProcess(if (ok) 0 else 1)
    }
    val (world, breathing) = genomeWorld(cells, maxBody, pool)
    // -Dcuda.soft=1 — мягкость у каждой третьей клетки (0.7): мягкие ядра связей и площадей и мягкость во входе тика.
    if (System.getProperty("cuda.soft") == "1") for (i in 0 until world.world.state.n step 3) world.world.setSoftness(i, 0.7f)
    for (tick in 0 until warm) { breathe(world, breathing, tick); world.step() }
    val st = world.world.state
    // Касания последнего подшага разогрева (у Kotlin они включены): сколько и каких видов — карте их ещё нет.
    st.contactStats().let { s ->
        println("CUDA_SUBSTEP касания разогрева: ${s[0]} (с костью ${s[1]}, упоров ${s[2]}, своего организма ${s[3]}, " +
            "между организмами ${s[4]}; перекрыто сейчас ${s[5]})")
    }
    // Встряска — в долях средней длины связи (-Dcuda.jitter, по умолчанию 0.02): абсолютная встряска замера связей (±0.02)
    // здесь вытягивала за предел почти весь контур и рвала связи, а событие топологии карта не исполняет.
    val meanRest = meanRest(st)
    val shake = (System.getProperty("cuda.jitter")?.toFloatOrNull() ?: 0.02f) * meanRest
    scaledJitter(st, shake)
    st.bendLevel = 4
    if (System.getProperty("cuda.bounds") == "1") tightBounds(st, 0.05f * meanRest)
    val h = DT / SUBSTEPS
    val e0 = st.exportSubstep(h)
    println("CUDA_SUBSTEP мир: частиц ${st.n}, блоков ${e0.blockCount}, наборов швов ${e0.bucketCount - e0.seam}, " +
        "порядок ${if (st.colorOrderOn) "по цветам" else "по номерам"}; связи ${e0.links.items.size} (шагов на набор " +
        "%.1f), площади ${e0.areas.items.size}, изгибы ${e0.bends.items.size}, створки ${e0.flaps.items.size}, костей ${e0.boneList.size} (крупнейшая ${(0 until e0.memberStart.size - 1).maxOfOrNull { e0.memberStart[it + 1] - e0.memberStart[it] } ?: 0} клеток), "
            .format(e0.links.groupCount.toDouble() / e0.bucketCount) +
        "пределов ${e0.limItems.size}; рамка ${e0.boundsOn}, разрывы ${e0.tearingOn}, учёт импульса ${e0.cancelSpinOn}, " +
        "ранний предел ${e0.maxlenEarly}; средняя длина связи %.4f, встряска ±%.5f".format(meanRest, shake))
    val g0 = e0.drag
    println("CUDA_SUBSTEP среда: организмов ${g0.organismCount}, пар «кусок × организм» ${g0.pairOrg.size} (длиннейшая " +
        "${g0.pairFrom.indices.maxOfOrNull { g0.pairTo[it] - g0.pairFrom[it] } ?: 0} частиц), рёбер контура " +
        "${g0.edges.items.size} (шагов на набор %.1f); сопротивление ${g0.dragOn}, запас ${g0.flowOn}, счёт покоя ${g0.calmOn}"
            .format(g0.edges.groupCount.toDouble() / e0.bucketCount))
    var allOk = true
    CudaDriver.open().use { cu ->
        val dev = cu.device(0)
        cu.usePrimaryContext(dev)
        CudaSubstep(cu, ptx).use { gpu ->
            println("CUDA_SUBSTEP карта «${cu.deviceName(dev)}», регистров у ядра блока ${gpu.registers}, общей памяти " +
                "${gpu.blockShared} байт; блоков на SM разом: ${intArrayOf(32, 64, 128, 256).joinToString { "$it нитей — ${gpu.blockKernelsPerSm(it)}" }}")
            // -Dcuda.only=chainTime — только время тика цепочки на этом мире (с касаниями), без сверки: -Pcells=1000000.
            // chainBoth — время, затем разбор по ядрам на том же мире (мир в миллион частиц строится ~13 минут).
            if (only == "chainTime" || only == "chainBoth") {
                st.contactsOn = true
                chainTimes(world, gpu, h, CHAIN_TIME_TICKS, "мир геномов")
                if (only == "chainTime") return@use
            }
            // -Dcuda.only=chainProfile — цена тика цепочки по ядрам (запусками, с ожиданием каждого): где тратится время.
            if (only == "chainProfile" || only == "chainBoth") {
                st.contactsOn = true
                chainProfile(world, gpu, h, CHAIN_TIME_TICKS, "мир геномов")
                return@use
            }
            // -Dcuda.only=joints — только липучки (часть 5б) на этом мире.
            if (only == "joints") {
                st.contactsOn = false
                if (!jointTicks(world, breathing, gpu, h, JOINT_TICKS, warm)) allOk = false
                return@use
            }
            if (!byStages(st, gpu, h)) allOk = false
            if (allOk && !orientationStage(st, gpu, h)) allOk = false
            if (!whole(st, gpu, h, passes)) allOk = false
            // Дальше — скорости (кусок 2): касаний на карте ещё нет, у Kotlin они выключаются (быстрый проход иначе
            // доделывал бы частицы касаний прошлого подшага). Гравитация мира — по -Dcuda.gravity (проверка её ветки).
            st.contactsOn = false
            System.getProperty("cuda.gravity")?.toFloatOrNull()?.let { st.environment.gravityY = it }
            if (allOk && !velocities(st, gpu, h)) allOk = false
            // Подшаги и тики — со стадией касаний у Kotlin (касаний в этом мире нет — сверка за этим следит), на карте из
            // неё — ориентация контура (кусок 5а). -Dcuda.contacts=0 — без стадии касаний, как до 5а.
            // Подшаги и тики — по умолчанию без стадии касаний у Kotlin: встряска частей 1–2 оставляет тела в постоянном
            // касании с собой (до 50 касаний за тик и после 20 тиков успокоения), а касаний карта ещё не решает.
            // -Dcuda.contacts=1 — со стадией касаний (у карты из неё — ориентация контура); сверка остановится на первом касании.
            st.contactsOn = System.getProperty("cuda.contacts") == "1"
            if (allOk && !substeps(st, gpu, h, 2 * SUBSTEPS)) allOk = false
            val ticks = (System.getProperty("cuda.ticks")?.toIntOrNull() ?: 3).coerceAtLeast(1)
            if (allOk && !ticksWithInputs(world, breathing, gpu, h, ticks, warm)) allOk = false
            if (allOk && !jointTicks(world, breathing, gpu, h, JOINT_TICKS, warm + ticks)) allOk = false
            if (allOk && !growthTicks(pool, gpu, h, 2 * GROW_PERIOD)) allOk = false
            if (allOk && !fdlibmCheck(gpu)) allOk = false
            if (allOk && !contactSolveCheck(pool, gpu, h, CONTACT_TICKS)) allOk = false
            if (allOk && !growthBuildCheck(pool, gpu, h, GROW_BUILD_TICKS)) allOk = false
            if (allOk && !ccdCheck(pool, gpu, h, CONTACT_TICKS)) allOk = false
            if (allOk && !contactSolveCheck(pool, gpu, h, WALL_TICKS, wall = true)) allOk = false
            if (allOk && !chainScenes(pool, gpu, h)) allOk = false
            // Тики целиком на большом мире — с касаниями (у частей 4–6 они выключены) и дыханием.
            st.contactsOn = true
            if (allOk && !chainTicks(world, gpu, h, CHAIN_TICKS, "мир геномов", { t -> breathe(world, breathing, warm + 100 + t) })) allOk = false
            if (allOk) chainTimes(world, gpu, h, CHAIN_TIME_TICKS, "мир геномов")
            // Части 10–12 (этапы 3 и 4): мир с устройством тика рядом с миром Kotlin; много миров на карте разом; существа,
            // упакованные в один мир и в шарды (64 существа — в одном мире и в четырёх).
            if (allOk && !deviceScenes(pool)) allOk = false
            if (allOk && !worldsCheck()) allOk = false
            if (allOk && !packedWorldsCheck(intArrayOf(64), intArrayOf(1, 4))) allOk = false
            st.contactsOn = false
            // Замер — без стадии касаний: эталон скоростей требует пустого списка касаний, а он мог остаться от сверки.
            st.contactsOn = false
            times(st, gpu, h, pool)
        }
    }
    println("CUDA_SUBSTEP ИТОГ: " + if (allOk) "всё побитово" else "РАСХОЖДЕНИЯ")
    if (!allOk) exitProcess(1)
}

private val STAGE_NAMES = arrayOf("интегрирование", "связи", "створки", "ранние пределы", "площади", "изгибы", "кости",
    "поздние пределы", "общий предел")

/** Часть 1: стадия за стадией, в порядке подшага. */
private fun byStages(st: BodyState, gpu: CudaSubstep, h: Float): Boolean {
    st.sweepBackwards = !st.sweepBackwards
    val marks0 = st.drainIntegrateMarks().first
    gpu.upload(st.exportSubstep(h), marks0)
    val caps0 = st.linkCapHits
    val dead0 = deadLinks(st)
    val order = listOf(0, 1, 2, 3, 4, 5, 6, 7).map { it to false } + listOf(1, 2, 3, 4, 5, 6, 7).map { it to true } +
        listOf(8 to false, 8 to true)
    for ((stage, seams) in order) {
        val x0 = st.px.copyOf(st.n); val y0 = st.py.copyOf(st.n)
        st.bucketStageReference(stage, h, seams)
        gpu.stage(stage, st.sweepBackwards, seams)
        val name = STAGE_NAMES[stage] + if (seams) " (швы)" else ""
        if (!noErrors(gpu, name, st, dead0)) return false
        if (!samePositions(st, gpu, name)) {
            explainMismatch(st, gpu, x0, y0, caps0)
            return false
        }
        if (stage == SubstepExport.STAGE_INTEGRATE && !sameIntegration(st, gpu, name)) return false
        if (stage == SubstepExport.STAGE_LIMITS_EARLY && !sameNear(st, gpu, name, seams)) return false
        var moved = 0
        for (i in 0 until st.n) if (st.px[i] != x0[i] || st.py[i] != y0[i]) moved++
        println("CUDA_SUBSTEP $name: сдвинуто $moved частиц — побитово")
    }
    val caps = st.linkCapHits - caps0
    if (gpu.capHits() != caps) { println("CUDA_SUBSTEP поправок пределом: карта ${gpu.capHits()}, Kotlin $caps"); return false }
    if (!sameMarks(st, gpu, "по стадиям", marks0)) return false
    println("CUDA_SUBSTEP по стадиям: поправок пределом $caps — как у Kotlin")
    return true
}

/**
 * Часть 1б: ориентация контура отдельной стадией (solveBoundaryOrientationStage) — на копии положений с нарочно
 * вывернутыми треугольниками: у каждого [ORIENT_EVERY]-го ребра контура с внутренней вершиной она зеркально переносится за
 * ребро. В покое вывернутых нет, а в мире с касаниями, где они бывают, у карты касаний ещё нет. Сверяются все x и y после
 * стадии; затем Kotlin возвращает положения, бывшие до переноса (стадия трогает только их).
 */
private fun orientationStage(st: BodyState, gpu: CudaSubstep, h: Float): Boolean {
    val x0 = st.px.copyOf(); val y0 = st.py.copyOf()
    val moved = BooleanArray(st.n)
    var flipped = 0; var eligible = 0
    for (k in 0 until st.boundCount) {
        val c = st.boundOpp[k]
        if (c < 0) continue
        if (eligible++ % ORIENT_EVERY != 0) continue
        val a = st.boundA[k]; val b = st.boundB[k]
        if (moved[a] || moved[b] || moved[c]) continue
        val ax = st.px[a].toDouble(); val ay = st.py[a].toDouble()
        val dx = st.px[b] - ax; val dy = st.py[b] - ay
        val t = ((st.px[c] - ax) * dx + (st.py[c] - ay) * dy) / (dx * dx + dy * dy)
        val fx = ax + t * dx; val fy = ay + t * dy
        st.px[c] = (2 * fx - st.px[c]).toFloat(); st.py[c] = (2 * fy - st.py[c]).toFloat()
        moved[c] = true
        flipped++
    }
    gpu.upload(st.exportSubstep(h))
    st.orientationReference()
    gpu.orientStage()
    val ok = noErrors(gpu, "ориентация контура", st, deadLinks(st)) && samePositions(st, gpu, "ориентация контура")
    var changed = 0
    for (i in 0 until st.n) if (st.px[i] != x0[i] || st.py[i] != y0[i]) changed++
    if (ok) println("CUDA_SUBSTEP ориентация контура: вывернуто нарочно $flipped треугольников у контура, найдено вывернутых " +
        "${gpu.orientHits()}, частиц не на прежнем месте $changed — побитово")
    x0.copyInto(st.px); y0.copyInto(st.py)
    return ok && gpu.orientHits() > 0
}

private const val ORIENT_EVERY = 50

/** Часть 2: обход целиком [passes] раз подряд. */
private fun whole(st: BodyState, gpu: CudaSubstep, h: Float, passes: Int): Boolean {
    val marks0 = st.drainIntegrateMarks().first
    gpu.upload(st.exportSubstep(h), marks0)
    val caps0 = st.linkCapHits
    val dead0 = deadLinks(st)
    for (p in 0 until passes) {
        st.sweepBackwards = !st.sweepBackwards
        st.slowConstraintsNow = true
        st.blockIterationReference(h)
        gpu.iteration(st.sweepBackwards, slow = true)
        val name = "обход ${p + 1}"
        if (!noErrors(gpu, name, st, dead0) || !samePositions(st, gpu, name) || !sameIntegration(st, gpu, name)) return false
    }
    val caps = st.linkCapHits - caps0
    if (gpu.capHits() != caps) { println("CUDA_SUBSTEP поправок пределом: карта ${gpu.capHits()}, Kotlin $caps"); return false }
    if (!sameMarks(st, gpu, "обход", marks0)) return false
    println("CUDA_SUBSTEP обход целиком: $passes раз, поправок пределом $caps — побитово")
    return true
}

/** Разбор расхождения стадии: кто сдвинул первую расходящуюся частицу, поправки пределом, флаги ядра, блоки. */
private fun explainMismatch(st: BodyState, gpu: CudaSubstep, x0: FloatArray, y0: FloatArray, caps0: Int) {
    val n = st.n
    val gx = FloatArray(n); val gy = FloatArray(n)
    gpu.readPositions(gx, gy)
    var cardOnly = 0; var kotlinOnly = 0; var both = 0
    val badBlocks = HashSet<Int>()
    val e = gpu.e
    for (i in 0 until n) {
        if (sameBits(gx[i], st.px[i]) && sameBits(gy[i], st.py[i])) continue
        val cardMoved = !sameBits(gx[i], x0[i]) || !sameBits(gy[i], y0[i])
        val cpuMoved = !sameBits(st.px[i], x0[i]) || !sameBits(st.py[i], y0[i])
        if (cardMoved && cpuMoved) both++ else if (cardMoved) cardOnly++ else kotlinOnly++
        var b = 0
        while (b + 1 < e.firstParticle.size && e.firstParticle[b + 1] <= i) b++
        badBlocks.add(b)
    }
    println("CUDA_SUBSTEP   разбор: сдвинула только карта $cardOnly, только Kotlin $kotlinOnly, оба по-разному $both; " +
        "блоков с расхождением ${badBlocks.size}; поправок пределом: карта ${gpu.capHits()}, Kotlin ${st.linkCapHits - caps0}; " +
        "флаги ядра ${gpu.errors()}")
}

/**
 * Часть 3: скорости подшага по отдельности, без касаний — начало тика (положения для средней скорости за тик), быстрый
 * проход (если подшаг его допускает), обычное начало (с хваткой и гравитацией), конец подшага; затем последний подшаг:
 * начало, вязкость, сопротивление среды, конец со средой. После каждой стадии — x, y, vx, vy, учёт импульса (снимок,
 * внешний импульс в double, удержанные частицы), дрожь тика и места покоя побитово; после сопротивления — ещё удаление от
 * места покоя, запас среды и суммы импульса организмов.
 */
private fun velocities(st: BodyState, gpu: CudaSubstep, h: Float): Boolean {
    val marks0 = st.drainIntegrateMarks().first
    gpu.upload(st.exportSubstep(h), marks0)
    st.peakSpeed2 = 0.0f
    val caps0 = st.speedCapHits
    val fastOk = st.velocityFastNow(0)
    val order = ArrayList<Pair<String, () -> Unit>>()
    order += "начало тика" to { st.tickMotionReference(); gpu.tickBegin() }
    order += "начало учёта импульса" to { st.momentumBeginReference(); gpu.momentumBegin() }
    if (fastOk) order += "быстрый проход" to { st.velocityBeginReference(h, true); st.velocityEndReference(h, true, false); gpu.velocityBegin(true) }
    order += "начало скоростей" to { st.velocityBeginReference(h, false); gpu.velocityBegin(false) }
    order += "конец скоростей" to { st.velocityEndReference(h, false, false); gpu.velocityEnd(false) }
    order += "начало последнего подшага" to { st.velocityBeginReference(h, false); gpu.velocityBegin(false) }
    order += "вязкость" to { st.viscosityReference(h); gpu.viscosity() }
    order += DRAG to { st.normalDragReference(h); gpu.normalDrag() }
    order += "конец последнего подшага (среда)" to { st.velocityEndReference(h, false, true); gpu.velocityEnd(true) }
    order += "снятие импульса" to { st.momentumCancelReference(); gpu.momentumCancel() }
    for ((name, run) in order) {
        val vx0 = st.vx.copyOf(st.n); val vy0 = st.vy.copyOf(st.n)
        run()
        if (!noErrors(gpu, name, st, 0) || !samePositions(st, gpu, name) || !sameVelocities(st, gpu, name) ||
            !sameMomentum(st, gpu, name) || !sameDrag(st, gpu, name, organisms = name == DRAG)) return false
        var changed = 0
        for (i in 0 until st.n) if (st.vx[i] != vx0[i] || st.vy[i] != vy0[i]) changed++
        println("CUDA_SUBSTEP $name: скорость изменилась у $changed частиц — побитово")
    }
    val (caps, peak) = gpu.speedStats()
    if (caps != st.speedCapHits - caps0 || !sameBits(peak, st.peakSpeed2)) {
        println("CUDA_SUBSTEP скорости: упоров в потолок карта $caps, Kotlin ${st.speedCapHits - caps0}; наибольший квадрат " +
            "скорости карта $peak, Kotlin ${st.peakSpeed2}")
        return false
    }
    println("CUDA_SUBSTEP скорости: упоров в потолок $caps, наибольший квадрат скорости $peak — как у Kotlin " +
        "(быстрый проход ${if (fastOk) "есть" else "не допущен"}, гравитация ${st.environment.gravityY})")
    return true
}

/**
 * Подшаг [step] тика на обеих сторонах — в порядке solveTick и solveSubsteps без касаний и липучек: в начале тика положения
 * и учёт импульса, в начале подшага плавность мышц и роста, обход блоков, скорости (на последнем подшаге — вязкость,
 * сопротивление среды, изотропная среда, снятие импульса с потолком скорости).
 */
private fun bothSubstep(st: BodyState, gpu: CudaSubstep, h: Float, step: Int, name: String): Boolean {
    val last = step == SUBSTEPS - 1
    if (step == 0) {
        st.tickMotionReference(); gpu.tickBegin()
        st.momentumBeginReference(); gpu.momentumBegin()
    }
    st.substepLerpsReference(step); gpu.substepLerps(step)
    st.sweepBackwards = !st.sweepBackwards
    st.slowConstraintsNow = step % SLOW_CONSTRAINT_PERIOD == 0
    st.blockIterationReference(h)
    gpu.iteration(st.sweepBackwards, st.slowConstraintsNow)
    // Касания: у Kotlin — стадия целиком (solveContactStage), у карты — ориентация контура; касаний в списке быть не должно.
    st.contactStageReference(step, h); gpu.contactStage()
    if (!noContacts(st, name)) return false
    val fast = st.velocityFastNow(step)
    st.velocityBeginReference(h, fast); gpu.velocityBegin(fast)
    st.restitutionReference()
    if (last) {
        st.viscosityReference(h); gpu.viscosity()
        st.normalDragReference(h); gpu.normalDrag()
    }
    st.velocityEndReference(h, fast, last); if (!fast) gpu.velocityEnd(last)
    if (last) { st.momentumCancelReference(); gpu.momentumCancel() }
    return true
}

/** Всё, что сверяется после подшага; [dragged] — сопротивление среды уже было (его рабочие суммы есть у обеих сторон). */
private fun sameSubstep(st: BodyState, gpu: CudaSubstep, name: String, dead0: Int, dragged: Boolean): Boolean =
    noErrors(gpu, name, st, dead0) && samePositions(st, gpu, name) && sameIntegration(st, gpu, name) &&
        sameVelocities(st, gpu, name) && sameMomentum(st, gpu, name) && sameDrag(st, gpu, name, organisms = dragged) &&
        sameLerps(st, gpu, name)

/**
 * У Kotlin в этом подшаге касания ничего не сделали: их нет в списке, нет обрезок CCD, гибели и пробоя. Карта касаний пока
 * не решает (из стадии касаний у неё — ориентация контура), и при касании сверять дальше нечего: сцена не годится.
 */
private fun noContacts(st: BodyState, name: String): Boolean {
    val a = st.contactActivity()
    if (a.all { it == 0 }) return true
    println("CUDA_SUBSTEP $name: у Kotlin касания — в списке ${a[0]}, обрезок CCD ${a[1]}, заявок на гибель ${a[2]}, " +
        "пробоев ${a[3]}; карте их ещё нечем решать — сцена не годится")
    return false
}

/**
 * Часть 4: подшаги без касаний подряд ([count]) — см. bothSubstep, входов тика между тиками нет (списки плавности после
 * прошлого тика пусты у обеих сторон). Это ещё не подшаг игры: нет касаний и липучек — обе стороны пропускают одно и то же.
 */
private fun substeps(st: BodyState, gpu: CudaSubstep, h: Float, count: Int): Boolean {
    val marks0 = st.drainIntegrateMarks().first
    gpu.upload(st.exportSubstep(h), marks0)
    val dead0 = deadLinks(st)
    var dragged = false
    for (s in 0 until count) {
        val step = s % SUBSTEPS
        val name = "подшаг ${s + 1}"
        if (!bothSubstep(st, gpu, h, step, name)) return false
        if (step == SUBSTEPS - 1) dragged = true
        if (!sameSubstep(st, gpu, name, dead0, dragged)) return false
    }
    // Сколько групп учёта импульса было и сколько из них удержано (рамка, опора, неподвижная частица) — в последнем тике.
    val m = st.momentumSnapshot()
    val awake = gpu.e.vel.awake
    val roots = (0 until st.n).filter { awake[it].toInt() != 0 }.map { m.parent[it] }.toSet()
    println("CUDA_SUBSTEP подшаги без касаний: $count подряд (${count / SUBSTEPS} тика) — побитово: положения, скорости, " +
        "учёт импульса (групп ${roots.size}, удержанных ${roots.count { m.blocked[it] }}), сопротивление среды; стадия " +
        "касаний ${if (gpu.e.orient.on) "включена (вывернутых треугольников у контура ${gpu.orientHits()})" else "выключена"}")
    return true
}

/**
 * Часть 5: тики со входами на дышащем мире — каждый тик Kotlin делает входы тика (команда дыхания, шаг мышц клеток:
 * StandWorld.stepInputs), карта получает только вход тика (списки плавности, волокно и мягкость задетых, цели дорастания,
 * активации кластеров), её мир живёт через тики; затем подшаги тика на обеих сторонах. [firstTick] — номер тика дыхания.
 */
private fun ticksWithInputs(world: StandWorld, breathing: List<StandBody>, gpu: CudaSubstep, h: Float, ticks: Int,
                            firstTick: Int): Boolean {
    val st = world.world.state
    gpu.upload(st.exportSubstep(h), st.drainIntegrateMarks().first)
    val dead0 = deadLinks(st)
    var links = 0; var tris = 0
    for (t in 0 until ticks) {
        breathe(world, breathing, firstTick + t)
        val stamp = st.structureStamp()
        world.stepInputs()
        if (st.structureStamp() != stamp) { println("CUDA_SUBSTEP тик ${t + 1}: событие топологии во входах тика — сцена не годится"); return false }
        val input = st.exportTickInput()
        links += input.scaleLink.size; tris += input.scaleTri.size
        gpu.tickInput(input)
        for (step in 0 until SUBSTEPS) {
            val name = "тик ${t + 1}, подшаг ${step + 1}"
            if (!bothSubstep(st, gpu, h, step, name)) return false
            if (!sameSubstep(st, gpu, name, dead0, dragged = t > 0 || step == SUBSTEPS - 1)) return false
        }
    }
    if (links == 0 && tris == 0) { println("CUDA_SUBSTEP тики со входами: мышцы не двигались — плавность не проверена"); return false }
    val last = st.exportTickInput()
    println("CUDA_SUBSTEP тики со входами: $ticks тика (${ticks * SUBSTEPS} подшагов), мир карты живёт через тики, плавность мышц " +
        "клеток — $links связей и $tris треугольников за все тики — побитово (волокно ${last.fibersOn}, мягкость " +
        "${last.softnessOn}, мышц-кластеров ${last.activation.size}; стадия касаний " +
        "${if (gpu.e.orient.on) "включена, вывернутых треугольников у контура ${gpu.orientHits()}" else "выключена"})")
    return true
}

/**
 * Часть 5б: липучки (временные связи между телами, кусок 6) на дышащем мире части 5. Крайняя справа частица каждого из
 * первых [JOINT_BODIES] организмов связывается с ближайшей частицей другого организма: большая часть связей слегка тянет
 * (длина покоя 0.999 расстояния), каждая пятая — сверх порога разрыва (рвётся в первом подшаге), каждая пятая — у самого
 * порога и мягкая (может порваться посреди тика); ещё одна — к неподвижной частице рельефа (удержание в учёте импульса). Дальше
 * [ticks] тиков: входы тика у Kotlin (там prepareJoints), вход тика и липучки — карте, подшаги на обеих сторонах; после
 * каждого — всё, что сверяет часть 4, и липучки: живы ли, порванные — те же и в том же порядке. В конце липучки снимаются.
 */
private fun jointTicks(world: StandWorld, breathing: List<StandBody>, gpu: CudaSubstep, h: Float, ticks: Int,
                       firstTick: Int): Boolean {
    val st = world.world.state
    val tear = st.exportJoints().tear
    val orgs = (0 until st.n).maxOfOrNull { st.organismOf[it] }?.plus(1) ?: 0
    fun movable(i: Int) = !st.cellDead[i] && st.invMass[i] > 0.0f
    val right = IntArray(orgs) { -1 }
    for (i in 0 until st.n) {
        val o = st.organismOf[i]
        if (o < 0 || !movable(i)) continue
        if (right[o] < 0 || st.px[i] > st.px[right[o]]) right[o] = i
    }
    fun dist(a: Int, b: Int): Float { val dx = st.px[a] - st.px[b]; val dy = st.py[a] - st.py[b]; return kotlin.math.sqrt(dx * dx + dy * dy) }
    var made = 0; var soonTorn = 0; var nearTear = 0
    for (o in 0 until orgs) {
        if (made == JOINT_BODIES) break
        val p = right[o]
        if (p < 0) continue
        var q = -1; var best = Float.MAX_VALUE
        for (j in 0 until st.n) {
            if (st.organismOf[j] == o || st.organismOf[j] < 0 || !movable(j)) continue
            val d = dist(p, j)
            if (d < best) { best = d; q = j }
        }
        if (q < 0 || best <= 0.0f) continue
        // Тела мира стоят врозь: связь через зазор с длиной покоя заметно короче расстояния дёргает крайние клетки и рвёт ткань
        // (0.9 расстояния и податливость 1e-7 — 85 порванных связей в первом подшаге: событие топологии). Поэтому тянущие —
        // почти по нынешней длине и мягкие; у порога — очень мягкие.
        when (made % 5) {
            3 -> { world.world.addJoint(p, q, best / (tear * 1.02f), 1e-5f); soonTorn++ }
            4 -> { world.world.addJoint(p, q, best / (tear * 0.9995f), 1e-2f); nearTear++ }
            else -> world.world.addJoint(p, q, 0.999f * best, 1e-5f)
        }
        made++
    }
    // Связь к неподвижной частице рельефа справа от первого тела: удерживает группу в учёте импульса.
    val p0 = right.firstOrNull { it >= 0 } ?: run { println("CUDA_SUBSTEP липучки: нет подвижных частиц"); return false }
    val rock = world.world.freeParticle(world.rock(world.gameX(p0) + 1.0, world.gameY(p0)))
    world.world.addJoint(p0, rock, dist(p0, rock), 1e-5f)
    gpu.upload(st.exportSubstep(h), st.drainIntegrateMarks().first)
    val dead0 = deadLinks(st)
    var tornFirst = 0; var torn = 0; var merged = 0; var blockedRock = false; var active = 0
    for (t in 0 until ticks) {
        breathe(world, breathing, firstTick + t)
        val stamp = st.structureStamp()
        world.stepInputs()
        if (st.structureStamp() != stamp) { println("CUDA_SUBSTEP липучки, тик ${t + 1}: событие топологии во входах тика — сцена не годится"); return false }
        gpu.tickInput(st.exportTickInput())
        val jx = st.exportJoints()
        gpu.joints(jx)
        active = maxOf(active, jx.a.size)
        val free0 = st.jointsSnapshot().free.size
        for (step in 0 until SUBSTEPS) {
            val name = "липучки, тик ${t + 1}, подшаг ${step + 1}"
            if (!bothSubstep(st, gpu, h, step, name)) return false
            if (!sameSubstep(st, gpu, name, dead0, dragged = t > 0 || step == SUBSTEPS - 1)) return false
            if (step == 0) {
                merged = maxOf(merged, mergedGroups(st))
                if (st.momentumSnapshot().blocked[rock]) blockedRock = true
            }
            val ks = st.jointsSnapshot()
            val (live, slots) = gpu.jointLive()
            for (q in slots.indices) if ((live[q].toInt() != 0) != ks.live[slots[q]]) {
                println("CUDA_SUBSTEP $name: липучка слота ${slots[q]} — на карте ${if (live[q].toInt() != 0) "жива" else "порвана"}, " +
                    "у Kotlin ${if (ks.live[slots[q]]) "жива" else "порвана"}"); return false
            }
            val gTorn = gpu.jointTorn(); val kTorn = ks.free.copyOfRange(free0, ks.free.size)
            if (!gTorn.contentEquals(kTorn)) {
                println("CUDA_SUBSTEP $name: порванные липучки — карта ${gTorn.toList()}, Kotlin ${kTorn.toList()}"); return false
            }
            if (t == 0 && step == 0) tornFirst = gTorn.size
        }
        torn += gpu.jointTorn().size
    }
    // Снять липучки: дальше мир этой части (замер времени) идёт без них.
    for (k in 0 until st.jointSlots) if (st.jointLive[k]) world.world.removeJoint(k)
    world.world.stepInputs()
    if (made == 0 || torn == 0 || merged == 0 || !blockedRock) {
        println("CUDA_SUBSTEP липучки: не проверены — связей $made, порвано $torn, групп, слитых липучками, $merged, удержание " +
            "неподвижной частицей $blockedRock"); return false
    }
    println("CUDA_SUBSTEP липучки: $ticks тика (${ticks * SUBSTEPS} подшагов), связей ${made + 1} (активных до $active; $soonTorn " +
        "сверх порога разрыва, $nearTear у порога, одна — к неподвижной частице), порвано $torn (из них не в первом подшаге " +
        "${torn - tornFirst}), групп учёта импульса, слитых липучками, $merged, удержание неподвижной частицей есть — побитово: " +
        "положения, скорости, учёт импульса, общий предел после липучек, живые и порванные (порядок разрыва)")
    return true
}

/**
 * Часть 9: тики целиком на карте одной цепочкой (кусок 7, CudaTick). Мир [world] заливается на карту один раз; дальше каждый
 * тик — входы у Kotlin ([inputs] сцены, затем StandWorld.stepInputs), карте — вход тика и липучки, тик карты цепочкой; тик
 * Kotlin — весь solveTick (PhysicsWorld.stepSolverOnly). После тика — x, y, prevX, prevY, vx, vy всех частиц, длины и
 * площади покоя (пластичность), её выдержки и хэш физики, как в StateHash, — побитово. Тик с событием топологии у Kotlin
 * (или с флагом карты) — не сверяется: мир заливается заново, таких тиков считается отдельно.
 */
private fun chainTicks(world: StandWorld, gpu: CudaSubstep, h: Float, ticks: Int, scene: String,
                       inputs: (Int) -> Unit = {}): Boolean {
    val st = world.world.state
    if (!st.noSleepers()) { println("CUDA_SUBSTEP тики на карте ($scene): в мире спящие — цепочка сна не знает"); return false }
    if (st.boundsOn) { println("CUDA_SUBSTEP тики на карте ($scene): рамка мира — кость у рамки на карту не перенесена"); return false }
    // Пластичность течёт после PLASTIC_HOLD тиков растяжения подряд — за тики сверки не дождаться: выдержки у обеих сторон
    // сразу на пороге (состояние мира до заливки), течёт всё, что растянуто сверх порога уже в первом тике.
    if (st.conHold.size < st.conA.size) st.conHold = st.conHold.copyOf(st.conA.size)   // как в applyPlasticity
    if (st.triHold.size < st.triA.size) st.triHold = st.triHold.copyOf(st.triA.size)
    java.util.Arrays.fill(st.conHold, 0, st.conCount, PLASTIC_HOLD.toByte())
    java.util.Arrays.fill(st.triHold, 0, st.triCount, PLASTIC_HOLD.toByte())
    val chain = CudaTick(gpu, h)
    chain.start(st)
    val n0 = st.n
    var same = 0; var reuploads = 0; var contactTicks = 0; var plasticMoved = 0
    val gx = FloatArray(n0); val gy = FloatArray(n0); val qx = FloatArray(n0); val qy = FloatArray(n0)
    val vx = FloatArray(n0); val vy = FloatArray(n0)
    // -Dcuda.chainSteps=1 — разбор: части тика карты идут в точках ловушки Kotlin внутри подшага, после каждой — сверка.
    val phased = System.getProperty("cuda.chainSteps") == "1"
    for (t in 0 until ticks) {
        val name = "тики на карте ($scene), тик ${t + 1}"
        inputs(t)
        world.stepInputs()
        val fastAllowed = st.velocityFastNow(0)
        if (phased) chain.beginTick(st.exportTickInput(), st.exportJoints())
        else chain.tickGraph(st.exportTickInput(), st.exportJoints(), fastAllowed)
        if (phased) st.dbgContactHook = chainProbe(chain, gpu, "$name, подшаг", fastAllowed)
        val stamp = st.structureStamp()
        val rest0 = st.conRest.copyOf(st.conCount)
        world.world.stepSolverOnly()
        if (phased) { st.dbgContactHook = null; chain.endTick() }
        val err = gpu.errors()
        if (st.structureStamp() != stamp) {
            // Событие топологии у Kotlin: его тик карта не повторяет — заливка заново.
            reuploads++; chain.start(st); continue
        }
        if (err != 0 || chain.overflow()) {
            println("CUDA_SUBSTEP $name: флаги карты $err, нехватка места широкой фазы ${chain.overflow()}, а у Kotlin событий " +
                "не было"); return false
        }
        val n = st.n
        gpu.readPositions(gx, gy); gpu.readPrev(qx, qy); gpu.readVelocities(vx, vy)
        fun same(what: String, g: FloatArray, k: FloatArray, count: Int): Boolean {
            for (i in 0 until count) if (g[i].toRawBits() != k[i].toRawBits()) {
                println("CUDA_SUBSTEP $name: $what расходится у #$i — карта ${g[i]}, Kotlin ${k[i]}"); return false
            }
            return true
        }
        val cr = FloatArray(st.conCount); gpu.readConRest(cr)
        val tr = FloatArray(st.triCount); gpu.readTriRest2(tr)
        val (gh, gt) = gpu.plasticHolds(); val (kh, kt) = st.plasticHolds()
        if (!same("x", gx, st.px, n) || !same("y", gy, st.py, n) || !same("prevX", qx, st.prevX, n) ||
            !same("prevY", qy, st.prevY, n) || !same("vx", vx, st.vx, n) || !same("vy", vy, st.vy, n) ||
            !same("длина покоя", cr, st.conRest, st.conCount) || !same("площадь покоя", tr, st.triRestArea2, st.triCount)) return false
        if (!gh.contentEquals(kh) || !gt.contentEquals(kt)) { println("CUDA_SUBSTEP $name: выдержки пластичности расходятся"); return false }
        val hg = CudaTick.physicsHash(gx, gy, vx, vy, n); val hk = CudaTick.physicsHash(st.px, st.py, st.vx, st.vy, n)
        if (hg != hk) { println("CUDA_SUBSTEP $name: хэш физики — карта $hg, Kotlin $hk"); return false }
        same++
        if (st.contactStats()[0] > 0) contactTicks++
        for (c in 0 until st.conCount) if (st.conRest[c] != rest0[c]) { plasticMoved++; break }
    }
    chain.close()
    if (same == 0) { println("CUDA_SUBSTEP тики на карте ($scene): ни одного тика без событий — не проверено"); return false }
    println("CUDA_SUBSTEP тики на карте ($scene${if (phased) ", по частям" else ", графом"}): $same из $ticks тиков целиком цепочкой (с касаниями в конце тика " +
        "$contactTicks, с течением пластичности $plasticMoved; заливок заново после событий Kotlin $reuploads) — побитово: x, y, " +
        "prevX, prevY, vx, vy, длины и площади покоя, выдержки пластичности, хэш физики как в StateHash")
    return true
}

/**
 * Разбор части 9: ловушка Kotlin ведёт части тика карты в своих точках подшага и сверяет после каждой — обход блоков (до
 * пар), пары, подготовка (CCD, сборка), решение, скорости, снятие импульса. Первое расхождение печатается и останавливает
 * Kotlin (исключением — сверке дальше идти незачем).
 */
private fun chainProbe(chain: CudaTick, gpu: CudaSubstep, name: String, fastAllowed: Boolean): ContactSolveHook = object : ContactSolveHook {
    fun stop(state: BodyState, step: Int, what: String, ok: Boolean) {
        if (ok) return
        throw IllegalStateException("$name ${step + 1}: расхождение после части «$what» (флаги карты ${gpu.errors()})")
    }
    override fun beforePairs(state: BodyState, step: Int) {
        chain.blocks(step)
        stop(state, step, "обход блоков", noErrors(gpu, "$name ${step + 1}", state, 0) && samePositions(state, gpu, "$name ${step + 1}, обход блоков"))
    }
    override fun beforeCcd(state: BodyState, step: Int) {
        chain.pairs(step)
        val k = state.contactPairsSnapshot(); val g = gpu.broadphase.result()
        stop(state, step, "пары", g.pairA.contentEquals(k.pairA) && g.pairB.contentEquals(k.pairB))
    }
    override fun beforeNote(state: BodyState, step: Int) {
        chain.prepare(step)
        val gc = gpu.chainContactCount(); val kc = state.contactStats()[0]
        if (gc != kc) println("  касаний: карта $gc, Kotlin $kc")
        stop(state, step, "подготовка", samePositions(state, gpu, "$name ${step + 1}, подготовка") && gc == kc &&
            sameBuild(gpu.contactList(), state.exportContacts(), "$name ${step + 1}, список касаний"))
    }
    override fun before(state: BodyState, step: Int) {
        stop(state, step, "учёт импульса касаний", !state.cancelSpinOn || sameGroups(state, gpu, "$name ${step + 1}"))
    }
    override fun after(state: BodyState, step: Int) {
        chain.solve()
        val g = gpu.contactResult(); val k = state.contactSolveSnapshot()
        fun same(what: String, a: FloatArray, b: FloatArray): Boolean {
            for (q in a.indices) if (q < b.size && a[q].toRawBits() != b[q].toRawBits()) {
                println("  $what расходится у #$q — карта ${a[q]}, Kotlin ${b[q]}"); return false
            }
            return true
        }
        val fields = same("нормаль x", g.nx, k.nx) && same("множитель", g.lam, k.lam) && same("накопленный", g.lamTot, k.lamTot) &&
            same("перенесённый", g.lamInit, k.lamInit) && g.kind.contentEquals(k.kind).also { if (!it) println("  виды расходятся") } &&
            same("центр кости x", g.boneCx, k.boneCx) && same("давление", g.pressure, k.pressure)
        stop(state, step, "решение касаний", fields && samePositions(state, gpu, "$name ${step + 1}, решение"))
    }
    override fun afterVelocities(state: BodyState, step: Int) {
        chain.velocities(step, fastAllowed)
        stop(state, step, "скорости", samePositions(state, gpu, "$name ${step + 1}") && sameVelocities(state, gpu, "$name ${step + 1}, скорости"))
    }
    override fun afterCancel(state: BodyState, step: Int) {
        chain.cancel(step)
        stop(state, step, "снятие импульса", sameVelocities(state, gpu, "$name ${step + 1}, снятие"))
    }
}

/**
 * Время тика цепочки на карте (по событиям CUDA, со всеми стадиями): мир [world] заливается, Kotlin делает входы одного
 * тика, дальше карта [ticks] раз считает тик с этими входами (биты дальше не сверяются — это замер): сначала тики с метками
 * частей, затем тики подряд без меток. Печатает мс на тик и части.
 */
private fun chainTimes(world: StandWorld, gpu: CudaSubstep, h: Float, ticks: Int, scene: String) {
    val st = world.world.state
    val chain = CudaTick(gpu, h)
    chain.start(st)
    world.stepInputs()
    val input = st.exportTickInput(); val joints = st.exportJoints(); val fast = st.velocityFastNow(0)
    repeat(2) { chain.tick(input, joints, fast) }
    val parts = DoubleArray(7)
    repeat(ticks) { chain.tickProfiled(input, joints, fast, parts) }
    val whole = gpu.timed(ticks) { chain.tick(input, joints, fast) }
    val graph = chain.timedGraph(ticks, input, joints, fast)
    val names = arrayOf("начало", "обход блоков", "пары", "подготовка касаний", "решение касаний", "скорости", "конец")
    println("CUDA_SUBSTEP время тика цепочки ($scene, частиц ${st.n}): графом %.2f мс на тик, запусками по одному %.2f мс (флаги %d, нехватка места %s); по частям (запусками): "
        .format(graph, whole, gpu.errors(), chain.overflow()) + names.indices.joinToString("; ") { "%s %.2f".format(names[it], parts[it] / ticks) })
    chain.close()
}

/**
 * Цена тика цепочки по ядрам: мир [world] заливается, Kotlin делает входы одного тика, дальше карта два тика разогревается
 * и [ticks] тиков считает с замером каждого запуска (событиями CUDA, с ожиданием его конца — сумма больше времени графа на
 * цену ожиданий). Печатает ядра по убыванию времени на тик.
 */
internal fun chainProfile(world: StandWorld, gpu: CudaSubstep, h: Float, ticks: Int, scene: String) {
    val st = world.world.state
    val chain = CudaTick(gpu, h)
    chain.start(st)
    world.stepInputs()
    val input = st.exportTickInput(); val joints = st.exportJoints(); val fast = st.velocityFastNow(0)
    repeat(2) { chain.tick(input, joints, fast) }
    gpu.driver.synchronize()
    val prof = HashMap<String, DoubleArray>()
    gpu.driver.kernelProfile = prof
    try { repeat(ticks) { chain.tick(input, joints, fast) } } finally { gpu.driver.kernelProfile = null }
    val total = prof.values.sumOf { it[0] } / ticks
    println("CUDA_SUBSTEP цена ядер цепочки ($scene, частиц ${st.n}): всего %.2f мс на тик по ядрам".format(total))
    for ((name, t) in prof.entries.sortedByDescending { it.value[0] }.take(30))
        println("  %-26s %8.3f мс на тик, запусков %5.0f, %7.1f мкс на запуск".format(name, t[0] / ticks, t[1] / ticks, 1000 * t[0] / t[1]))
    chain.close()
}

/** Тиков части 9 на сцену. */
private const val CHAIN_TICKS = 12
/** Тиков замера цепочки (и с метками частей, и подряд). */
private const val CHAIN_TIME_TICKS = 5

/** Часть 9 на сценах касаний: столкновение и поезд в стенку (-Dcuda.contactSpeed, по умолчанию 0.5 связи за тик) — свежие миры. */
private fun chainScenes(pool: PhysicsWorkers?, gpu: CudaSubstep, h: Float): Boolean {
    val speed = System.getProperty("cuda.contactSpeed")?.toDoubleOrNull() ?: 0.5
    return chainTicks(contactWorld(pool, speed = speed).first, gpu, h, CHAIN_TICKS, "столкновение, $speed связи за тик") &&
        chainTicks(wallWorld(pool, speed = speed).first, gpu, h, WALL_TICKS, "поезд в стенку, $speed связи за тик")
}

/** Липучек в части 5б (сколько организмов связать с соседями). */
private const val JOINT_BODIES = 30
/** Тиков части 5б. */
private const val JOINT_TICKS = 3

/**
 * Часть 6: рост — небольшой мир растущих тел геномов (зигота, стадии раз в [GROW_PERIOD] тиков), сначала [GROW_WARM] тиков
 * мира целиком (с касаниями), затем [ticks] тиков: входы тика у Kotlin (рождения клеток по плану, дорастание), подшаги на
 * обеих сторонах. Рождение — событие топологии, его карта не исполняет: в тике с рождением мир заливается на карту целиком
 * (сверяются подшаги этого тика), в тике без рождения — только вход тика.
 */
private fun growthTicks(pool: PhysicsWorkers?, gpu: CudaSubstep, h: Float, ticks: Int): Boolean {
    val (world, bodies) = growthWorld(pool) ?: return false
    repeat(GROW_WARM) { world.step() }
    val st = world.world.state
    st.contactsOn = false
    st.bendLevel = 4
    var full = 0; var inputs = 0; var links = 0; var tris = 0; var grown = 0
    var dead0 = deadLinks(st)
    // Сопротивление среды уже было на карте после её заливки: до того её рабочие суммы — нули, а у Kotlin — с прошлых тиков.
    var dragged = false
    for (t in 0 until ticks) {
        val stamp = st.structureStamp()
        world.stepInputs()
        val input = st.exportTickInput()
        links += input.growLink.size; tris += input.growTri.size
        if (t == 0 || st.structureStamp() != stamp) {
            gpu.upload(st.exportSubstep(h), st.drainIntegrateMarks().first) // вход тика едет в выгрузке
            dead0 = deadLinks(st)
            dragged = false
            full++
        } else { gpu.tickInput(input); inputs++ }
        for (step in 0 until SUBSTEPS) {
            val name = "рост, тик ${t + 1}, подшаг ${step + 1}"
            if (!bothSubstep(st, gpu, h, step, name)) return false
            if (step == SUBSTEPS - 1) dragged = true
            if (!sameSubstep(st, gpu, name, dead0, dragged)) return false
        }
        grown = (0 until st.n).count { !st.cellUnborn[it] }
    }
    if (links == 0 && tris == 0) { println("CUDA_SUBSTEP рост: дорастания не было — его плавность не проверена"); return false }
    println("CUDA_SUBSTEP рост: $bodies тела, частиц ${st.n} (рождено $grown), $ticks тиков — заливок целиком $full, " +
        "входов тика $inputs; дорастание $links связей и $tris треугольников за все тики — побитово")
    return true
}

/** Мир роста: до четырёх тел геномов по 80–300 клеток со стадиями, от зиготы, стадии раз в [GROW_PERIOD] тиков, без сна. */
internal fun growthWorld(pool: PhysicsWorkers?): Pair<StandWorld, Int>? {
    val entries = GenomeBodies.entries.filter { it.cells in 80..300 && it.stages > 2 }.shuffled(java.util.Random(20261127L)).take(4)
    val shapes = entries.map { GenomeBodies.shape(it.slug) }.filter { it.genome != null }
    if (shapes.isEmpty()) { println("CUDA_SUBSTEP рост: нет тел геномов со стадиями"); return null }
    val world = StandWorld(pool).also { it.noSleep() }
    var cx = 0.0
    for (s in shapes) {
        cx += s.halfWidth + 2.0
        val z = s.genome!!.zygote
        world.growing(s, cx + s.x[z], s.y[z], seed = z, period = GROW_PERIOD, batch = 0)
        cx += s.halfWidth + 2.0
    }
    return world to shapes.size
}

/** Тиков роста в сверке сборки касаний (часть 7б): к концу тела в несколько стадий, новорождённые касаются своих. */
private const val GROW_BUILD_TICKS = 24

private const val GROW_PERIOD = 4
/** Тиков сцены со столкновением в части 7: касания — с третьего тика, до двенадцатого их много. */
private const val CONTACT_TICKS = 12
/** Тиков поезда в стенку (часть 7г): переднее тело упирается в стенку, заднее догоняет и вжимает его. */
private const val WALL_TICKS = 16

/**
 * Сцена с касаниями (кусок 5б): [pairs] пар тел геномов по 80–400 клеток, тела пары — в [gap] единицах игры друг от друга,
 * каждое толкается навстречу другому на [speed] связи за тик. Пары — в ряд, далеко друг от друга.
 */
internal fun contactWorld(pool: PhysicsWorkers?, pairs: Int = 3, gap: Double = 1.0, speed: Double = 0.5): Pair<StandWorld, List<StandBody>> {
    val entries = GenomeBodies.entries.filter { it.cells in 80..400 }.shuffled(java.util.Random(20261128L)).take(2 * pairs)
    val shapes = entries.map { GenomeBodies.shape(it.slug) }
    val world = StandWorld(pool).also { it.noSleep() }
    val bodies = ArrayList<StandBody>()
    var x = 0.0
    for (p in 0 until pairs) {
        val a = shapes[2 * p]; val b = shapes[2 * p + 1]
        val ax = x + a.halfWidth; val bx = ax + a.halfWidth + gap + b.halfWidth
        bodies += world.body(a, ax, 0.0).also { world.kick(it, speed, 0.0) }
        bodies += world.body(b, bx, 0.0).also { world.kick(it, -speed, 0.0) }
        x = bx + b.halfWidth + 6.0
    }
    return world to bodies
}

/**
 * Сцена с упорами в неподвижное (кусок 5к): [pairs] пар тел геномов по 80–400 клеток «поездом» — оба тела пары летят
 * вправо на [speed] связи за тик, переднее упирается в стенку рельефа (две клетки карты толщиной, частицы рельефа — как
 * в игре, общая группа касаний), заднее догоняет и вжимает его в стенку. Пары — в ряд, у каждой своя стенка.
 */
internal fun wallWorld(pool: PhysicsWorkers?, pairs: Int = 3, gap: Double = 1.0, speed: Double = 0.5): Pair<StandWorld, List<StandBody>> {
    val entries = GenomeBodies.entries.filter { it.cells in 80..400 }.shuffled(java.util.Random(20261129L)).take(2 * pairs)
    val shapes = entries.map { GenomeBodies.shape(it.slug) }
    val world = StandWorld(pool).also { it.noSleep() }
    val bodies = ArrayList<StandBody>()
    var x = 0.0
    for (p in 0 until pairs) {
        val back = shapes[2 * p]; val front = shapes[2 * p + 1]
        val bx = x + back.halfWidth; val fx = bx + back.halfWidth + gap + front.halfWidth
        bodies += world.body(back, bx, 0.0).also { world.kick(it, speed, 0.0) }
        bodies += world.body(front, fx, 0.0).also { world.kick(it, speed, 0.0) }
        // Лицо стенки — центры её первого ряда частиц: зазор [gap] до кромки тела плюс радиус частицы рельефа.
        val face = fx + front.halfWidth + gap + TERRAIN_RADIUS + TERRAIN_JITTER / 2
        val rows = kotlin.math.ceil(2 * (maxOf(back.reach, front.reach) + 2.0) / TERRAIN_STEP).toInt()
        world.terrain(face + TERRAIN_FACE, -(rows / 2) * TERRAIN_STEP, 2, rows) { _, _ -> true }
        x = face + 2 * TERRAIN_STEP + 6.0
    }
    return world to bodies
}

/**
 * Часть 0: StrictMath.sin и cos на карте (fdlibm, |x| ≤ π/4 — поворот кости касаниями) против JVM: 100 тысяч углов
 * равномерно и крайние — нули, крохи у 2^-27, границы веток косинуса (0.3 и 0.78125), π/4 и последний угол той же ветки.
 */
private fun fdlibmCheck(gpu: CudaSubstep): Boolean {
    val rnd = java.util.Random(20261128L)
    val special = doubleArrayOf(0.0, -0.0, Double.MIN_VALUE, -Double.MIN_VALUE, 1e-300, Math.scalb(1.0, -27),
        Math.nextDown(Math.scalb(1.0, -27)), Math.nextUp(Math.scalb(1.0, -27)), 0.3, Math.nextDown(0.3), Math.nextUp(0.3),
        java.lang.Double.longBitsToDouble(0x3FD3333300000000L), java.lang.Double.longBitsToDouble(0x3FD33332FFFFFFFFL),
        0.78125, Math.nextUp(0.78125), java.lang.Double.longBitsToDouble(0x3FE9000000000001L), Math.PI / 4, -Math.PI / 4,
        java.lang.Double.longBitsToDouble(0x3FE921FBFFFFFFFFL), 1e-5, -1e-3, 0.1, -0.5)
    val angles = special + DoubleArray(100_000) { (rnd.nextDouble() * 2 - 1) * (Math.PI / 4) }
    val out = gpu.fdlibmProbe(angles)
    for ((k, a) in angles.withIndex()) {
        val s = StrictMath.sin(a); val c = StrictMath.cos(a)
        if (out[2 * k].toRawBits() != s.toRawBits() || out[2 * k + 1].toRawBits() != c.toRawBits()) {
            println("CUDA_SUBSTEP fdlibm: угол $a — карта sin ${out[2 * k]} cos ${out[2 * k + 1]}, StrictMath sin $s cos $c")
            return false
        }
    }
    println("CUDA_SUBSTEP fdlibm: sin и cos ${angles.size} углов из [-π/4, π/4] — побитово как StrictMath")
    return true
}

/**
 * Часть 7: позиционный проход касаний (кусок 5в) на сцене со столкновением ([contactWorld]). Kotlin идёт настоящими тиками;
 * ловушка в стадии касаний (BodyState.dbgContactHook) перед solveContacts заливает на карту мир и список касаний и решает их
 * там, после — сверяет: x и y всех частиц, у касаний — нормаль, множители и вид, у костей — массу, центр и момент, заявки на
 * гибель (множеством) и давление касаний. Каждый подшаг с касаниями сверяется от состояния Kotlin.
 *
 * Учёт импульса с касаниями (кусок 5д): перед отметкой касаний у Kotlin (ловушка beforeNote) карта получает мир и отмечает
 * касания сама — удержанные частицы и корни групп сверяются в before; в конце тика карта снимает импульс (своим миром, если
 * вела последний подшаг, иначе от мира Kotlin) — скорости и корни сверяются после снятия и потолка (afterCancel).
 *
 * Часть 7г ([wall]): та же сверка на сцене с упорами в неподвижное (кусок 5к, [wallWorld]) — проходы упоров с делением
 * массы и их отскок; покрытие — подшаги с упорами, упоры с клеткой кости, толкнувшие упоры в отскоке.
 */
private fun contactSolveCheck(pool: PhysicsWorkers?, gpu: CudaSubstep, h: Float, ticks: Int, wall: Boolean = false): Boolean {
    // -Dcuda.contactSpeed — скорость сближения тел пары, связей за тик (по умолчанию 0.5; при 3 — глубокие касания и гибель).
    val speed = System.getProperty("cuda.contactSpeed")?.toDoubleOrNull() ?: 0.5
    val (world, _) = if (wall) wallWorld(pool, speed = speed) else contactWorld(pool, speed = speed)
    val st = world.world.state
    var checked = 0; var total = 0; var withBone = 0; var own = 0; var between = 0; var kills = 0; var turned = 0
    var velFast = 0; var velRegular = 0; var velSkipped = 0; var pushed = 0
    // Упоры в неподвижное (кусок 5к): подшагов с упорами, упоров, из них с клеткой кости; толкнувших упоров в их отскоке.
    var fixedSteps = 0; var fixedTotal = 0; var fixedBone = 0; var fixedPushed = 0
    var failed: String? = null
    var current: ContactExport? = null
    var velocityPending = false
    // Учёт импульса с касаниями (кусок 5д): отметок касаний сверено, из них со слитыми группами; снятий сверено, из них
    // со слитыми группами и с залитым заново миром (подшаг перед снятием карта не вела).
    var notes = 0; var notesMerged = 0; var cancels = 0; var cancelsMerged = 0; var cancelsFresh = 0
    var notePending = false; var cancelPending = false
    val build = PrepareCheck()
    st.dbgContactHook = object : ContactSolveHook {
        // Карта получает мир до CCD и делает CCD сама (кусок 5ж); после подготовки у Kotlin — сверка CCD, сборка списка из
        // положений карты и его сверка (5е), отметка касаний в учёте импульса на этом списке (сверка — в before, 5д).
        override fun beforePairs(state: BodyState, step: Int) { if (failed == null) build.beforePairs(state, gpu, h) }

        override fun beforeCcd(state: BodyState, step: Int) {
            if (failed == null && !build.beforeCcd(state, gpu, h, "широкая фаза, подшаг ${checked + 1}")) failed = "широкая фаза"
        }

        override fun beforeNote(state: BodyState, step: Int) {
            notePending = false
            if (failed != null) return
            val m = build.afterPrepare(state, gpu, "подготовка касаний, подшаг ${checked + 1}") ?: run { failed = "подготовка касаний"; return }
            if (m <= 0 || !state.cancelSpinOn) return
            gpu.momentumNote()
            notePending = true
        }

        override fun before(state: BodyState, step: Int) {
            current = null
            velocityPending = false
            if (failed != null) return
            if (notePending) {
                notePending = false
                val name = "касания в учёте импульса, подшаг ${checked + 1}"
                if (!noErrors(gpu, name, state, deadLinks(state)) || !sameGroups(state, gpu, name)) {
                    failed = "группы учёта импульса"; return
                }
                notes++
                if (mergedGroups(state) > 0) notesMerged++
            }
            val x = state.exportContacts()
            if (x.count == 0) return
            gpu.upload(state.exportSubstep(h), state.momentumSnapshot().blocked)
            gpu.contactUpload(x)
            gpu.contactSolve()
            if (gpu.fixedCount != x.fixedCount) {
                println("CUDA_SUBSTEP касания, подшаг ${checked + 1}: упоров на карте ${gpu.fixedCount}, у Kotlin ${x.fixedCount}")
                failed = "число упоров"; return
            }
            if (x.fixedCount > 0) {
                fixedSteps++; fixedTotal += x.fixedCount
                for (c in 0 until x.count) if (x.kind[c] == SubstepExport.CONTACT_KIND_FIXED && x.bone[c].toInt() != 0) fixedBone++
            }
            current = x
        }

        override fun afterVelocities(state: BodyState, step: Int) {
            cancelPending = false
            if (failed != null) return
            val last = step == SUBSTEPS - 1
            if (velocityPending) {
                velocityPending = false
                val name = "скорости с касаниями, подшаг ${checked}"
                if (!noErrors(gpu, name, state, deadLinks(state)) || !samePositions(state, gpu, name) ||
                    !sameVelocities(state, gpu, name) || !sameMomentum(state, gpu, name) ||
                    !sameDrag(state, gpu, name, organisms = last)) { failed = "скорости"; return }
                if (state.velocityFastNow(step)) velFast++ else velRegular++
                pushed += gpu.restitutionHits()
                fixedPushed += gpu.fixedPushed()
            } else {
                if (!last || !state.cancelSpinOn) return
                // Последний подшаг карта не вела (касаний не было, гибель или пробой): снятие — от мира Kotlin. Группы,
                // слитые касаниями прошлых подшагов, приходят в корнях (TickMomentum.groupRoots).
                gpu.upload(state.exportSubstep(h), state.momentumSnapshot().blocked)
                cancelsFresh++
            }
            if (last && state.cancelSpinOn) { gpu.momentumCancel(); cancelPending = true }
        }

        override fun afterCancel(state: BodyState, step: Int) {
            if (!cancelPending || failed != null) return
            cancelPending = false
            val name = "снятие импульса, тик ${cancels + 1}"
            if (!noErrors(gpu, name, state, deadLinks(state)) || !sameVelocities(state, gpu, name) ||
                !sameMomentum(state, gpu, name)) { failed = "снятие импульса"; return }
            cancels++
            if (mergedGroups(state) > 0) cancelsMerged++
        }

        override fun after(state: BodyState, step: Int) {
            val x = current ?: return
            val name = "касания, подшаг ${checked + 1}"
            if (!noErrors(gpu, name, state, deadLinks(state)) || !samePositions(state, gpu, name)) { failed = "положения"; return }
            val k = state.contactSolveSnapshot(); val g = gpu.contactResult()
            fun same(what: String, a: FloatArray, b: FloatArray): Boolean {
                for (q in a.indices) if (a[q].toRawBits() != b[q].toRawBits()) {
                    println("CUDA_SUBSTEP $name: $what расходится у #$q — карта ${a[q]}, Kotlin ${b[q]}"); return false
                }
                return true
            }
            val ok = same("нормаль x", g.nx, k.nx) && same("нормаль y", g.ny, k.ny) && same("множитель", g.lam, k.lam) &&
                same("накопленный множитель", g.lamTot, k.lamTot) && same("перенесённый множитель", g.lamInit, k.lamInit) &&
                g.kind.contentEquals(k.kind).also { if (!it) println("CUDA_SUBSTEP $name: вид касания расходится") } &&
                same("масса кости", g.boneM, x.boneM) && same("момент кости", g.boneI, x.boneI) &&
                same("центр кости x", g.boneCx, k.boneCx) && same("центр кости y", g.boneCy, k.boneCy) &&
                g.kills.contentEquals(k.kills).also { if (!it) println("CUDA_SUBSTEP $name: заявки на гибель — карта ${g.kills.toList()}, Kotlin ${k.kills.toList()}") } &&
                same("давление", g.pressure, k.pressure) &&
                g.pressureN.contentEquals(k.pressureN).also { if (!it) println("CUDA_SUBSTEP $name: число толчков расходится") }
            if (!ok) { failed = "поля касаний"; return }
            checked++; total += x.count; kills += k.kills.size
            for (c in 0 until x.count) {
                if (x.bone[c].toInt() != 0) withBone++
                val i = x.cI[c]; val j = x.cJ[c]
                if (state.organismOf[i] == state.organismOf[j]) own++ else between++
            }
            for (b in g.boneCx.indices) if (g.boneCx[b] != x.boneCx[b] || g.boneCy[b] != x.boneCy[b]) turned++
            // Дальше карта ведёт подшаг сама (кусок 5г): ориентация контура, скорости с частицами касаний (быстрый проход
            // их откладывает), отскок, на последнем подшаге — вязкость и сопротивление среды; Kotlin сверится в конце своих
            // скоростей (afterVelocities). Гибель и пробой — события топологии: такой подшаг дальше не сверяется.
            if (k.kills.isNotEmpty() || x.pierceN > 0) { velSkipped++; return }
            val last = step == SUBSTEPS - 1
            val fast = state.velocityFastNow(step)
            gpu.contactStage()
            if (fast) { gpu.markTouched(); gpu.velocityBegin(true) } else gpu.velocityBegin(false)
            gpu.restitution()
            if (last) { gpu.viscosity(); gpu.normalDrag() }
            if (fast) gpu.velocityEnd(false, onlyTouched = true) else gpu.velocityEnd(last)
            velocityPending = true
        }
    }
    repeat(ticks) { world.step() }
    st.dbgContactHook = null
    val scene = if (wall) "поезд в стенку" else "столкновение"
    if (failed != null) { println("CUDA_SUBSTEP касания ($scene): стоп — $failed"); return false }
    if (checked == 0) { println("CUDA_SUBSTEP касания ($scene): в сцене не было касаний — проход не проверен"); return false }
    println("CUDA_SUBSTEP касания ($scene, позиционный проход, сближение $speed связи за тик): $checked подшагов с касаниями, касаний $total (своего организма $own, " +
        "между организмами $between, с клеткой кости $withBone), сдвигов костей $turned, заявок на гибель $kills — побитово: " +
        "положения, нормали, множители, виды, кости, давление")
    if (wall) {
        if (fixedSteps == 0 || fixedBone == 0 || fixedPushed == 0) {
            println("CUDA_SUBSTEP упоры в неподвижное: не проверены — подшагов с упорами $fixedSteps, упоров с клеткой кости " +
                "$fixedBone, толкнувших упоров в отскоке $fixedPushed"); return false
        }
        println("CUDA_SUBSTEP упоры в неподвижное ($scene): $fixedSteps подшагов с упорами, упоров $fixedTotal (с клеткой кости " +
            "$fixedBone), толкнувших упоров в отскоке $fixedPushed — побитово: проходы упоров с делением массы, их множители " +
            "и виды, отскок упоров; широкой фазе карты не хватило места и она залита заново ${gpu.broadphase.regrows} раз")
    }
    if (build.built == 0L) { println("CUDA_SUBSTEP сборка касаний: ни одного касания не собрано — не проверена"); return false }
    build.report("$scene, сближение $speed связи за тик")
    if (velFast + velRegular == 0 || (!wall && pushed == 0)) { println("CUDA_SUBSTEP скорости с касаниями: отскок ни разу не толкал — не проверен"); return false }
    println("CUDA_SUBSTEP скорости с касаниями (ориентация, отскок, частицы касаний): подшагов $velFast с быстрым проходом и " +
        "$velRegular с обычным (последний в тике: вязкость и среда), толчков отскока $pushed — побитово: положения, скорости, " +
        "учёт импульса, среда; пропущено из-за гибели или пробоя $velSkipped")
    if (!st.cancelSpinOn) { println("CUDA_SUBSTEP учёт импульса с касаниями: снятие выключено — не проверен"); return true }
    // Слияние групп касаниями проверяет столкновение; у поезда в стенку оно может и не случиться.
    if (wall) {
        println("CUDA_SUBSTEP учёт импульса с касаниями ($scene): отметок касаний $notes (со слитыми группами $notesMerged), " +
            "снятий $cancels (со слитыми группами $cancelsMerged, от мира Kotlin $cancelsFresh) — побитово")
        return true
    }
    if (notesMerged == 0 || cancelsMerged == 0) {
        println("CUDA_SUBSTEP учёт импульса с касаниями: слитых касаниями групп не было (отметок $notesMerged, снятий " +
            "$cancelsMerged) — слияние не проверено"); return false
    }
    println("CUDA_SUBSTEP учёт импульса с касаниями: отметок касаний $notes (со слитыми группами $notesMerged), снятий в конце " +
        "тика $cancels (со слитыми группами $cancelsMerged, от мира Kotlin $cancelsFresh) — побитово: удержанные частицы, " +
        "корни групп, скорости после снятия и потолка")
    return true
}

/** Разбор сцены с касаниями (-Dcuda.contactScene=N): N тиков Kotlin, по тику — касания по видам, обрезки CCD, гибель, пробой. */
private fun contactSceneReport(pool: PhysicsWorkers?, ticks: Int) {
    val (world, _) = contactWorld(pool)
    val st = world.world.state
    var most = IntArray(6); var clamps = 0; var kills = 0; var pierces = 0
    st.dbgSubstepHook = { _ ->
        val s = st.contactStats(); val a = st.contactActivity()
        if (s[0] > most[0]) most = s
        clamps += a[1]; kills += a[2]; pierces += a[3]
    }
    for (t in 0 until ticks) {
        most = IntArray(6); clamps = 0; kills = 0; pierces = 0
        world.step()
        println("CUDA_SUBSTEP сцена касаний, тик ${t + 1}: касаний до ${most[0]} (с костью ${most[1]}, упоров ${most[2]}, " +
            "своего организма ${most[3]}, между организмами ${most[4]}), обрезок CCD $clamps, заявок на гибель $kills, пробоев $pierces")
    }
    st.dbgSubstepHook = null
}
private const val GROW_WARM = 10

/** Множители и длины, которые ведёт вход тика: длина и площадь покоя, множитель клетки связей и треугольников, мышцы-кластеры, цели дорастания. */
private fun sameLerps(st: BodyState, gpu: CudaSubstep, name: String): Boolean {
    val e = gpu.e
    fun same(what: String, size: Int, read: (FloatArray) -> Unit, cpu: FloatArray): Boolean {
        val n = minOf(size, cpu.size)
        if (n == 0) return true
        val g = FloatArray(size)
        read(g)
        return sameFloats(name, what, n, { i -> g[i] to g[i] }, { i -> cpu[i] to cpu[i] })
    }
    return same("длина покоя связей", e.conRest.size, gpu::readConRest, st.conRest) &&
        same("множитель клетки связей", e.conCellScale.size, gpu::readConCellScale, st.conCellScale) &&
        same("множитель клетки треугольников", e.triCellScale.size, gpu::readTriCellScale, st.triCellScale) &&
        same("площадь покоя треугольников", e.triRest2.size, gpu::readTriRest2, st.triRestArea2) &&
        same("множитель мышц-кластеров", e.muscleScaleOf.size, gpu::readMuscleScale, st.muscleScaleOf) &&
        same("цели дорастания", e.conGrowTarget.size, gpu::readGrowTarget, st.conGrowTarget)
}

private const val DRAG = "сопротивление среды"

/**
 * Сопротивление среды: дрожь тика и места начала покоя (по частице) — всегда; удаление от места покоя, запас среды и суммы
 * импульса организмов ([organisms]) — только после прохода сопротивления: до него у карты рабочие суммы и удаление — нули,
 * а у Kotlin — с прошлых тиков. Суммы (comAcc) — только когда их считают (сопротивление и запас включены).
 */
private fun sameDrag(st: BodyState, gpu: CudaSubstep, name: String, organisms: Boolean): Boolean {
    val n = st.n
    val s = st.dragSnapshot()
    val m = gpu.e.drag.organismCount
    val jx = FloatArray(n); val jy = FloatArray(n); val ax = FloatArray(n); val ay = FloatArray(n)
    val drift = FloatArray(m); val fx = FloatArray(m); val fy = FloatArray(m); val cx = FloatArray(m); val cy = FloatArray(m)
    gpu.readDrag(jx, jy, ax, ay, drift, fx, fy, cx, cy)
    if (!sameFloats(name, "дрожь тика", n, { i -> jx[i] to jy[i] }, { i -> s.tickJitterX[i] to s.tickJitterY[i] })) return false
    if (!sameFloats(name, "место покоя", n, { i -> ax[i] to ay[i] }, { i -> s.sleepAnchorX[i] to s.sleepAnchorY[i] })) return false
    if (!sameFloats(name, "запас среды (по организму)", m, { o -> fx[o] to fy[o] }, { o -> s.flowVX[o] to s.flowVY[o] })) return false
    if (!organisms) return true
    if (!sameFloats(name, "удаление от места покоя (по организму)", m, { o -> drift[o] to drift[o] },
            { o -> s.orgSleepDrift2[o] to s.orgSleepDrift2[o] })) return false
    val d = gpu.e.drag
    if (d.dragOn && d.flowOn &&
        !sameFloats(name, "суммы импульса и плата (по организму)", m, { o -> cx[o] to cy[o] }, { o -> s.comAccX[o] to s.comAccY[o] })) return false
    return true
}

private fun sameVelocities(st: BodyState, gpu: CudaSubstep, name: String): Boolean {
    val n = st.n
    val vx = FloatArray(n); val vy = FloatArray(n)
    gpu.readVelocities(vx, vy)
    return sameFloats(name, "vx, vy", n, { i -> vx[i] to vy[i] }, { i -> st.vx[i] to st.vy[i] })
}

/** Учёт импульса: снимок скоростей, внешний импульс в double (биты), удержанные частицы. */
private fun sameMomentum(st: BodyState, gpu: CudaSubstep, name: String): Boolean {
    if (!st.cancelSpinOn) return true
    val n = st.n
    val m = st.momentumSnapshot()
    val bx = FloatArray(n); val by = FloatArray(n); val tx = DoubleArray(n); val ty = DoubleArray(n); val tl = DoubleArray(n)
    gpu.readMomentum(bx, by, tx, ty, tl)
    if (!sameFloats(name, "снимок скоростей", n, { i -> bx[i] to by[i] }, { i -> m.beforeX[i] to m.beforeY[i] })) return false
    for (i in 0 until n) {
        if (tx[i].toRawBits() != m.targetX[i].toRawBits() || ty[i].toRawBits() != m.targetY[i].toRawBits() ||
            tl[i].toRawBits() != m.targetL[i].toRawBits()) {
            println("CUDA_SUBSTEP $name: внешний импульс расходится у частицы #$i: карта (${tx[i]}, ${ty[i]}, ${tl[i]}), " +
                "Kotlin (${m.targetX[i]}, ${m.targetY[i]}, ${m.targetL[i]})")
            return false
        }
    }
    val blocked = gpu.readBlocked()
    for (i in 0 until n) if ((blocked[i].toInt() != 0) != m.blocked[i]) {
        println("CUDA_SUBSTEP $name: удержанная частица расходится — #$i"); return false
    }
    return sameRoots(st, gpu, name)
}

/**
 * Корни групп учёта импульса у бодрствующих частиц: у карты — вверх по её дереву, у Kotlin — TickMomentum.groupRoots. Сами
 * деревья сравнивать нельзя: у карты одно дерево частиц и форма его зависит от порядка слияний, у Kotlin слияния организмов
 * ждут конца тика в своём дереве. Корень же у обоих — наименьшая частица связной группы. У спящих корень не нужен никому.
 */
private fun sameRoots(st: BodyState, gpu: CudaSubstep, name: String): Boolean {
    val n = st.n
    val roots = st.momentumGroupRoots()
    val parent = IntArray(n)
    gpu.readParent(parent)
    val awake = gpu.e.vel.awake
    for (i in 0 until n) {
        if (awake[i].toInt() == 0) continue
        var r = i; var steps = 0
        while (parent[r] != r && steps++ < n) r = parent[r]
        if (r != roots[i]) {
            println("CUDA_SUBSTEP $name: корень группы учёта импульса расходится у частицы #$i: карта $r, Kotlin ${roots[i]}")
            return false
        }
    }
    return true
}

/**
 * Сверка подготовки касаний на карте — CCD (кусок 5ж) и сборки списка (кусок 5е) — и счёт того, что она покрыла. В
 * ловушке beforeCcd ([beforeCcd]) карта получает мир Kotlin до CCD и делает CCD сама; в beforeNote ([afterPrepare]) —
 * сверка CCD с Kotlin (положения всех частиц, метки «глубоко с начала подшага», число обрезок), затем сборка списка на
 * карте из её же положений и сверка списка.
 */
private class PrepareCheck {
    var builds = 0; var nearPairs = 0L; var built = 0L
    /**
     * Ближних пар ближе суммы радиусов, у которых упор урезан (расстояние покоя бывших соседей или плавный старт): касаются
     * (их упор сверен со списком Kotlin) и исключены урезанием (сверены тем, что их в списке нет).
     */
    var cutTouching = 0; var cutExcluded = 0
    /** Подшагов, где в силе расстояние покоя бывших соседей и плавный старт. */
    var restSteps = 0; var rampSteps = 0
    val kinds = IntArray(5)
    val cut: Int get() = cutTouching + cutExcluded
    /** CCD: подшагов с ударом, обрезанных клеток, задетых клеток и костей, меток «глубоко с начала подшага». */
    var ccdSteps = 0; var clamped = 0L; var hitCells = 0L; var hitBones = 0; var deepMarks = 0L
    /** Пробой: подшагов с поиском, из них с пересчётом границ отсева, с пробитыми рёбрами; пробитых рёбер; найдено с повторами. */
    var pierceSteps = 0; var boundsSteps = 0; var piercedSteps = 0; var pierced = 0; var pierceFound = 0
    private var pending: ContactPrepareExport? = null
    private var ccdState = IntArray(3)

    /** Широкая фаза: обновлений, полных перестроек, сборок неподвижной сетки; уехавших вершин; пар всего, новых, уцелевших. */
    var bpUpdates = 0; var bpFull = 0; var bpStatic = 0; var bpMoved = 0L; var bpPairs = 0L; var bpNew = 0L; var bpKept = 0L
    private var pairsPending = false
    private var lastPairs: ContactPairsExport? = null

    /**
     * Ловушка beforePairs (кусок 5и): состояние широкой фазы Kotlin до обновления — на карту, обновление на карте; в
     * подшаге без обновления (пропуск) — ничего. Сверка — в [beforeCcd], после обновления у Kotlin.
     */
    fun beforePairs(state: BodyState, gpu: CudaSubstep, h: Float) {
        pairsPending = false
        val px = state.exportContactPairs()
        if (!px.update) return
        lastPairs = px
        gpu.upload(state.exportSubstep(h), state.momentumSnapshot().blocked)
        gpu.broadphase.upload(px)
        gpu.broadphase.update()
        pairsPending = true
        if (px.full) bpFull++
        if (px.full && px.staticRebuild) bpStatic++
    }

    /** Широкая фаза карты против Kotlin после обновления: список пар (длина, порядок), привязки, подвижные, записи сеток. */
    private fun samePairs(state: BodyState, gpu: CudaSubstep, name: String): Boolean {
        if (!pairsPending) return true
        pairsPending = false
        if (!noErrors(gpu, "$name, широкая фаза", state, deadLinks(state))) {
            val k = state.contactPairsSnapshot()
            println("  широкая фаза карты: ${gpu.broadphase.roomReport()}; у Kotlin записей подвижной сетки ${k.gridKey.size}, " +
                "неподвижной ${k.staticKey.size}, пар ${k.pairA.size}")
            return false
        }
        val k = state.contactPairsSnapshot(); val g = gpu.broadphase.result()
        if (!g.pairA.contentEquals(k.pairA) || !g.pairB.contentEquals(k.pairB)) {
            val first = (0 until minOf(g.pairA.size, k.pairA.size)).firstOrNull { g.pairA[it] != k.pairA[it] || g.pairB[it] != k.pairB[it] }
            println("CUDA_SUBSTEP $name: пар на карте ${g.pairA.size}, у Kotlin ${k.pairA.size}; первое расхождение — " +
                (first?.let { "#$it: карта (${g.pairA[it]}, ${g.pairB[it]}), Kotlin (${k.pairA[it]}, ${k.pairB[it]})" } ?: "в хвосте"))
            pairsDiff(state, g, k)
            lastPairs?.let { x ->
                val (a, b) = (g.pairA.indices.map { g.pairA[it] to g.pairB[it] }.toSet() - k.pairA.indices.map { k.pairA[it] to k.pairB[it] }.toSet())
                    .firstOrNull() ?: (0 to 0)
                println("  до обновления: полная ${x.full}, неподвижная заново ${x.staticRebuild}, вершин ${x.verts.size}, подвижных ${x.movers.size}; " +
                    "$a в вершинах ${a in x.verts}, в подвижных ${a in x.movers}; $b в вершинах ${b in x.verts}, в подвижных ${b in x.movers}; " +
                    "подвижных после: карта ${g.movers.size}, Kotlin ${k.movers.size}")
            }
            return false
        }
        val n = state.n
        if (!sameFloats("$name, широкая фаза", "привязки (x, y)", n, { i -> g.bpX[i] to g.bpY[i] }, { i -> k.bpX[i] to k.bpY[i] }) ||
            !sameFloats("$name, широкая фаза", "путь подшага привязки", n, { i -> g.bpSweep[i] to g.bpSweep[i] }, { i -> k.bpSweep[i] to k.bpSweep[i] })) return false
        if (!g.movers.contentEquals(k.movers)) { println("CUDA_SUBSTEP $name: подвижные вершины расходятся (карта ${g.movers.size}, Kotlin ${k.movers.size})"); return false }
        if (!sameEntries("$name, широкая фаза", "подвижной сетки", g.gridKey, g.gridV, k.gridKey, k.gridV) ||
            !sameEntries("$name, широкая фаза", "неподвижной сетки", g.staticKey, g.staticV, k.staticKey, k.staticV)) return false
        bpUpdates++; bpMoved += g.moved; bpPairs += g.pairA.size; bpNew += g.newPairs + g.lowPairs; bpKept += g.kept
        return true
    }

    /**
     * Ловушка beforeCcd: сверка широкой фазы (если она шла на карте), затем мир и подготовка Kotlin до CCD — на карту, CCD
     * и поиск пробоя на карте. Без ближних пар — ничего. False — расхождение широкой фазы.
     */
    fun beforeCcd(state: BodyState, gpu: CudaSubstep, h: Float, name: String): Boolean {
        pending = null
        if (!samePairs(state, gpu, name)) return false
        val bx = state.exportContactPrepare()
        if (bx.nearN == 0) return true
        gpu.upload(state.exportSubstep(h), state.momentumSnapshot().blocked)
        gpu.contactUpload(state.exportContacts(), bx)
        ccdState = gpu.contactCcd()
        gpu.contactPierce()
        pending = bx
        return true
    }

    /** Список пробитых рёбер (длина и порядок) и границы отсева пробоя на карте против Kotlin после подготовки. */
    private fun samePierce(state: BodyState, gpu: CudaSubstep, bx: ContactPrepareExport, name: String): Boolean {
        val k = state.pierceSnapshot()
        val (ga, gb) = gpu.pierceList()
        if (!ga.contentEquals(k.pierceA) || !gb.contentEquals(k.pierceB)) {
            println("CUDA_SUBSTEP $name: пробитые рёбра на карте ${ga.indices.map { ga[it] to gb[it] }}, у Kotlin " +
                "${k.pierceA.indices.map { k.pierceA[it] to k.pierceB[it] }}"); return false
        }
        if (!bx.pierceOn) return true
        val (gr, gm) = gpu.pierceBounds()
        return sameFloats(name, "границы отсева пробоя (граница, сдвиг)", state.n, { i -> gr[i] to gm[i] }, { i -> k.reach[i] to k.move[i] })
    }

    /**
     * Ловушка beforeNote (подготовка у Kotlin прошла): сверка CCD, сборка на карте, сверка списка. Число касаний карты;
     * −1 — подготовки на карте не было (нет ближних пар); null — расхождение.
     */
    fun afterPrepare(state: BodyState, gpu: CudaSubstep, name: String): Int? {
        val bx = pending ?: return -1
        pending = null
        if (!noErrors(gpu, "$name, CCD", state, deadLinks(state)) || !samePositions(state, gpu, "$name, CCD")) return null
        val (deep, clamps) = state.ccdResult()
        val gDeep = gpu.ccdDeep()
        val gSet = (0 until state.n).filter { gDeep[it].toInt() != 0 }.toSet()
        if (gSet != deep.toSet()) {
            println("CUDA_SUBSTEP $name: глубоких с начала подшага на карте ${gSet.sorted()}, у Kotlin ${deep.sorted()}"); return null
        }
        if (ccdState[0] != clamps) { println("CUDA_SUBSTEP $name: обрезок CCD на карте ${ccdState[0]}, у Kotlin $clamps"); return null }
        if (clamps > 0) ccdSteps++
        clamped += clamps; hitCells += ccdState[1]; hitBones += ccdState[2]; deepMarks += deep.size
        if (!noErrors(gpu, "$name, пробой", state, deadLinks(state)) || !samePierce(state, gpu, bx, "$name, пробой")) return null
        if (bx.pierceOn) {
            pierceSteps++
            if (bx.boundsNow) boundsSteps++
            val count = state.pierceSnapshot().pierceA.size
            if (count > 0) { piercedSteps++; pierced += count }
            pierceFound += gpu.pierceFound
        }
        val x = state.exportContacts()
        val m = gpu.contactBuild()
        if (!noErrors(gpu, name, state, deadLinks(state)) || !sameBuild(gpu.contactList(), x, name)) return null
        builds++; nearPairs += bx.nearN; built += m
        if (bx.restOn) restSteps++
        if (bx.rampOn) rampSteps++
        for (c in 0 until m) kinds[x.kind[c].toInt()]++
        val (flags, rr) = gpu.buildPairs()
        for (p in 0 until bx.nearN) {
            if (rr[p] < x.contactRadius[bx.nearA[p]] + x.contactRadius[bx.nearB[p]]) { if (flags[p] != 0) cutTouching++ else cutExcluded++ }
        }
        return m
    }

    fun report(scene: String) {
        println("CUDA_SUBSTEP широкая фаза ($scene): обновлений $bpUpdates (полных $bpFull, со сборкой неподвижной сетки " +
            "$bpStatic), уехавших вершин $bpMoved, пар $bpPairs (новых $bpNew, уцелевших $bpKept) — побитово: список пар " +
            "(длина, порядок), привязки, подвижные вершины, записи обеих сеток")
        println("CUDA_SUBSTEP CCD ($scene): подшагов $builds, из них с обрезкой $ccdSteps — обрезано клеток $clamped (задетых " +
            "$hitCells, костей целиком $hitBones), глубоких с начала подшага $deepMarks — побитово: положения всех частиц, " +
            "глубокие с начала подшага, число обрезок")
        println("CUDA_SUBSTEP пробой ($scene): подшагов с поиском $pierceSteps, из них с пересчётом границ $boundsSteps, с " +
            "пробитыми рёбрами $piercedSteps — пробитых рёбер $pierced (найдено по парам с повторами $pierceFound) — побитово: " +
            "список пробитых рёбер (длина, порядок), границы отсева")
        println("CUDA_SUBSTEP сборка касаний ($scene): подшагов $builds, ближних пар $nearPairs, касаний $built (обычных " +
            "${kinds[0]}, своего организма ${kinds[3]}, упоров ${kinds[1]}); упор урезан у $cut пар ближе суммы радиусов " +
            "(касаются $cutTouching, исключены $cutExcluded), расстояние покоя бывших соседей в силе в $restSteps подшагах, " +
            "плавный старт — в $rampSteps — побитово: длина списка, концы, нормали, расстояния, виды, кости, скорости сближения, " +
            "множители")
    }
}

/**
 * Часть 7б: сборка касаний на растущих телах (кусок 5е) — плавный старт новорождённых клеток (contactRamp) против своего
 * организма. Мир роста части 6 (те же тела и зиготы), [ticks] тиков Kotlin с касаниями; в каждом подшаге с ближними парами
 * карта собирает список сама (ловушка beforeNote) — сверка побитово.
 */
private fun growthBuildCheck(pool: PhysicsWorkers?, gpu: CudaSubstep, h: Float, ticks: Int): Boolean {
    val (world, _) = growthWorld(pool) ?: return false
    val build = prepareOnly(world, gpu, h, ticks, "подготовка касаний роста") ?: return false
    // Без расстояния покоя (разрывов в росте нет) упор урезает только плавный старт.
    if (build.rampSteps == 0 || build.cut == 0 || build.restSteps != 0) {
        println("CUDA_SUBSTEP сборка касаний роста: плавный старт не проверен — подшагов с ним ${build.rampSteps}, урезанных " +
            "упоров ${build.cut}, подшагов с расстоянием покоя ${build.restSteps}")
        return false
    }
    build.report("растущие тела, $ticks тиков")
    return true
}

/**
 * Часть 7в: CCD на быстром столкновении (кусок 5ж) — сцена части 7, тела пары сближаются на [speed] связи за тик
 * (-Dcuda.ccdSpeed): удары внутри подшага, обрезка мягких клеток и костей целиком. Только подготовка касаний, как в 7б.
 */
private fun ccdCheck(pool: PhysicsWorkers?, gpu: CudaSubstep, h: Float, ticks: Int): Boolean {
    val speed = System.getProperty("cuda.ccdSpeed")?.toDoubleOrNull() ?: CCD_SPEED
    val (world, _) = contactWorld(pool, speed = speed)
    val build = prepareOnly(world, gpu, h, ticks, "подготовка касаний, быстрое столкновение") ?: return false
    if (build.ccdSteps == 0 || build.hitBones == 0) {
        println("CUDA_SUBSTEP CCD: обрезка не проверена — подшагов с обрезкой ${build.ccdSteps}, костей целиком ${build.hitBones}")
        return false
    }
    build.report("быстрое столкновение, сближение $speed связи за тик")
    return true
}

/** Сближение тел в сцене CCD (часть 7в), связей за тик. */
private const val CCD_SPEED = 10.0

/**
 * Только подготовка касаний на карте (CCD и сборка списка — [PrepareCheck]) в каждом подшаге [ticks] тиков мира [world]:
 * дальше Kotlin идёт один. Счёт покрытия или null при расхождении.
 */
private fun prepareOnly(world: StandWorld, gpu: CudaSubstep, h: Float, ticks: Int, name: String): PrepareCheck? {
    val st = world.world.state
    val build = PrepareCheck()
    var failed = false
    st.dbgContactHook = object : ContactSolveHook {
        override fun beforePairs(state: BodyState, step: Int) { if (!failed) build.beforePairs(state, gpu, h) }
        override fun beforeCcd(state: BodyState, step: Int) {
            if (!failed && !build.beforeCcd(state, gpu, h, "$name, широкая фаза, подшаг ${build.builds + 1}")) failed = true
        }
        override fun beforeNote(state: BodyState, step: Int) {
            if (!failed && build.afterPrepare(state, gpu, "$name, подшаг ${build.builds + 1}") == null) failed = true
        }
        override fun before(state: BodyState, step: Int) {}
        override fun after(state: BodyState, step: Int) {}
        override fun afterVelocities(state: BodyState, step: Int) {}
        override fun afterCancel(state: BodyState, step: Int) {}
    }
    repeat(ticks) { world.step() }
    st.dbgContactHook = null
    return if (failed) null else build
}

/**
 * Разбор расхождения списков пар широкой фазы: пары, что есть только на одной стороне, — с тем, что решает их судьбу у
 * Kotlin: связаны ли (ткань), подвижны ли концы, привязки и путь, радиусы, ячейки следа обоих концов.
 */
private fun pairsDiff(state: BodyState, g: CudaBroadphase.Result, k: ContactPairsSnapshot) {
    val gs = g.pairA.indices.map { g.pairA[it] to g.pairB[it] }.toSet()
    val ks = k.pairA.indices.map { k.pairA[it] to k.pairB[it] }.toSet()
    val ct = state.contacts ?: return
    val movers = k.movers.toSet()
    fun cells(v: Int) = k.gridKey.indices.filter { k.gridV[it] == v }.map { k.gridKey[it] }.map { ((it ushr 32) - (1 shl 20)) to ((it and 0xFFFFFFFFL) - (1 shl 20)) } +
        k.staticKey.indices.filter { k.staticV[it] == v }.map { "s" + ((k.staticKey[it] ushr 32) - (1 shl 20)) + "," + ((k.staticKey[it] and 0xFFFFFFFFL) - (1 shl 20)) }
    fun show(tag: String, p: Pair<Int, Int>) {
        val (a, b) = p
        println("  $tag (${a}, ${b}): связаны ${ct.isBonded(a, b)}, подвижны ${a in movers}/${b in movers}, invMass ${state.invMass[a]}/${state.invMass[b]}, " +
            "привязки (${k.bpX[a]}, ${k.bpY[a]}, ${k.bpSweep[a]}) и (${k.bpX[b]}, ${k.bpY[b]}, ${k.bpSweep[b]}), радиусы ${ct.contactRadiusOf(a)}/${ct.contactRadiusOf(b)}, " +
            "место (${state.px[a]}, ${state.py[a]}) и (${state.px[b]}, ${state.py[b]}), ячейки ${cells(a)} и ${cells(b)}")
    }
    (gs - ks).take(5).forEach { show("только на карте", it) }
    (ks - gs).take(5).forEach { show("только у Kotlin", it) }
}

/** Записи сетки широкой фазы (ячейка, вершина) на карте и у Kotlin — как множества (порядок записей ни на что не влияет). */
private fun sameEntries(name: String, what: String, gk: LongArray, gv: IntArray, kk: LongArray, kv: IntArray): Boolean {
    fun sorted(k: LongArray, v: IntArray) = k.indices.map { k[it] to v[it] }.sortedWith(compareBy({ it.first }, { it.second }))
    val a = sorted(gk, gv); val b = sorted(kk, kv)
    if (a == b) return true
    println("CUDA_SUBSTEP $name: записи $what расходятся — на карте ${a.size}, у Kotlin ${b.size}")
    return false
}

/**
 * Список касаний сборки на карте (кусок 5е) против списка Kotlin после подготовки (buildContacts / writeContact): длина
 * и каждое поле побитово; множитель нового касания — ноль, как пишет writeContact.
 */
private fun sameBuild(g: CudaSubstep.ContactList, x: ContactExport, name: String): Boolean {
    if (g.cI.size != x.count) { println("CUDA_SUBSTEP $name: касаний на карте ${g.cI.size}, у Kotlin ${x.count}"); return false }
    fun ints(what: String, a: IntArray, b: IntArray): Boolean {
        for (c in a.indices) if (a[c] != b[c]) { println("CUDA_SUBSTEP $name: $what расходится у касания #$c — карта ${a[c]}, Kotlin ${b[c]}"); return false }
        return true
    }
    fun floats(what: String, a: FloatArray, b: FloatArray): Boolean {
        for (c in a.indices) if (a[c].toRawBits() != b[c].toRawBits()) {
            println("CUDA_SUBSTEP $name: $what расходится у касания #$c — карта ${a[c]}, Kotlin ${b[c]}"); return false
        }
        return true
    }
    fun bytes(what: String, a: ByteArray, b: ByteArray): Boolean {
        for (c in a.indices) if (a[c] != b[c]) { println("CUDA_SUBSTEP $name: $what расходится у касания #$c — карта ${a[c]}, Kotlin ${b[c]}"); return false }
        return true
    }
    return ints("первый конец", g.cI, x.cI) && ints("второй конец", g.cJ, x.cJ) &&
        floats("нормаль x", g.nx, x.nx) && floats("нормаль y", g.ny, x.ny) && floats("расстояние упора", g.rr, x.rr) &&
        bytes("вид касания", g.kind, x.kind) && bytes("касание с костью", g.bone, x.bone) &&
        floats("скорость сближения", g.vn, x.vn) && floats("накопленный множитель", g.lamTot, x.lamTot) &&
        floats("перенесённый множитель", g.lamInit, x.lamInit) && floats("множитель", g.lam, FloatArray(g.lam.size))
}

/** Учёт импульса после касаний подшага (кусок 5д): удержанные частицы и корни групп. */
private fun sameGroups(st: BodyState, gpu: CudaSubstep, name: String): Boolean {
    val m = st.momentumSnapshot()
    val blocked = gpu.readBlocked()
    for (i in 0 until st.n) if ((blocked[i].toInt() != 0) != m.blocked[i]) {
        println("CUDA_SUBSTEP $name: удержанная частица расходится — #$i (карта ${blocked[i]}, Kotlin ${m.blocked[i]})"); return false
    }
    return sameRoots(st, gpu, name)
}

/** Групп учёта импульса из нескольких организмов (слиты касаниями) — по корням TickMomentum.groupRoots. */
private fun mergedGroups(st: BodyState): Int {
    val roots = st.momentumGroupRoots()
    val organismOfRoot = HashMap<Int, Int>()
    val merged = HashSet<Int>()
    for (i in 0 until st.n) {
        val o = st.organismOf[i]
        if (o < 0) continue
        val seen = organismOfRoot.putIfAbsent(roots[i], o)
        if (seen != null && seen != o) merged += roots[i]
    }
    return merged.size
}

private fun samePositions(st: BodyState, gpu: CudaSubstep, name: String): Boolean {
    val n = st.n
    val gx = FloatArray(n); val gy = FloatArray(n)
    gpu.readPositions(gx, gy)
    return sameFloats(name, "x, y", n, { i -> gx[i] to gy[i] }, { i -> st.px[i] to st.py[i] })
}

private fun sameIntegration(st: BodyState, gpu: CudaSubstep, name: String): Boolean {
    val n = st.n
    val ax = FloatArray(n); val ay = FloatArray(n); val vy = FloatArray(n)
    gpu.readPrev(ax, ay); gpu.readVy(vy)
    if (!sameFloats(name, "prevX, prevY", n, { i -> ax[i] to ay[i] }, { i -> st.prevX[i] to st.prevY[i] })) return false
    if (!sameFloats(name, "vy", n, { i -> vy[i] to vy[i] }, { i -> st.vy[i] to st.vy[i] })) return false
    val contact = gpu.readInContact()
    for (i in 0 until n) if ((contact[i].toInt() != 0) != st.inContact[i]) {
        println("CUDA_SUBSTEP $name: касание пола расходится у частицы #$i"); return false
    }
    return true
}

private inline fun sameFloats(name: String, what: String, n: Int, gpu: (Int) -> Pair<Float, Float>,
                              cpu: (Int) -> Pair<Float, Float>): Boolean {
    var bad = 0; var first = -1
    for (i in 0 until n) {
        val (gx, gy) = gpu(i); val (cx, cy) = cpu(i)
        if (!sameBits(gx, cx) || !sameBits(gy, cy)) { bad++; if (first < 0) first = i }
    }
    if (bad == 0) return true
    val (gx, gy) = gpu(first); val (cx, cy) = cpu(first)
    println("CUDA_SUBSTEP $name: $what РАСХОДЯТСЯ у $bad частиц — первая #$first: карта (%08x, %08x), Kotlin (%08x, %08x)"
        .format(gx.toRawBits(), gy.toRawBits(), cx.toRawBits(), cy.toRawBits()))
    return false
}

/** Списки у порога после ранних пределов: состав и порядок у каждого набора. */
private fun sameNear(st: BodyState, gpu: CudaSubstep, name: String, seams: Boolean): Boolean {
    val e = gpu.e
    val (all, counts) = gpu.nearLists()
    var items = 0
    val from = if (seams) e.seam else 0
    val to = if (seams) e.bucketCount else e.blockCount
    for (b in from until to) {
        if (e.active[b].toInt() == 0) continue
        val cpu = st.nearListOf(b)
        val card = all.copyOfRange(e.limStart[b], e.limStart[b] + counts[b])
        if (!cpu.contentEquals(card)) {
            println("CUDA_SUBSTEP $name: список у порога набора $b расходится — карта ${card.size} (${card.take(8)}), " +
                "Kotlin ${cpu.size} (${cpu.take(8)})")
            return false
        }
        items += cpu.size
    }
    println("CUDA_SUBSTEP $name: списки у порога — $items связей, как у Kotlin")
    return true
}

/** Отметки интегрирования: удержанные рамкой частицы и кости, задевшие рамку. */
private fun sameMarks(st: BodyState, gpu: CudaSubstep, name: String, before: BooleanArray): Boolean {
    val (blocked, bones) = st.drainIntegrateMarks()
    val gBlocked = gpu.readBlocked()
    var held = 0
    for (i in 0 until st.n) {
        if ((gBlocked[i].toInt() != 0) != blocked[i]) { println("CUDA_SUBSTEP $name: отметка рамки расходится у частицы #$i"); return false }
        if (blocked[i] && !before[i]) held++
    }
    val gBones = gpu.readBoneHits()
    val cardBones = gBones.indices.filter { gBones[it].toInt() != 0 }
    if (cardBones != bones.toList()) { println("CUDA_SUBSTEP $name: кости у рамки — карта $cardBones, Kotlin ${bones.toList()}"); return false }
    if (held > 0 || bones.isNotEmpty()) println("CUDA_SUBSTEP $name: рамка держала $held частиц и ${bones.size} костей — как у Kotlin")
    return true
}

/**
 * Флаги ядер — ноль. Событие топологии (флаг 4: разрыв, раздавливание) карта не исполняет, а Kotlin исполняет: дальше
 * сверять нечего, сцена для этой сверки не годится (рвёт связи [порванных с начала части]).
 */
private fun noErrors(gpu: CudaSubstep, name: String, st: BodyState, dead0: Int): Boolean {
    val err = gpu.errors()
    if (err == 0) return true
    val events = gpu.eventAt().withIndex().filter { it.value >= 0 }
    val at = events.take(5).map { "набор ${it.index} @${it.value}" }
    println("CUDA_SUBSTEP $name: флаги ядра $err${if (events.isNotEmpty()) " — события в ${events.size} наборах: $at" else ""}; " +
        "Kotlin порвал связей с начала части: ${deadLinks(st) - dead0}")
    return false
}

/** Средняя длина покоя живых связей. */
private fun meanRest(st: BodyState): Float {
    var sum = 0.0; var count = 0
    for (c in 0 until st.conCount) if (!st.conDead[c]) { sum += st.conRest[c]; count++ }
    return if (count == 0) 1.0f else (sum / count).toFloat()
}

/** Детерминированная встряска на ±[amp] по каждой оси (узор — как у jitter замера связей). */
private fun scaledJitter(st: BodyState, amp: Float) {
    for (i in 0 until st.n) {
        st.px[i] += ((i * 37) % 11 - 5) / 5.0f * amp
        st.py[i] += ((i * 53) % 13 - 6) / 6.0f * amp
    }
}

/** Порванных связей (conDead) в мире. */
private fun deadLinks(st: BodyState): Int { var d = 0; for (c in 0 until st.conCount) if (st.conDead[c]) d++; return d }

/**
 * Рамка мира впритык к телам: на [inset] внутрь от крайних краёв частиц (x ± радиус). Крайние частицы упираются в неё при
 * интегрировании, а сдвиг рамкой — не больше [inset] (доли длины связи), чтобы она не рвала связи: событие топологии
 * карта не исполняет. Рамка в 0.3 от крайних центров (первая попытка 27.11) сдвигала частицы на десять длин связи — Kotlin
 * порвал 482 связи.
 */
private fun tightBounds(st: BodyState, inset: Float) {
    var minX = Float.MAX_VALUE; var maxX = -Float.MAX_VALUE; var minY = Float.MAX_VALUE; var maxY = -Float.MAX_VALUE
    for (i in 0 until st.n) {
        val r = st.radius[i]
        minX = minOf(minX, st.px[i] - r); maxX = maxOf(maxX, st.px[i] + r)
        minY = minOf(minY, st.py[i] - r); maxY = maxOf(maxY, st.py[i] + r)
    }
    st.boundsMinX = minX + inset; st.boundsMaxX = maxX - inset; st.boundsMinY = minY + inset; st.boundsMaxY = maxY - inset
    st.boundsOn = true
}

/** Часть 3: время обхода. */
private fun times(st: BodyState, gpu: CudaSubstep, h: Float, pool: PhysicsWorkers?) {
    fun measure(reps: Int, run: () -> Unit): Double {
        repeat(reps) { run() }
        val samples = DoubleArray(3) {
            val t = System.nanoTime(); repeat(reps) { run() }
            (System.nanoTime() - t) / 1e6 / reps
        }
        samples.sort()
        return samples[1]
    }
    fun pass() { st.sweepBackwards = !st.sweepBackwards; st.slowConstraintsNow = true; st.blockIterationReference(h) }
    val saved = st.workers
    st.workers = null
    val one = measure(10, ::pass)
    var many = Double.NaN
    if (pool != null) { st.workers = pool; many = measure(20, ::pass) }
    st.workers = saved
    gpu.upload(st.exportSubstep(h))
    var back = false
    val run = { back = !back; gpu.iteration(back, slow = true) }
    gpu.timed(20, run)
    val estimate = gpu.timed(20, run)
    val reps = (100.0 / maxOf(estimate, 1e-3)).toInt().coerceIn(20, 100_000)
    val samples = DoubleArray(3) { gpu.timed(reps, run) }.sorted()
    println("CUDA_SUBSTEP время обхода: Kotlin %.3f мс в один поток, %.3f мс на %s; карта %.4f мс (%.4f–%.4f), %d нитей"
        .format(one, many, if (pool != null) "${pool.count} воркерах" else "—", samples[1], samples[0], samples[2], gpu.threads))
    // Из чего складывается время карты: части обхода и каждая стадия отдельным запуском (с загрузкой блока в общую память).
    fun median(r: () -> Unit): Double { gpu.timed(20, r); return DoubleArray(3) { gpu.timed(reps, r) }.sorted()[1] }
    val parts = listOf<Pair<String, () -> Unit>>(
        "блоки одним запуском" to { back = !back; gpu.blockPass(back, slow = true) },
        "швы одним запуском" to { back = !back; gpu.seamPass(back, slow = true) },
        "общий предел, блоки" to { gpu.stage(SubstepExport.STAGE_LIMITS_GLOBAL, false, seams = false) },
        "общий предел, швы" to { gpu.stage(SubstepExport.STAGE_LIMITS_GLOBAL, false, seams = true) },
    )
    println("CUDA_SUBSTEP   части: " + parts.joinToString("; ") { (name, r) -> "%s %.4f".format(name, median(r)) })
    for (seams in listOf(false, true)) {
        val line = (if (seams) 1..8 else 0..8).joinToString("; ") { s ->
            "%s %.4f".format(STAGE_NAMES[s], median { back = !back; gpu.stage(s, back, seams) })
        }
        println("CUDA_SUBSTEP   стадии ${if (seams) "швов" else "блоков"} по отдельности: $line")
    }
    // Скорости подшага (без касаний) и подшаг без касаний: обход блоков и скорости — подшаг не последний в тике.
    val fast = st.velocityFastNow(0)
    fun velocityCpu() { st.velocityBeginReference(h, fast); st.velocityEndReference(h, fast, false) }
    fun substepCpu() { pass(); velocityCpu() }
    st.workers = null
    val vOne = measure(20, ::velocityCpu); val sOne = measure(10, ::substepCpu)
    var vMany = Double.NaN; var sMany = Double.NaN
    if (pool != null) { st.workers = pool; vMany = measure(40, ::velocityCpu); sMany = measure(20, ::substepCpu) }
    st.workers = saved
    gpu.upload(st.exportSubstep(h), st.drainIntegrateMarks().first)
    val vGpu = median { gpu.velocityBegin(fast); if (!fast) gpu.velocityEnd(false) }
    val sGpu = median { back = !back; gpu.iteration(back, slow = true); gpu.velocityBegin(fast); if (!fast) gpu.velocityEnd(false) }
    println("CUDA_SUBSTEP время скоростей (%s проход): Kotlin %.3f мс в один поток, %.3f мс на воркерах; карта %.4f мс"
        .format(if (fast) "быстрый" else "обычный", vOne, vMany, vGpu))
    // Сопротивление среды (раз в тик, на последнем подшаге): Kotlin — removeTickJitter, applyNormalDrag, restoreTickJitter.
    fun dragCpu() = st.normalDragReference(h)
    st.workers = null
    val dOne = measure(20, ::dragCpu)
    var dMany = Double.NaN
    if (pool != null) { st.workers = pool; dMany = measure(40, ::dragCpu) }
    st.workers = saved
    gpu.upload(st.exportSubstep(h), st.drainIntegrateMarks().first)
    val dGpu = median { gpu.normalDrag() }
    println("CUDA_SUBSTEP время сопротивления среды (раз в тик): Kotlin %.3f мс в один поток, %.3f мс на воркерах; карта %.4f мс"
        .format(dOne, dMany, dGpu))
    println("CUDA_SUBSTEP   части сопротивления: " + gpu.normalDragParts.joinToString("; ") { (name, r) -> "%s %.4f".format(name, median(r)) })
    // Снятие импульса в конце тика (с потолком скорости): Kotlin — momentumCancel и clampSpeed.
    fun cancelCpu() = st.momentumCancelReference()
    st.workers = null
    val cOne = measure(20, ::cancelCpu)
    var cMany = Double.NaN
    if (pool != null) { st.workers = pool; cMany = measure(40, ::cancelCpu) }
    st.workers = saved
    gpu.upload(st.exportSubstep(h), st.drainIntegrateMarks().first)
    val cGpu = median { gpu.momentumCancel() }
    println("CUDA_SUBSTEP время снятия импульса (раз в тик): Kotlin %.3f мс в один поток, %.3f мс на воркерах; карта %.4f мс"
        .format(cOne, cMany, cGpu))
    println("CUDA_SUBSTEP   части снятия: " + gpu.momentumCancelParts.joinToString("; ") { (name, r) -> "%s %.4f".format(name, median(r)) })
    println(("CUDA_SUBSTEP время подшага без касаний: Kotlin %.3f мс в один поток, %.3f мс на воркерах; карта %.4f мс; " +
        "×%d подшагов — Kotlin %.2f / %.2f мс, карта %.2f мс").format(sOne, sMany, sGpu, SUBSTEPS, sOne * SUBSTEPS,
        sMany * SUBSTEPS, sGpu * SUBSTEPS))
}
