package io.github.some_example_name.physics.cuda

import io.github.some_example_name.physics.PhysicsWorkers
import io.github.some_example_name.physics.PhysicsWorld
import io.github.some_example_name.physics.lab.stands.StandWorld

/*
 * Часть 10 (этап 3, CUDA_PORT.md): мир, который шагает устройством тика на карте (CudaTickDevice — тик решателя карты, тики
 * с событиями и отказы — за Kotlin), рядом с таким же миром, который шагает только Kotlin. Сцены — столкновения и поезда в
 * стенку на 0.5, 3 и 10 связей за тик (на быстрых — гибель и разрывы, то есть отброшенные тики и заливки заново), и поезд
 * со спящим рельефом (сон включён, неподвижные спят). Каждый тик — хэш физики, как в StateHash; в конце — снимок мира
 * целиком (PhysicsWorld.write): всё, что идёт в следующие тики и в сохранение, побитово.
 */

/** Тиков на сцену части 10. */
private const val DEVICE_TICKS = 40

internal fun deviceScenes(pool: PhysicsWorkers?): Boolean {
    if (!deviceTwins("поезд в спящий рельеф, 0.5 связи за тик") { wallWorld(pool, speed = 0.5).first.also { sleepFixed(it.world) } }) return false
    // Рост: рождения раз в GROW_PERIOD тиков (заливка заново), между ними — дорастание (метки, мягкий старт касаний).
    if (!deviceTwins("рост тел геномов") { growthWorld(pool)!!.first }) return false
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
    val first = CudaTickDevice(); val second = CudaTickDevice()
    a.world.tickDevice = first
    try {
        for (t in 0 until DEVICE_TICKS) {
            if (t == off) { a.world.tickDevice = null; first.close() }
            if (t == on) a.world.tickDevice = second
            a.step(); b.step()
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
    val device = CudaTickDevice()
    a.world.tickDevice = device
    try {
        for (t in 0 until ticks) {
            a.step(); b.step()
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
