package io.github.some_example_name.physics.cuda

import io.github.some_example_name.physics.PhysicsWorkers
import io.github.some_example_name.physics.PhysicsWorld
import io.github.some_example_name.physics.deviceLawBroadphase
import io.github.some_example_name.physics.lab.stands.GenomeBodies
import io.github.some_example_name.physics.lab.stands.StandBody
import io.github.some_example_name.physics.lab.stands.StandWorld

/*
 * Часть 10 (этап 3, docs/CUDA_PORT.md): мир, который шагает устройством тика на карте (CudaTickDevice — тик решателя карты, тики
 * с событиями и отказы — за Kotlin), рядом с таким же миром, который шагает только Kotlin. Сцены — столкновения и поезда в
 * стенку на 0.5, 3 и 10 связей за тик (на быстрых — гибель и разрывы, то есть отброшенные тики и заливки заново), и поезд
 * со спящим рельефом (сон включён, неподвижные спят). Каждый тик — хэш физики, как в StateHash; в конце — снимок мира
 * целиком (PhysicsWorld.write): всё, что идёт в следующие тики и в сохранение, побитово.
 */

/** Тиков на сцену части 10. */
private const val DEVICE_TICKS = 40

/**
 * ЗАКОН ШИРОКОЙ ФАЗЫ КАРТЫ У ЭТАЛОНА (30.11, шаг 1 нового закона Kotlin — пометки событий и обновление пар по месту,
 * markPending). Карта пометок не разбирает: после событий её ближайшее обновление пар — целиком (BoundaryContacts.
 * deviceLawWhole). Поэтому сверки «карта = Kotlin» сверяют ЗАКОН КАРТЫ, а не биты Kotlin: на тике, который начала карта
 * ([took] — её счётчики тиков и продолжений посреди тика выросли), у эталона Kotlin пометки тоже дают перестройку целиком;
 * у эталона варианта Б так же — после учёта событий в конце подшага (DeferredTears.flush) и после пробуждения ударом.
 * Тики, которые Kotlin считал сам с начала (отказ, отброшенный тик), — по закону Kotlin у обоих. Опыт 30.11: без закона карты
 * у эталона сцены с событиями между тиками (рост, события между тиками, новые тела, выключатель) остались побитовыми, а
 * вариант Б разошёлся — поезд в стенку на 10 связей за тик на втором тике (у клетки касаний 28 против 32).
 */
private fun deviceLaw(world: StandWorld, took: Boolean) { if (took) world.world.state.deviceLawBroadphase() }

internal fun deviceScenes(pool: PhysicsWorkers?): Boolean {
    if (!deviceTwins("поезд в спящий рельеф, 0.5 связи за тик") { wallWorld(pool, speed = 0.5).first.also { sleepFixed(it.world) } }) return false
    // Рост: рождения раз в GROW_PERIOD тиков (заливка заново), между ними — дорастание (метки, мягкий старт касаний).
    if (!deviceTwins("рост тел геномов") { growthWorld(pool)!!.first }) return false
    // События игры между тиками (29.11, заливка по кускам): по одному перед каждым тиком обоим мирам.
    if (!deviceEventTwins(pool)) return false
    // Новые тела без разрывов (дописывание у Kotlin — по месту, без пересборки блоков): заливка по кускам с ростом массивов.
    if (!deviceEventTwins(pool, "новые тела", EventScene.GROW_ONLY, EVENT_TICKS, minGrown = 1)) return false
    // Удар в спящего: у каждой пары второе тело спит с начала, первое летит в него — пока не коснулось, тики со спящими
    // подвижными на карте; удар будит (флаг 2048) — тик за Kotlin.
    if (!deviceTwins("удар в спящих, 0.5 связи за тик") { sleepyTargets(contactWorld(pool, speed = 0.5)) }) return false
    // Покой: тела без толчка засыпают через SLEEP_TICKS тиков, дальше карта ведёт мир со спящими.
    if (!deviceTwins("тела засыпают в покое", ticks = SLEEP_SCENE_TICKS) { contactWorld(pool, speed = 0.0).first.also { it.world.sleepOn = true } }) return false
    for (speed in doubleArrayOf(0.5, 3.0, 10.0)) {
        if (!deviceTwins("столкновение, $speed связи за тик") { contactWorld(pool, speed = speed).first }) return false
        if (!deviceTwins("поезд в стенку, $speed связи за тик") { wallWorld(pool, speed = speed).first }) return false
    }
    // Выключатель посреди прогона (кусок 30): широкую фазу, которую держала карта, Kotlin забирает и ведёт дальше по месту.
    if (!deviceSwitchTwins("столкновение, 0.5 связи за тик") { contactWorld(pool, speed = 0.5).first }) return false
    if (!deviceSwitchTwins("рост тел геномов") { growthWorld(pool)!!.first }) return false
    // Вариант Б (29–30.11): события посреди тика карта делает сама — побитово с эталоном варианта Б в Kotlin и две карты
    // побитово друг с другом. Сцены — те, где у старого пути были события посреди тика: на 3 связи за тик столкновение даёт
    // разрывы пределов, на 10 у столкновения и поезда в стенку — гибель касанием и пробой (поезд на 3 событий не даёт).
    if (!deviceBTwins("столкновение, 3.0 связи за тик") { contactWorld(pool, speed = 3.0).first }) return false
    if (!deviceBTwins("столкновение, 10.0 связи за тик") { contactWorld(pool, speed = 10.0).first }) return false
    if (!deviceBTwins("поезд в стенку, 10.0 связи за тик") { wallWorld(pool, speed = 10.0).first }) return false
    // Удар в спящих (кусок 3): карта встаёт после сборки касаний подшага, Kotlin будит, карта готовит касания заново — точно,
    // как Kotlin (события пределов и касаний здесь — по варианту Б).
    if (!deviceBTwins("удар в спящих, 0.5 связи за тик", wakes = true) { sleepyTargets(contactWorld(pool, speed = 0.5)) }) return false
    if (!deviceBTwins("удар в спящих, 3.0 связи за тик", wakes = true) { sleepyTargets(contactWorld(pool, speed = 3.0)) }) return false
    // Рост у спящих (рождения между тиками, удары по спящим): все пути варианта Б вместе, как в мире игры.
    if (!deviceBTwins("рост у спящих", ticks = GROW_BY_SLEEPERS_TICKS, wakes = true) { growthBySleepers(pool) }) return false
    // Мышцы посреди событий: несколько остановок в тике с плавностью мышц клеток (досчёт — запусками по одному).
    if (!deviceBTwins("столкновение мышечных тел, 10.0 связи за тик") { muscleCollision(pool) }) return false
    return true
}

