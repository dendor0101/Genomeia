package io.github.some_example_name.physics

import kotlin.math.abs
import kotlin.math.sqrt

internal fun BodyState.solveTick(observer: StepObserver?) {
    // Острова по замеру (IslandChooser.kt): время решает, как считать, но не что получится — биты те же.
    val auto = islandsMode == ISLANDS_AUTO
    val tickStart = if (auto) { islandsOn = islandChooser.wantIslands(); System.nanoTime() } else 0L
    // Каждый тик, с островами и без: запас широкой фазы острова годен, только если остров был и в прошлом тике.
    islandPhysTick++
    // Кости, потерявшие клетку или внутреннюю связь с прошлого тика, — до всех стадий. См. BoneSplit.kt.
    splitDirtyBones()
    // Накопители отдачи кости — до островов: тени делят их по ссылке. См. BoneKicks.kt.
    ensureBoneKicks()
    // Пересборка после разрывов стоит В САМОМ КОНВЕЙЕРЕ, а не в обёртке над ним.
    // Сначала она была в stepOnce — и не срабатывала в проверках вовсе, потому
    // что стенд зовёт simulate() напрямую: связи помечались порванными сотнями,
    // а убито было ноль. Та же ошибка уже подводила с пересборкой стадий.
    //
    // Сейчас поверхность обновляется локально сразу после повреждения, иначе
    // контакт пропустит вновь открывшийся контур. Полное уплотнение рабочих
    // списков остаётся в конце тика: рвётся обычно пучок связей за один удар.
    java.util.Arrays.fill(contactPressure, 0.0f)
    java.util.Arrays.fill(contactPressureN, 0)
    java.util.Arrays.fill(crushedCell, false)
    if (tearsPending) refreshSurface()
    // Воркеры могли подставить снаружи после сборки контактов: отдаём каждый тик.
    contacts?.workers = activeWorkers
    // Номер прохода поиска пар — до переполнения, здесь, до островов: см. BoundaryContacts.renewQueryMarks.
    contacts?.renewQueryMarks()
    contacts?.dbgTimeOn = dbgTimeOn
    val h = DT / SUBSTEPS
    // Совместный опыт минимальной частоты: контакты 32, момент и среда 1 раз за тик.
    observer?.beginTick()
    // Мышь и мышцы будят свои организмы до учёта импульса: обратная масса одна на тик.
    wakeByInput()
    // Положения в начале тика: средняя скорость за тик нужна сопротивлению среды. См. TickMotion.
    beginTickMotion()
    if (cancelSpinOn) { tick0(); prepareAwakeSpans(); momentumBegin(); tick1(16) }
    if (cancelSpinOn) noteJointsMomentum()
    // «ОСТРОВА» (TickScope.kt, IslandRun.kt, docs/physics/islands.md): подшаги островов — по воркерам, каждый остров
    // целиком на тени мира, потом подшаги мира. Острова не меняют биты: каждая область начинает подшаги с той же фазы
    // обхода связей и касаний, что и мир без островов. Остров с событием топологии откатывается и идёт с миром.
    val sweep0 = sweepBackwards
    tick0(); val islands = partitionIslands(observer != null); tick1(24)
    var aborted = 0
    if (islands > 0) {
        tick0(); aborted = runIslands(h, sweep0, ++islandTick); tick1(23)
        enterWorldScope()
        sweepBackwards = sweep0
    }
    islandsLastTick = islands - aborted
    if (islands == 0) islandCellsLastTick = 0
    solveSubsteps(h, observer)
    if (islands > 0) { scopeParticles = -1; setTickScope(SCOPE_ALL) }
    // Пластика — РАЗ В ТИК, после всех подшагов: течение медленное, внутри тика
    // ему делать нечего, а цена умножилась бы на число подшагов.
    refreshSurface()
    tick0(); applyPlasticity(DT); tick1(18)
    tick0(); burstByPressure(); removePersistentInversions(); tick1(19)
    // Один проход упаковки за тик. Контактная топология уже актуальна;
    // упаковка нужна плотным рабочим массивам и чтению состояния стенда.
    if (tearsPending && compactionDue()) { tick0(); rebuildTimed(); tick1(11) }
    // Засыпание — в самом конце тика, когда все скорости и вся топология этого тика готовы.
    tick0(); updateSleep(); tick1(20)
    if (islands > 0) clearIslands()
    if (watchCell >= 0) watchReport()
    if (auto) islandChooser.record(System.nanoTime() - tickStart, islands)
}

/**
 * Подшаги тика по текущей области (TickScope.kt): без островов — по всему миру, как всегда. [fromStep] — с какого подшага:
 * не 0 только у продолжения тика устройства посреди тика (DeviceTick.kt, resumeDeviceTick).
 */
