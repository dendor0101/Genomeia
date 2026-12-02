package io.github.some_example_name.physics

/**
 * ОТДАЧА КОСТИ В ПРЕДЕЛЕ ДЛИНЫ — закон с 01.12.2026 (находка 44, вариант А; решение автора).
 *
 * Предел длины у связи «кость — мягкая клетка» кость не мнёт: всю поправку берёт мягкая клетка (правило 16.11,
 * applyLinkLimitCorrection). Отдачу кости — импульс мягкой клетки с обратным знаком — до 01.12 не прикладывал никто: её
 * «за тик возвращал учёт импульса» (TickMomentum). Не возвращал в двух случаях (отчёты автора 26.11, находка 44):
 *  - тело касается стенки, террейна, спящего или рамки — учёт выключает группу на весь тик, и тело толкало само себя
 *    вдоль стенки (организм 4: +1.21 связи/тик за 115 тиков касания);
 *  - внутри тика учёта нет вовсе: кусок с костью, у которого связи кость–ткань всё время за пределом, каждый подшаг
 *    откатывался назад, среда тормозила испорченную скорость, учёт записывал это внешним — кусок летал тысячи тиков.
 *
 * Теперь отдачу получает кость как твёрдое тело. Предел копит её на своей клетке кости ([BodyState.boneKickX],
 * [BodyState.boneKickY]: масса × сдвиг — так же, как импульс поправки мягкой клетки), а после последнего прохода
 * пределов подшага (solveSubsteps) каждая задетая кость сдвигается на ΣJ/M и поворачивается на Στ/I вокруг своего
 * центра масс. Импульс и момент тела сохраняются в самой стадии, учёту нечего возвращать. Поза кости остаётся жёсткой:
 * поворот вторым порядком (sin ≈ θ, cos − 1 ≈ −θ²/2) меняет расстояния лишь на θ⁴/8, без тригонометрии.
 *
 * ПОЧЕМУ КОПИТЬ НА КЛЕТКЕ, А НЕ НА КОСТИ. Кость у границы блока набирает отдачу в блоках одной чётности, которые идут
 * на разных воркерах одновременно, и общий накопитель на кость пришлось бы делить. У клетки её связи решает один набор
 * за раз, а наборы и проходы идут в одном порядке при любом числе воркеров — порядок слагаемых один, биты одни.
 *
 * КТО ЗАДЕТ. Предел отмечает кость в списке своего потока ([BoneKickSink]): у мира — общий, у воркера — в черновике,
 * у тени острова — свой. Приложение обходит все списки. Кость из двух списков во второй раз видит нулевую отдачу (её
 * погасил первый) и ничего не пишет; порядок приложения у разных костей не важен — они не делят клеток.
 *
 * ПОЧЕМУ ПОСЛЕ ВСЕХ ПРОХОДОВ, А НЕ ПОСЛЕ КАЖДОГО. Кость у границы блока проецирует шов, а отдачу ей дают и блоки, и
 * шов, и общий проход. Одна точка на подшаг — до касаний и восстановления скоростей — видит всё сразу: касания и
 * скорости считаются по кости, получившей отдачу, а не по смятой или отставшей.
 */

/** Кости с отдачей у одного потока — без повторов, в порядке первой отдачи. Пишет только свой поток. */
internal class BoneKickSink {
    private var stamp = IntArray(0)
    private var pass = 1
    var items = IntArray(16); private set
    var count = 0; private set
    /** Отдач с последнего слияния в BodyState.boneKickHits. */
    var kicks = 0L

    fun note(b: Int) {
        kicks++
        if (b >= stamp.size) stamp = stamp.copyOf(maxOf(b + 1, stamp.size * 2, 64))
        if (stamp[b] == pass) return
        stamp[b] = pass
        if (count == items.size) items = items.copyOf(count * 2)
        items[count++] = b
    }

    fun clear() { count = 0; pass++ }
}

/**
 * Накопители отдачи — по числу частиц. До островов и подшагов, в потоке мира: тени делят массив по ссылке, и
 * перевыделение посреди тика оторвало бы их запись от мира. Между стадиями там нули — перевыделить можно в любой тик.
 */
internal fun BodyState.ensureBoneKicks() {
    if (boneKickX.size >= n) return
    boneKickX = FloatArray(n); boneKickY = FloatArray(n)
}