/**
 * Выключатель посреди прогона (кусок 30): карта ведёт мир, на тике [off] её выключают — широкую фазу, которую она держала,
 * Kotlin забирает (CudaTickDevice.releaseBroadphase) и дальше ведёт по месту сам, — на тике [on] включают новое устройство.
 * Без переноса Kotlin продолжил бы по своим прежним данным с годными признаками. Побитово с миром только Kotlin: хэш физики
 * каждый тик, снимок мира в конце.
 */
private fun deviceSwitchTwins(scene: String, off: Int = 15, on: Int = 25, build: () -> StandWorld): Boolean {
    val a = build(); val b = build()
    val first = CudaTickDevice(eventsOn = false); val second = CudaTickDevice(eventsOn = false)
    a.world.tickDevice = first
    try {
        for (t in 0 until DEVICE_TICKS) {
            if (t == off) { a.world.tickDevice = null; first.close() }
            if (t == on) a.world.tickDevice = second
            val d = if (t < off) first else if (t >= on) second else null
            val took = (d?.deviceTicks ?: 0L) + (d?.midTicks ?: 0L)
            a.step()
            deviceLaw(b, d != null && d.deviceTicks + d.midTicks > took)
            b.step()
            val sa = a.world.state; val sb = b.world.state
            val ha = CudaTick.physicsHash(sa.px, sa.py, sa.vx, sa.vy, sa.n)
            val hb = CudaTick.physicsHash(sb.px, sb.py, sb.vx, sb.vy, sb.n)
            if (ha != hb || sa.n != sb.n) {
                println("CUDA_SUBSTEP выключатель ($scene), тик ${t + 1}: хэш физики — с картой $ha, Kotlin $hb; до выключения: " +
                    "${first.report()}; после включения: ${second.report()}")
                whereDiffers(sa, sb)
                return false
            }
        }
        val wa = snapshot(a.world); val wb = snapshot(b.world)
        if (!wa.contentEquals(wb)) {
            val at = (0 until minOf(wa.size, wb.size)).firstOrNull { wa[it] != wb[it] } ?: minOf(wa.size, wb.size)
            println("CUDA_SUBSTEP выключатель ($scene): снимок мира расходится с байта $at (длина ${wa.size} и ${wb.size})")
            whereDiffers(a.world.state, b.world.state)
            return false
        }
    } finally {
        a.world.tickDevice = null
        first.close(); second.close()
    }
    if (first.deviceTicks == 0L || second.deviceTicks == 0L) {
        println("CUDA_SUBSTEP выключатель ($scene): карта не взяла тиков до выключения или после включения — не проверено; " +
            "${first.report()}; ${second.report()}")
        return false
    }
    println("CUDA_SUBSTEP выключатель ($scene): карта на тиках 1–$off и ${on + 1}–$DEVICE_TICKS (на карте ${first.deviceTicks} и " +
        "${second.deviceTicks}; широкая фаза осталась на карте при заливке ${first.bpKept + second.bpKept} раз), между ними Kotlin — " +
        "побитово с миром Kotlin: хэш физики каждый тик, снимок мира в конце")
    return true
}

/** Тиков сцены «события между тиками»: восемь событий по кругу, шесть кругов. */
private const val EVENT_TICKS = 48

/**
 * СОБЫТИЯ ИГРЫ МЕЖДУ ТИКАМИ (29.11, заливка по кускам, docs/CUDA_PORT.md): столкновение тел геномов и растущее тело рядом; перед
 * каждым тиком обоим мирам — одно событие по кругу, как у стенда событий (CudaEventBench): гибель клетки, разрыв связи,
 * рождение клетки, свободная частица (добавить и убрать), новое тело, удаление тела, уплотнение. Хэш физики каждый тик и
 * снимок мира в конце — побитово с миром Kotlin: и заливка по кускам, и то, что ещё идёт целиком. Без заливок по кускам
 * сцена не проверила бы своё — тогда она красная.
 */