internal fun BodyState.solveSubsteps(h: Float, observer: StepObserver?, fromStep: Int = 0) {
    // Продолжение тика устройства (DeviceTick.kt) идёт мимо solveTick. У тени острова накопители — мира, их не трогать.
    if (islandRun == null) ensureBoneKicks()
    for (step in fromStep until SUBSTEPS) {
        // Площади и изгиб — раз в SLOW_CONSTRAINT_PERIOD подшагов, с шагом во столько же: см. MaterialParameters.
        slowConstraintsNow = step % SLOW_CONSTRAINT_PERIOD == 0
        // Длина покоя мышцы доезжает до своего значения за тик, а не прыгает в первом
        // же подшаге — см. muscleScaleOf.
        updateMuscleScale((step + 1).toFloat() / SUBSTEPS)
        // Мышцы клеток — так же, по подшагам: см. MuscleDriver.applyCellScaleLerp.
        tick0(); applyCellScaleLerp(step, SUBSTEPS); tick1(22)
        // Дорастание молодой ткани — тоже по подшагам: см. BodyGrowth.applyGrowthLerp.
        applyGrowthLerp(step, SUBSTEPS)
        // Удар или разрыв прошлого подшага будит спящих: см. BodySleep.
        applyWakeRequests()
        // КОНТАКТ ПРИКЛАДЫВАЕТСЯ К СКОРОСТИ ДО ИНТЕГРИРОВАНИЯ, как гравитация.
        // Почему именно так и что было раньше — см. toVelocity в solveContacts.
        if (contacts != null && contactsOn && CONTACT_BEFORE_INTEGRATE) {
            contacts!!.bindBones(if (bonesRigid) boneOf else null, rigidBones)
            contacts!!.prepare(px, py, prevX, prevY, vx, vy, invMass)
            contacts!!.updateBones(px, py, invMass,
                if (bonesRigid) boneOf else null, rigidBones)
            contacts!!.solveContacts(px, py, vx, vy, invMass, h, 1.0f, toVelocity = true)
        }
        // Скобка вокруг ВНУТРЕННИХ стадий: центр масс до и после. Внешние силы
        // (среда, пол, вязкость) идут ниже по скоростям и в скобку не попадают.
        var beforeX = 0.0f
        var beforeY = 0.0f
        // Только когда тело не держат: при активной тяге посылка «центр масс не
        // должен двигаться» неверна, и поправка даёт растяжение (см. константу).
        val cancel = CANCEL_INTERNAL_DRIFT && dragId < 0
        // Интегрирование идёт внутри обхода блоков, по блоку перед его ограничениями
        // (см. solveBlockedIteration). Отдельным проходом — только когда до обхода
        // нужна сумма проинтегрированных координат (снятие сноса).
        if (cancel) { tick0(); integrate(h); tick1(15) }
        if (cancel) {
            for (i in 0 until n) { beforeX += px[i]; beforeY += py[i] }
            dragShiftX = 0.0f; dragShiftY = 0.0f
        }

        // Обход связей меняет направление КАЖДЫЙ подшаг — см. sweepBackwards.
        // Ставится здесь, а не внутри solveConstraints, чтобы фаза шла ровно по
        // подшагам и не зависела от того, сколько раз стадию позвали снаружи.

        // См. SWEEP_FLIP: раз в подшаг или каждый проход.
        if (sweepFlip == 1) sweepBackwards = !sweepBackwards
        // Внутренние ограничения, затем единственный контактный проход подшага.
        // Импульс учитывается TickMomentum на протяжении тика; коррекция в конце.
        for (iter in 0 until SOLVER_ITERS) {
            if (sweepFlip == 2) sweepBackwards = !sweepBackwards
            solveBlockedIteration(h, integrate = iter == 0 && !cancel)

        }
        // Временные связи между телами (липучка) — после внутренних, до пределов длины. См. Joints.kt.
        // Тело с липучкой в остров не идёт, поэтому связи — только в мире (TickScope.kt).
        if (islandCount == 0 || sleep.scope == SCOPE_WORLD) solveJoints(h)
        // ПРЕДЕЛ ДЛИНЫ ПОВТОРНО, УЖЕ ПОСЛЕ КОСТИ.
        //
        // Первый вызов стоит после solveConstraints, но проекция кости идёт ПОЗЖЕ
        // и способна снова растянуть связь сверх предела — она ставит вершины на
        // жёсткую позу, ни на что не оглядываясь. А от этого предела зависит
        // непроницаемость границы: два соседних граничных круга перекрываются,
        // только пока расстояние между ними не больше суммы радиусов. Растянутая
        // костью связь оставляет в мембране щель, и сквозь неё можно воткнуть
        // чужое тело — что и наблюдалось при резком рывке за кость.
        // Без временных связей позиции после общего прохода за швами не менялись: повтор не нужен.
        if (jointActiveN > 0 || constraintBlocks?.hasSeams() != true) { tick0(); dbgMark(); solveLinkMaxLength(); dbgMeasure(4, h); tick1(2) }
        // ОТДАЧА КОСТИ — после последнего прохода пределов, до касаний и скоростей: кость получает импульс, который
        // предел отдал мягким клеткам. Стадия та же, что у предела (разбор по стадиям видит их вместе). См. BoneKicks.kt.
        if (bonesRigid) { tick0(); dbgMark(); applyBoneKicks(); dbgMeasure(4, h); tick1(2) }

        // Снять импульс и момент, внесённые ВНУТРЕННИМИ стадиями. Контакты стоят в том
        // же цикле, но их смещения копятся отдельно и не снимаются: контакт внешний
        // для организма и передаёт импульс между телами законно. См. InternalMomentum.
        tick0(); dbgMark();  dbgMeasure(12, h); tick1(8)

        dbgMark(); if (cancel) cancelInternalDrift(beforeX, beforeY); dbgMeasure(12, h)

        // Закрываем перемещения внутренних ограничений контактом до восстановления скоростей.
        solveContactStage(step, h)

        // Восстановление скоростей вместе со снимком для учёта импульса — один проход.
        // См. FusedPasses.
        tick0()
        // На всех подшагах, кроме последнего, частицам без контакта хватает одного прохода. См. FusedPasses.
        val fastVelocity = step != SUBSTEPS - 1 && velocityFastAllowed()
        if (fastVelocity) { markVelocityTouched(); velocityPassFast(h) } else velocityPassBefore(h)
        // Хватка (присоска-чашка) — после снимка скоростей: учёт импульса видит её внешней силой, как пол.
        applyGrip(h)
        // Гравитация мира — так же внешней силой в окне учёта импульса. См. applyGravity.
        applyGravity(h)
        tick1(17); tick0()
        // Отскок: позиционная часть удар гасит целиком, см. solveRestitution.
        dbgMarkV()
        val cr = contacts
        // После гибели в этом подшаге касания задетых организмов пропускаются внутри (BoundaryContacts.staleContact).
        if (cr != null && contactsOn) cr.solveRestitution(px, py, vx, vy, invMass)
        dbgMeasureV(7); dbgMarkV()
        // Тело под мышью в остров не идёт: тяга — только в мире (TickScope.kt).
        if (islandCount == 0 || sleep.scope == SCOPE_WORLD) applyDragVelocity(h)
        if (step == SUBSTEPS - 1) applyViscosity(h * SUBSTEPS)
        dbgMeasureV(8); dbgMarkV()
        // Сопротивление раз в тик видит СРЕДНЮЮ скорость за тик, а не фазу дребезга
        // последнего подшага: иначе дребезг выпрямляется в ровный дрейф. См. TickMotion.
        if (step == SUBSTEPS - 1) { removeTickJitter(); applyNormalDrag(h * SUBSTEPS); restoreTickJitter() }
        dbgMeasureV(10); dbgMarkV()
        // Отскок от пола, изотропная среда (раз в тик), потолок скорости и учёт внешнего
        // импульса — один проход. Учёт внешнего импульса теперь в таймере «скорости и
        // среда», а не «учёт импульса». См. FusedPasses.
        if (fastVelocity) finishVelocityTouched() else velocityPassAfter(step == SUBSTEPS - 1, h * SUBSTEPS)
        dbgContactHook?.afterVelocities(this, step)
        dbgMeasureV(11); tick1(9)
        if (cancelSpinOn && step == SUBSTEPS - 1) {
            tick0()
            momentumCancel()
            // Коррекция тоже меняет скорости: потолок должен оставаться последним.
            clampSpeed()
            tick1(16)
            dbgContactHook?.afterCancel(this, step)
        }
        // Эталон варианта Б карты (только сверка): учёт событий пределов длины этого подшага — здесь, в его конце.
        deferredTears?.flush(this, step)
        observer?.afterSubstep(step)
        dbgSubstepHook?.invoke(step)
    }
}