/**
 * Отдача предела — задетым костям, как твёрдым телам. После последнего прохода пределов подшага, до касаний: в потоке
 * мира (с черновиками его воркеров) или тени острова.
 */
internal fun BodyState.applyBoneKicks() {
    applyBoneKicksOf(boneKickSink)
    // У тени воркеров нет (IslandKit.beginTick обнуляет parallelPhysicsState).
    val p = parallelPhysicsState ?: return
    for (k in 0 until p.kickSinkCount) applyBoneKicksOf(p.kickSink(k))
}

private fun BodyState.applyBoneKicksOf(sink: BoneKickSink) {
    if (sink.kicks == 0L) return
    boneKickHits += sink.kicks; sink.kicks = 0
    val items = sink.items
    for (x in 0 until sink.count) applyBoneKick(items[x])
    sink.clear()
}

/**
 * Кость [b] получает накопленную на её клетках отдачу: сдвиг центра масс на ΣJ/M и поворот на Στ/I вокруг него.
 * Двигаются, как в касаниях (BoundaryContacts.updateBone, RigidContactBatch), только подвижные клетки кости
 * (обратная масса больше нуля и кость включена); их масса — 1/invMass. Отдача гасится у всех клеток кости.
 */
private fun BodyState.applyBoneKick(b: Int) {
    val ids = rigidBones[b]
    if (ids.isEmpty()) return
    val px = px; val py = py; val inv = invMass; val bo = boneOf; val kx = boneKickX; val ky = boneKickY
    lengthsBeforeLoop(px.size or py.size or inv.size or bo.size or kx.size or ky.size or ids.size)
    // Начало отсчёта — первая клетка кости: числа порядка размера кости, а не мира (см. projectBone).
    val ox = px[ids[0]]; val oy = py[ids[0]]
    // Один проход: масса, центр масс, Σ m r² и отдача с её моментом — относительно начала отсчёта.
    var m = 0.0f; var mx = 0.0f; var my = 0.0f; var mr2 = 0.0f
    var jx = 0.0f; var jy = 0.0f; var tq = 0.0f
    for (i in ids) {
        val rx = px[i] - ox; val ry = py[i] - oy
        val kxi = kx[i]; val kyi = ky[i]
        if (kxi != 0.0f || kyi != 0.0f) {
            kx[i] = 0.0f; ky[i] = 0.0f
            jx += kxi; jy += kyi
            tq += rx * kyi - ry * kxi
        }
        val w = inv[i]
        if (w <= 0.0f || bo[i] != b) continue
        val mi = 1.0f / w
        m += mi; mx += mi * rx; my += mi * ry
        mr2 += mi * (rx * rx + ry * ry)
    }
    // Второй раз из другого списка — отдача уже приложена. Кость без подвижных клеток стоит на опоре: отдача — в опору.
    if (m <= 0.0f || (jx == 0.0f && jy == 0.0f && tq == 0.0f)) return
    val cx = mx / m; val cy = my / m
    // Вокруг центра масс: момент инерции — по теореме Штейнера, момент отдачи — за вычетом c × ΣJ.
    val inertia = mr2 - m * (cx * cx + cy * cy)
    val torque = tq - (cx * jy - cy * jx)
    val tx = jx / m; val ty = jy / m
    val arm = SPIN_MIN_ARM * linkScale
    val angle = if (inertia > m * (arm * arm)) torque / inertia else 0.0f
    val sin = angle
    val cosMinusOne = -0.5f * angle * angle
    var moved = 0
    for (i in ids) {
        val w = inv[i]
        if (w <= 0.0f || bo[i] != b) continue
        val rx = px[i] - ox - cx; val ry = py[i] - oy - cy
        px[i] += tx + cosMinusOne * rx - sin * ry
        py[i] += ty + sin * rx + cosMinusOne * ry
        moved++
    }
    boneKickBones++; boneKickCells += moved
}

/**
 * Откат острова: отдача, накопленная тенью до события, гаснет вместе с её подшагами (остров пойдёт с миром заново).
 * Отдача лежит только на клетках костей из списка тени.
 */
internal fun BodyState.dropBoneKicks() {
    val sink = boneKickSink
    val kx = boneKickX; val ky = boneKickY
    for (x in 0 until sink.count) for (i in rigidBones[sink.items[x]]) { kx[i] = 0.0f; ky[i] = 0.0f }
    boneKickDrops += sink.count
    sink.kicks = 0
    sink.clear()
}