private fun deviceEventTwins(pool: PhysicsWorkers?, scene: String = "события между тиками",
                             schedule: IntArray = EventScene.ALL, ticks: Int = EVENT_TICKS, minGrown: Int = 0): Boolean {
    val a = EventScene(pool, schedule); val b = EventScene(pool, schedule)
    val device = CudaTickDevice(eventsOn = false)
    a.sw.world.tickDevice = device
    try {
        for (t in 0 until ticks) {
            a.event(t); b.event(t)
            val took = device.deviceTicks + device.midTicks
            a.sw.step()
            deviceLaw(b.sw, device.deviceTicks + device.midTicks > took)
            b.sw.step()
            val sa = a.sw.world.state; val sb = b.sw.world.state
            val ha = CudaTick.physicsHash(sa.px, sa.py, sa.vx, sa.vy, sa.n)
            val hb = CudaTick.physicsHash(sb.px, sb.py, sb.vx, sb.vy, sb.n)
            if (ha != hb || sa.n != sb.n) {
                println("CUDA_SUBSTEP устройство ($scene), тик ${t + 1} (событие «${EventScene.NAMES[schedule[t % schedule.size]]}»): " +
                    "хэш физики — с картой $ha, Kotlin $hb; ${device.report()}")
                whereDiffers(sa, sb)
                return false
            }
        }
        val wa = snapshot(a.sw.world); val wb = snapshot(b.sw.world)
        if (!wa.contentEquals(wb)) {
            val at = (0 until minOf(wa.size, wb.size)).firstOrNull { wa[it] != wb[it] } ?: minOf(wa.size, wb.size)
            println("CUDA_SUBSTEP устройство ($scene): снимок мира расходится с байта $at (длина ${wa.size} и ${wb.size}); ${device.report()}")
            whereDiffers(a.sw.world.state, b.sw.world.state)
            return false
        }
    } finally {
        a.sw.world.tickDevice = null
        device.close()
    }
    if (device.deviceTicks == 0L || device.patches == 0L || device.grownBodies < minGrown) {
        println("CUDA_SUBSTEP устройство ($scene): тиков на карте ${device.deviceTicks}, заливок по кускам ${device.patches}, из " +
            "них с новым телом ${device.grownBodies} (нужно не меньше $minGrown) — не проверено; ${device.report()}")
        return false
    }
    println("CUDA_SUBSTEP устройство ($scene): $ticks тиков, событий ${a.done} (${schedule.distinct().joinToString(", ") { EventScene.NAMES[it] }}), " +
        "заливок по кускам с новым телом ${device.grownBodies}, ${device.report()} — побитово с миром Kotlin: хэш физики каждый " +
        "тик, снимок мира в конце")
    return true
}

/**
 * Мир сцены «события между тиками» и его события: два одинаково построенных мира получают одни и те же события. [schedule] —
 * события по кругу (номера в [NAMES]).
 */
private class EventScene(pool: PhysicsWorkers?, private val schedule: IntArray = ALL) {
    val sw: StandWorld
    private val live: MutableList<io.github.some_example_name.physics.lab.stands.StandBody>
    private val grower: io.github.some_example_name.physics.lab.stands.StandBody?
    private val order: IntArray
    private var nextBirth = 0
    private val fresh = io.github.some_example_name.physics.lab.stands.GenomeBodies.entries.filter { it.cells in 80..200 }
        .sortedBy { it.slug }.take(4).map { io.github.some_example_name.physics.lab.stands.GenomeBodies.shape(it.slug) }
    private val box: DoubleArray
    private var freshX: Double
    private var lastFree = -1
    /** Событий, которые случились (а не пропущены: убивать или рождать было некого). */
    var done = 0; private set

    init {
        val (w, bodies) = contactWorld(pool, speed = 0.5)
        sw = w; live = bodies.toMutableList()
        box = sw.contentBox()
        // Растущее тело — только если в расписании есть рождения: его рождения снимают временные связи роста через очередь
        // разрывов, и Kotlin дописывает новое тело полной сборкой блоков (без него — по месту).
        if (2 in schedule) {
            val shapes = io.github.some_example_name.physics.lab.stands.GenomeBodies
            val growEntry = shapes.entries.filter { it.cells in 200..400 }.minBy { it.slug }
            val g = sw.growing(shapes.shape(growEntry.slug), box[2] + 40.0, (box[1] + box[3]) / 2, seed = 0)
            grower = g
            order = g.growth!!.order.order
            g.growth = null // рождения ведёт сцена, а не StandWorld
            val st = sw.world.state
            while (nextBirth < order.size / 2) { val c = g.particle(order[nextBirth++]); if (st.cellUnborn[c]) sw.world.activate(c) }
        } else { grower = null; order = IntArray(0) }
        freshX = box[2] + 40.0
    }