/**
 * Касания подшага [step] — после внутренних стадий, до восстановления скоростей: контур, кости у рамки, подготовка пар
 * (широкая фаза, CCD, пробой, список касаний), сон и учёт импульса, массы костей, решение, гибель и пробой, ориентация
 * контура. Отдельной функцией — чтобы сверка решателя на карте (опыт с CUDA, CUDA_PORT.md) звала тот же код, а не копию.
 */
internal fun BodyState.solveContactStage(step: Int, h: Float) {
    val finalContacts = prepareContactStage(step) ?: return
    dbgContactHook?.before(this, step)
    finalContacts.solveContacts(px, py, vx, vy, invMass, h)
    dbgContactHook?.after(this, step)
    tick1(7)
    finishContactStage(finalContacts)
}

/**
 * Стадия касаний до решения: контур, кости у рамки, подготовка пар, сон, учёт импульса, массы костей. Касания, если стадия
 * идёт, иначе null. Части solveContactStage — отдельно, чтобы сверка на карте останавливала Kotlin прямо перед решением.
 */
internal fun BodyState.prepareContactStage(step: Int): BoundaryContacts? {
    refreshSurface()
    val finalContacts = contacts
    if (wallHits.size != 0) resolveBoneBounds(finalPass = false)
    if (finalContacts == null || !contactsOn) return null
    tick0()
    // Пары обновляются на чётных подшагах и сразу после любого изменения контура.
    finalContacts.skipCandidatesNow = (step and 1) == 1 && structureVersion == contactsVersion
    contactsVersion = structureVersion
    // Состав костей — до подготовки: обрезка по времени удара откатывает кость целиком. См. gatherCcdBones.
    finalContacts.bindBones(if (bonesRigid) boneOf else null, rigidBones)
    // Сверка на карте: точки внутри подготовки — до обновления списка пар и после него, до CCD (лямбды — только при ловушке).
    val hook = dbgContactHook
    finalContacts.dbgBeforePairs = if (hook == null) null else { { hook.beforePairs(this, step) } }
    finalContacts.dbgBeforeCcd = if (hook == null) null else { { hook.beforeCcd(this, step) } }
    finalContacts.prepare(px, py, prevX, prevY, vx, vy, invMass, continuing = false)
    // УДАР БУДИТ СПЯЩЕГО ДО РЕШЕНИЯ КОНТАКТА. Спящий заморожен (обратная масса 0): решённый
    // так контакт — удар о стену, налетевшая частица отскакивает, импульс не передан, а
    // проснувшийся в следующем подшаге стоит (ClientInputsCheck: импульс цели 0 против
    // удара без сна). Проснувшемуся — свои массы, контакты готовятся заново; редко — только
    // в подшаге, где касание кого-то будит.
    if (noteSleepContacts(finalContacts)) {
        applyWakeRequests()
        // Эталон варианта Б карты (только сверка): у карты пары после пробуждения — целиком (BoundaryContacts.deviceLawWhole).
        if (deferredTears != null) finalContacts.deviceLawWhole()
        finalContacts.prepare(px, py, prevX, prevY, vx, vy, invMass, continuing = false)
    }
    tick1(6); tick0()
    dbgContactHook?.beforeNote(this, step)
    if (cancelSpinOn) noteContactsMomentum(finalContacts)
    finalContacts.updateBones(px, py, invMass, if (bonesRigid) boneOf else null, rigidBones)
    tick1(13); tick0()
    return finalContacts
}