    fun event(t: Int) {
        val world = sw.world; val st = world.state
        val r = t / schedule.size
        when (schedule[t % schedule.size]) {
            0 -> {
                val kd = live[(r * 7919) % live.size]
                var cell = kd.first + (r * 31) % kd.count
                for (guard in 0 until kd.count) { if (!st.cellDead[cell]) break; cell = kd.first + (cell - kd.first + 1) % kd.count }
                if (!st.cellDead[cell]) { world.kill(cell); done++ }
            }
            1 -> {
                val ec = world.edgeCount
                var e = ((r.toLong() * 104729L + 11L) % ec).toInt()
                for (guard in 0 until ec) { if (!world.isEdgeDead(e)) break; e = (e + 1) % ec }
                if (!world.isEdgeDead(e)) { world.killEdge(e); done++ }
            }
            2 -> {
                while (nextBirth < order.size && !st.cellUnborn[grower!!.particle(order[nextBirth])]) nextBirth++
                if (nextBirth < order.size) { world.activate(grower!!.particle(order[nextBirth++])); done++ }
            }
            3 -> {
                val fx = (box[0] + (box[2] - box[0]) * ((r * 37) % 100) / 100.0) * PER_GAME
                val fy = (box[3] + 10.0) * PER_GAME
                lastFree = world.addFree(fx.toFloat(), fy.toFloat(), st.radius[0]); done++
            }
            4 -> if (lastFree >= 0) { world.removeFree(lastFree); lastFree = -1; done++ }
            5 -> {
                val shape = fresh[r % fresh.size]
                live += sw.body(shape, freshX, box[1] - 40.0)
                freshX += 2 * shape.lx.maxOf { kotlin.math.abs(it) } + 8.0
                done++
            }
            6 -> if (live.size > 2) { world.removeBody(live.removeAt((r * 4099 + 17) % live.size).bodyId); done++ }
            else -> if (world.removedParticles > 0) { world.compact(); done++ }
        }
    }

    companion object {
        val NAMES = arrayOf("гибель клетки", "разрыв связи", "рождение клетки", "свободная +", "свободная −", "новое тело",
            "удаление тела", "уплотнение")
        /** Все события по кругу. */
        val ALL = IntArray(NAMES.size) { it }
        /**
         * Без разрывов, гибели и рождений: новое тело и свободная частица. Рождение снимает временные связи роста через очередь
         * разрывов, а с непустой очередью Kotlin дописывает тело полной сборкой блоков (BodyAppend) — тогда заливка целиком.
         */
        val GROW_ONLY = intArrayOf(5, 3, 4)
        private val PER_GAME = io.github.some_example_name.physics.lab.stands.PHYSICS_PER_GAME
    }
}

/** Тиков сцены «рост у спящих»: тела дорастают за несколько десятков тиков и дальше толкают спящих соседей. */
private const val GROW_BY_SLEEPERS_TICKS = 120

/** Зазор между краем взрослого растущего тела и спящим соседом, единиц игры: меньше нуля — дорастая, тело в него упрётся. */
private const val GROW_BY_SLEEPERS_GAP = -0.3

/**
 * Рост у спящих (вариант Б, все пути вместе — как в мире игры, где организмы растут вплотную друг к другу и к уснувшим): тела
 * геномов со стадиями растут от зиготы, рядом с каждым — спящее тело другого генома у края взрослого. Рождения идут между
 * тиками (заливка по кускам), новорождённые толкают спящего — удар будит (остановка на ударе, кусок 3). Сцена «рост тел
 * геномов» со сном этого не давала: тела там врозь, и за 120 тиков у неё не было ни одной остановки.
 */
private fun growthBySleepers(pool: PhysicsWorkers?): StandWorld {
    val growers = GenomeBodies.entries.filter { it.cells in 80..300 && it.stages > 2 }.shuffled(java.util.Random(20261127L)).take(4)
        .map { GenomeBodies.shape(it.slug) }.filter { it.genome != null }
    val others = GenomeBodies.entries.filter { it.cells in 80..200 }.shuffled(java.util.Random(20261130L)).take(growers.size)
        .map { GenomeBodies.shape(it.slug) }
    check(growers.isNotEmpty() && others.size == growers.size) { "CUDA_SUBSTEP рост у спящих: нет тел геномов" }
    val w = StandWorld(pool)
    val sleepers = ArrayList<StandBody>()
    var cx = 0.0
    for (k in growers.indices) {
        val s = growers[k]; val o = others[k]
        cx += s.halfWidth + 2.0
        val z = s.genome!!.zygote
        w.growing(s, cx + s.x[z], s.y[z], seed = z, period = 4, batch = 0)
        val ox = cx + s.halfWidth + GROW_BY_SLEEPERS_GAP + o.halfWidth
        sleepers += w.body(o, ox, 0.0)
        cx = ox + o.halfWidth + 2.0
    }
    w.world.sleepOn = true
    for (b in sleepers) w.world.sleepNow(b.particle(0))
    return w
}

/**
 * Столкновение мышечных тел (30.11): три пары тел геномов с мышцами на 10 связей за тик навстречу; мышцы каждые два тика то
 * сокращаются, то отпускают (0.5 и 1.5, как у стендов толпы). Событий в тике несколько, и тики с ними — с плавностью мышц
 * клеток: после первой остановки (граф тика) досчёт идёт запусками по одному, и хостовая часть подшага, поставленного за
 * остановкой (очистка списков плавности на последнем), видна — без её отката вторая карта сверки (без подглядывания)
 * расходится с эталоном. У сцен столкновений без мышц плавности нет, а у сцен роста — событий по одному на тик.
 */
private fun muscleCollision(pool: PhysicsWorkers?): StandWorld {
    val shapes = GenomeBodies.entries.filter { it.cells in 80..400 && it.muscles > 0 }.shuffled(java.util.Random(20261130L)).take(6)
        .map { GenomeBodies.shape(it.slug) }
    check(shapes.size == 6 && shapes.all { it.muscleGroups > 0 }) { "CUDA_SUBSTEP столкновение мышечных тел: тел с мышцами меньше шести" }
    val w = StandWorld(pool).also { it.noSleep() }
    val bodies = ArrayList<StandBody>()
    var x = 0.0
    for (p in 0 until 3) {
        val a = shapes[2 * p]; val b = shapes[2 * p + 1]
        val ax = x + a.halfWidth; val bx = ax + a.halfWidth + 1.0 + b.halfWidth
        bodies += w.body(a, ax, 0.0).also { w.kick(it, 10.0, 0.0) }
        bodies += w.body(b, bx, 0.0).also { w.kick(it, -10.0, 0.0) }
        x = bx + b.halfWidth + 6.0
    }
    w.during(0, DEVICE_TICKS) { t -> for ((i, b) in bodies.withIndex()) w.muscles(b, if ((t / 2 + i) % 2 == 0) 0.5f else 1.5f) }
    return w
}

/** Тиков сцены «тела засыпают в покое»: засыпание — через SLEEP_TICKS (60) тиков покоя, дальше мир со спящими. */
private const val SLEEP_SCENE_TICKS = 100

/** Сон включён, второе тело каждой пары (летит к первому, но его толчок снят) спит с начала. */
private fun sleepyTargets(scene: Pair<StandWorld, List<io.github.some_example_name.physics.lab.stands.StandBody>>): StandWorld {
    val (w, bodies) = scene
    w.world.sleepOn = true
    for (k in 1 until bodies.size step 2) {
        val b = bodies[k]
        for (q in 0 until b.count) { val i = b.particle(q); w.world.setVelocity(i, 0.0f, 0.0f) }
        w.world.sleepNow(b.particle(0))
    }
    return w
}

/** Сон включён, неподвижные частицы (рельеф) усыплены сразу — как StaticTerrain в игре. */
private fun sleepFixed(world: PhysicsWorld) {
    world.sleepOn = true
    val st = world.state
    for (i in 0 until st.n) if (st.restInvMass[i] == 0.0f && !st.cellDead[i] && !st.cellUnborn[i]) world.sleepNow(i)
}

private fun deviceTwins(scene: String, ticks: Int = DEVICE_TICKS, build: () -> StandWorld): Boolean {
    val a = build(); val b = build()
    val device = CudaTickDevice(eventsOn = false)
    a.world.tickDevice = device
    try {
        for (t in 0 until ticks) {
            val took = device.deviceTicks + device.midTicks
            a.step()
            deviceLaw(b, device.deviceTicks + device.midTicks > took)
            b.step()
            val sa = a.world.state; val sb = b.world.state
            val ha = CudaTick.physicsHash(sa.px, sa.py, sa.vx, sa.vy, sa.n)
            val hb = CudaTick.physicsHash(sb.px, sb.py, sb.vx, sb.vy, sb.n)
            if (ha != hb || sa.n != sb.n) {
                println("CUDA_SUBSTEP устройство ($scene), тик ${t + 1}: хэш физики — с картой $ha, Kotlin $hb; ${device.report()}" +
                    "; последнее продолжение посреди тика — с подшага ${device.lastMidStep}")
                whereDiffers(sa, sb)
                return false
            }
        }
        val wa = snapshot(a.world); val wb = snapshot(b.world)
        if (!wa.contentEquals(wb)) {
            val at = (0 until minOf(wa.size, wb.size)).firstOrNull { wa[it] != wb[it] } ?: minOf(wa.size, wb.size)
            println("CUDA_SUBSTEP устройство ($scene): снимок мира расходится с байта $at (длина ${wa.size} и ${wb.size}); ${device.report()}")
            whereDiffers(a.world.state, b.world.state)
            return false
        }
    } finally {
        a.world.tickDevice = null
        device.close()
    }
    if (device.deviceTicks == 0L) { println("CUDA_SUBSTEP устройство ($scene): ни одного тика на карте — не проверено; ${device.report()}"); return false }
    val st = a.world.state
    val asleep = (0 until st.organismCount).count { st.sleep.isAsleep(it) }
    println("CUDA_SUBSTEP устройство ($scene): $ticks тиков, ${device.report()}; в конце спит организмов $asleep — побитово с " +
        "миром Kotlin: хэш физики каждый тик, снимок мира в конце")
    return true
}