/** Стадия касаний после решения: гибель и пробой (события топологии), контур, ориентация. */
internal fun BodyState.finishContactStage(finalContacts: BoundaryContacts) {
    contactsStale = false
    finalContacts.clearStale()
    val deferred = deferredTears
    // Эталон варианта Б карты (только сверка, DeferredTears.kt): гибель и пробой — в конце подшага.
    if (deferred != null && (finalContacts.killN > 0 || finalContacts.pierceN > 0)) deferred.deferContacts(finalContacts)
    else {
        if (finalContacts.killN > 0) {
            // Гибель — событие топологии: тень острова откатывается раньше любых пометок (так же начинает applyKills).
            if (islandRun != null) islandAbort()
            // Касания устарели только у организмов, задетых гибелью, — номера до деления (BoundaryContacts.markStaleOrganisms).
            finalContacts.markStaleOrganisms(organismCount)
            applyKills(finalContacts); contactsStale = true
        }
        if (finalContacts.pierceN > 0) applyPierce(finalContacts)
    }
    refreshSurface()
    tick0()
    solveBoundaryOrientationStage()
    tick1(14)
}

/** Единственная последовательность стадий, общая для окна и проверок.
 * Сначала load/reset, затем step. Ввод (цели мышц, захват) выставляет адаптер до step.
 * Отдельные стадии доступны стендам для проверки импульса; обычный запуск их не вызывает.
 */
class BodySimulation(val state: BodyState) {
    var observer: StepObserver? = null
    fun load(definition: BodyDefinition) {
        // Контактные буферы имеют размер загруженного тела. Для другого тела нужен
        // новый экземпляр; reset восстанавливает это же тело после разрушения.
        check(state.n == 0) { "BodySimulation.load вызывается один раз; для новой топологии создайте новый решатель" }
        state.initialize(definition)
    }
    fun reset() = state.resetState()
    fun step() = state.solveTick(observer)
}

/** Необязательный наблюдатель для истории рисунка; без окна отсутствует. */
interface StepObserver {
    fun beginTick()
    fun afterSubstep(step: Int)
}