/**
 * ВАРИАНТ Б (решение автора 29.11, docs/CUDA_PORT.md «Вариант Б»): тик с событием пределов длины карта досчитывает сама — гасит
 * связи ребра и его треугольники в миг события, учёт (отметка разрыва, контур, пределы соседних связей, деление организма,
 * кольца мышц) делает Kotlin в конце подшага события, с подшага s + 1 карта идёт с ним. ОТЛИЧИЕ ЗАКОНА КАРТЫ ОТ KOTLIN —
 * только время учёта: у Kotlin он сразу, посреди прохода пределов. Поэтому трещина у карты за подшаг растёт не дальше одного
 * кольца клеток (у Kotlin соседи разрыва сразу становятся краем и рвутся в том же проходе), свежий край раны сталкивается
 * со следующего подшага. Сверка «карта = Kotlin» на тиках с событиями сверяет теперь закон карты, а не биты Kotlin:
 *  - мир с картой — побитово с ЭТАЛОНОМ ВАРИАНТА Б в Kotlin (BodyState.deferredTears, DeferredTears.kt): хэш физики каждый
 *    тик. Эталон берёт отложенный учёт на тех тиках, которые карта досчитала сама; тики, отданные Kotlin (событие касаний
 *    посреди тика, отказ), и у эталона — по закону Kotlin. Тик, отданный Kotlin после учёта (запасной путь), эталон
 *    повторить не может: дальше сверка — без него;
 *  - второй такой же мир на втором устройстве карты — побитово с первым каждый тик (детерминизм варианта Б: события в
 *    проходе пределов идут по порядку внутри набора, список на хосте — по номеру связи; вторая досчитывает без
 *    подглядывания — итог не зависит от того, сколько подшагов хост поставил за остановкой);
 *  - широкая фаза у эталона — законом карты (после событий обновление пар целиком), см. [deviceLaw];
 *  - разница законов — мир Kotlin с отложенным учётом на каждом тике против мира Kotlin без него (печатается худшее за
 *    сцену: погибших рёбер, положения в радиусах частицы, импульс мира к сумме модулей, наибольшая скорость). Порогов на
 *    неё нет: это закон, а не ошибка;
 *  - карта сделала события сама (тиков варианта Б больше нуля), иначе сцена не проверила своё.
 */
private fun deviceBTwins(scene: String, ticks: Int = DEVICE_TICKS, wakes: Boolean = false, build: () -> StandWorld): Boolean {
    val a = build(); val c = build(); val ref = build(); val lawB = build(); val plain = build()
    // Закон варианта Б целиком в Kotlin — отложенный учёт на каждом тике (без тиков, отданных Kotlin): с ним мерится
    // разница законов, без примеси запасного пути карты.
    lawB.world.state.deferredTears = io.github.some_example_name.physics.DeferredTears()
    val da = CudaTickDevice(eventsOn = true); val dc = CudaTickDevice(eventsOn = true)
    // Вторая карта досчитывает тик без подглядывания: все подшаги за остановкой — холостые запуски. Хостовая часть холостого
    // подшага (30.11: очистка списков плавности на последнем) не должна менять итог — у первой карты таких запусков ноль или
    // один, смотря по времени, у второй — все.
    dc.resumeAll = true
    a.world.tickDevice = da; c.world.tickDevice = dc
    val deferred = io.github.some_example_name.physics.DeferredTears()
    // Журналы событий по подшагам у карты и у эталона: при расхождении — первый подшаг, где события разные.
    val cardLog = ArrayList<String>(); val refLog = ArrayList<String>()
    da.bLog = cardLog; deferred.log = refLog
    // Тиков, сверенных с эталоном побитово (до запасного пути, если он был); первый тик варианта Б.
    var refTicks = 0; var refLost = -1; var firstB = -1
    var worstDead = 0; var deadA = 0; var deadP = 0; var worstMax = 0.0; var worstMean = 0.0; var worstMom = 0.0
    var speedA = 0.0; var speedP = 0.0
    // Погибших рёбер по тикам у закона Б и у Kotlin — тики, где число сменилось у кого-то из них.
    val series = StringBuilder(); var lastA = -1; var lastP = -1
    try {
        for (t in 0 until ticks) {
            val cardTicks = da.deviceTicks; val fallbacks = da.bFallbacks; val bt = da.bTicks; val mids = da.midTicks
            a.step(); c.step()
            if (firstB < 0 && da.bTicks > bt) firstB = t + 1
            val sa = a.world.state; val sc = c.world.state
            val ha = CudaTick.physicsHash(sa.px, sa.py, sa.vx, sa.vy, sa.n)
            val hc = CudaTick.physicsHash(sc.px, sc.py, sc.vx, sc.vy, sc.n)
            if (ha != hc || sa.n != sc.n) {
                println("CUDA_SUBSTEP вариант Б ($scene), тик ${t + 1}: две карты разошлись — $ha и $hc; ${da.report()}")
                whereDiffers(sa, sc)
                return false
            }
            if (refLost < 0) {
                if (da.bFallbacks > fallbacks) refLost = t + 1
                else {
                    // Эталон — тем же законом, каким шёл этот тик мира с картой.
                    ref.world.state.deferredTears = if (da.deviceTicks > cardTicks) deferred else null
                    deviceLaw(ref, da.deviceTicks > cardTicks || da.midTicks > mids)
                    ref.step()
                    val sr = ref.world.state
                    val hr = CudaTick.physicsHash(sr.px, sr.py, sr.vx, sr.vy, sr.n)
                    if (ha != hr || sa.n != sr.n) {
                        println("CUDA_SUBSTEP вариант Б ($scene), тик ${t + 1}: хэш физики с картой $ha, у эталона варианта Б $hr " +
                            "(отложено эталоном событий ${deferred.deferred}); ${da.report()}")
                        val k = (0 until minOf(cardLog.size, refLog.size)).firstOrNull { cardLog[it] != refLog[it] }
                            ?: minOf(cardLog.size, refLog.size)
                        println("  события по подшагам (подшаг:разрывы|гибель|пробой): записей у карты ${cardLog.size}, у эталона " +
                            "${refLog.size}; первое отличие — №$k: карта «${cardLog.getOrNull(k)?.take(300)}», эталон " +
                            "«${refLog.getOrNull(k)?.take(300)}»")
                        val sleepDiff = (0 until minOf(sa.organismCount, sr.organismCount))
                            .filter { sa.sleep.isAsleep(it) != sr.sleep.isAsleep(it) }
                        if (sleepDiff.isNotEmpty()) println("  сон разошёлся у организмов ${sleepDiff.take(10)} (с картой спят: " +
                            "${sleepDiff.take(10).map { sa.sleep.isAsleep(it) }})")
                        val q = (0 until minOf(sa.n, sr.n)).firstOrNull { sa.vx[it].toRawBits() != sr.vx[it].toRawBits() }
                        if (q != null) for ((name, x) in listOf("с картой" to sa, "эталон" to sr)) println("  частица #$q ($name): организм " +
                            "${x.organismOf[q]} спит ${x.sleep.isAsleep(x.organismOf[q])}, обратная масса ${x.invMass[q]}, мёртвая " +
                            "${x.cellDead[q]}, x ${x.px[q]} prevX ${x.prevX[q]} vx ${x.vx[q]} дрожь ${x.tickJitterX[q]}")
                        whereDiffers(sa, sr)
                        return false
                    }
                    refTicks++
                }
            }
            // Мир закона Б — закон карты на каждом тике: отложенный учёт и широкая фаза законом карты.
            deviceLaw(lawB, true)
            lawB.step(); plain.step()
            val g = lawGap(lawB.world, plain.world)
            if (g.any { it.isNaN() || it.isInfinite() }) {
                println("CUDA_SUBSTEP вариант Б ($scene), тик ${t + 1}: нечисло в мире закона Б; ${da.report()}"); return false
            }
            if (g[0].toInt() != lastA || g[1].toInt() != lastP) {
                lastA = g[0].toInt(); lastP = g[1].toInt(); series.append(" ").append(t + 1).append(":").append(lastA).append("/").append(lastP)
            }
            val dd = kotlin.math.abs(g[0].toInt() - g[1].toInt())
            if (dd >= worstDead) { worstDead = dd; deadA = g[0].toInt(); deadP = g[1].toInt() }
            worstMax = maxOf(worstMax, g[2]); worstMean = maxOf(worstMean, g[3]); worstMom = maxOf(worstMom, g[4])
            speedA = maxOf(speedA, g[5]); speedP = maxOf(speedP, g[6])
        }
    } finally {
        a.world.tickDevice = null; c.world.tickDevice = null
        da.close(); dc.close()
    }
    // Сцена удара в спящих проверяет пробуждение на карте (кусок 3): остановки на ударе должны быть.
    if (wakes && da.bWakes == 0L) {
        println("CUDA_SUBSTEP вариант Б ($scene): ни одной остановки на ударе по спящему — не проверено; ${da.report()}")
        return false
    }
    if (!wakes && (da.bTicks == 0L || da.bEvents == 0L || deferred.deferred == 0L)) {
        println("CUDA_SUBSTEP вариант Б ($scene): карта не сделала ни одного события сама (у эталона отложено ${deferred.deferred}) — " +
            "не проверено; ${da.report()}")
        return false
    }
    println("CUDA_SUBSTEP вариант Б ($scene): $ticks тиков, первый с событием на карте — $firstB; побитово с эталоном варианта Б " +
        "$refTicks тиков (событий у эталона ${deferred.deferred}" +
        (if (refLost > 0) "; с тика $refLost — запасной путь, дальше без эталона" else "") + "), две карты побитово друг с " +
        "другом; разница законов (Kotlin с отложенным учётом на каждом тике против Kotlin, худшее за сцену): погибших рёбер " +
        "$deadA и $deadP, положения — наибольшее %.3f и "
            .format(worstMax) + "среднее %.4f радиуса частицы, импульс мира %.2e к сумме модулей, наибольшая скорость %.3f и %.3f; "
            .format(worstMean, worstMom, speedA, speedP) + "погибших рёбер по тикам (тик: Б/Kotlin):$series; " + da.report())
    return true
}

/**
 * Закон двух миров одного строения ([a] — с картой, [b] — Kotlin): погибших рёбер у каждого, наибольшее и среднее
 * расхождение положений живых частиц (в радиусах частицы), разность импульсов мира к сумме модулей импульса, наибольшая
 * скорость у каждого.
 */
private fun lawGap(a: PhysicsWorld, b: PhysicsWorld): DoubleArray {
    val sa = a.state; val sb = b.state
    var deadA = 0; var deadB = 0
    for (e in 0 until a.edgeCount) if (a.isEdgeDead(e)) deadA++
    for (e in 0 until b.edgeCount) if (b.isEdgeDead(e)) deadB++
    val n = minOf(sa.n, sb.n)
    var max = 0.0; var sum = 0.0; var cnt = 0
    var pax = 0.0; var pay = 0.0; var pbx = 0.0; var pby = 0.0; var mod = 0.0
    var va = 0.0; var vb = 0.0
    for (i in 0 until n) {
        if (sa.cellDead[i] || sb.cellDead[i] || sa.cellUnborn[i] || sb.cellUnborn[i]) continue
        val r = maxOf(1e-6, sa.radius[i].toDouble())
        val d = kotlin.math.hypot((sa.px[i] - sb.px[i]).toDouble(), (sa.py[i] - sb.py[i]).toDouble()) / r
        max = maxOf(max, d); sum += d; cnt++
        va = maxOf(va, kotlin.math.hypot(sa.vx[i].toDouble(), sa.vy[i].toDouble()))
        vb = maxOf(vb, kotlin.math.hypot(sb.vx[i].toDouble(), sb.vy[i].toDouble()))
        val ma = if (sa.invMass[i] > 0.0f) 1.0 / sa.invMass[i] else 0.0
        val mb = if (sb.invMass[i] > 0.0f) 1.0 / sb.invMass[i] else 0.0
        pax += ma * sa.vx[i]; pay += ma * sa.vy[i]; pbx += mb * sb.vx[i]; pby += mb * sb.vy[i]
        mod += ma * kotlin.math.hypot(sa.vx[i].toDouble(), sa.vy[i].toDouble())
    }
    val mom = kotlin.math.hypot(pax - pbx, pay - pby) / maxOf(1e-12, mod)
    return doubleArrayOf(deadA.toDouble(), deadB.toDouble(), max, if (cnt > 0) sum / cnt else 0.0, mom, va, vb)
}

/** Разбор расхождения снимка: первое расходящееся поле мира (с картой — [a], Kotlin — [b]) и номер в нём. */
internal fun whereDiffers(a: io.github.some_example_name.physics.BodyState, b: io.github.some_example_name.physics.BodyState) {
    val floats = listOf("px" to (a.px to b.px), "py" to (a.py to b.py), "prevX" to (a.prevX to b.prevX), "prevY" to (a.prevY to b.prevY),
        "vx" to (a.vx to b.vx), "vy" to (a.vy to b.vy), "invMass" to (a.invMass to b.invMass), "sleepAnchorX" to (a.sleepAnchorX to b.sleepAnchorX),
        "sleepAnchorY" to (a.sleepAnchorY to b.sleepAnchorY), "tickJitterX" to (a.tickJitterX to b.tickJitterX),
        "tickJitterY" to (a.tickJitterY to b.tickJitterY), "contactPressure" to (a.contactPressure to b.contactPressure),
        "flowVX" to (a.flowVX to b.flowVX), "flowVY" to (a.flowVY to b.flowVY), "orgSleepDrift2" to (a.orgSleepDrift2 to b.orgSleepDrift2),
        "conRest" to (a.conRest to b.conRest), "triRestArea2" to (a.triRestArea2 to b.triRestArea2), "muscleScaleOf" to (a.muscleScaleOf to b.muscleScaleOf),
        "conCellScale" to (a.conCellScale to b.conCellScale), "triCellScale" to (a.triCellScale to b.triCellScale))
    for ((name, p) in floats) {
        val (x, y) = p
        if (x.size != y.size) { println("  поле $name: длины ${x.size} и ${y.size}"); continue }
        val k = x.indices.firstOrNull { x[it].toRawBits() != y[it].toRawBits() } ?: continue
        val o = if (k < a.n) a.organismOf[k] else -1
        println("  поле $name расходится у #$k (организм $o${if (o >= 0 && k < a.n) ", спит ${a.sleep.isAsleep(o)}, обратная масса ${a.invMass[k]}" else ""}): " +
            "с картой ${x[k]}, Kotlin ${y[k]}")
    }
    val bools = listOf("inContact" to (a.inContact to b.inContact), "crushedCell" to (a.crushedCell to b.crushedCell))
    for ((name, p) in bools) {
        val k = p.first.indices.firstOrNull { p.first[it] != p.second.getOrNull(it) } ?: continue
        println("  поле $name расходится у #$k")
    }
    val ints = listOf("contactPressureN" to (a.contactPressureN to b.contactPressureN), "trapTicks" to (a.trapTicks to b.trapTicks),
        "foldTicks" to (a.foldTicks to b.foldTicks), "calmTicks" to (a.sleep.calmTicks to b.sleep.calmTicks))
    for ((name, p) in ints) {
        val k = p.first.indices.firstOrNull { p.first[it] != p.second.getOrNull(it) } ?: continue
        println("  поле $name расходится у #$k: ${p.first[k]} и ${p.second.getOrNull(k)}")
    }
    val holds = listOf("conHold" to (a.conHold to b.conHold), "triHold" to (a.triHold to b.triHold))
    for ((name, p) in holds) {
        val k = p.first.indices.firstOrNull { p.first[it] != p.second.getOrNull(it) } ?: continue
        println("  поле $name расходится у #$k")
    }
}

/** Снимок мира (PhysicsWorld.write: уплотняет мир — звать в конце). */
private fun snapshot(world: PhysicsWorld): ByteArray {
    val bytes = java.io.ByteArrayOutputStream()
    java.io.DataOutputStream(bytes).use { world.write(it) }
    return bytes.toByteArray()
}
