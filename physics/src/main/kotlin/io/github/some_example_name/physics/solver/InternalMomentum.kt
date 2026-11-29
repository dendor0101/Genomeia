package io.github.some_example_name.physics


/**
 * СНЯТИЕ ОСТАТКА ИМПУЛЬСА И МОМЕНТА ПОЗИЦИОННОГО РЕШАТЕЛЯ.
 *
 * Был общим для DemoSession и зеркала SwimSolver (удалено 26.11.2026): зеркало обязано было совпадать
 * побитово, и две копии одной формулы разъехались бы при первой же правке.
 *
 * ПОЧЕМУ ЭТО ЗАКОННО. Все позиционные стадии — связи, площади, лоскуты, предел длины,
 * проекция кости и контакты — силы между клетками. Суммарный импульс и момент импульса
 * тех клеток, между которыми они действуют, обязаны сохраняться точно. Всё, что
 * набежало сверх этого, — численный остаток, и он вычитается жёстким сдвигом и жёстким
 * поворотом, форма при этом не меняется вовсе.
 *
 * ОТКУДА ОСТАТОК. Парная поправка момента не даёт относительно того положения, где её
 * приложили, но обход последовательный: следующая ложится на уже сдвинутые клетки.
 * Пока невязка случайна, перекрёстные члены гасят друг друга. При ПОСТОЯННОМ споре
 * ограничений они складываются в момент одного знака каждый подшаг.
 *
 * Первым это поймали на мышце: пока она сокращается, невязка у всех мышечных связей
 * смотрит в одну сторону. Оторванный кусок, контакты и среда выключены, 300 тиков
 * сокращения: момент 0.167 -> -2.29.
 *
 * Второй раз — на журнале игрока: кусок из 364 клеток крутился с постоянной скоростью
 * 0.09 рад/с. Связи и предел длины подкручивали его на +0.125 рад/с за 2 секунды, не
 * завися от скорости вращения, среда тормозила. Без среды он разгонялся 0.09 -> 0.70
 * рад/с за 20 секунд; с выключенными контактами спор пропадал и вращение сохранялось
 * идеально.
 *
 * ПОЧЕМУ ПО ГРУППАМ, А НЕ ПО ОРГАНИЗМАМ. Сначала остаток снимался с каждого организма,
 * а контакты считались внешними. Не вышло: тот же кусок спорил ещё и с застрявшими в
 * нём чужими осколками, и контакты с ними подкручивали его уже на +0.15 рад/с за 2 с —
 * точный счёт показал это, хотя пораздельная раскладка стадий давала там ноль.
 * Сохраняться обязан СУММАРНЫЙ момент тел, соединённых контактами, а обмен моментом
 * между ними законен. Поэтому группа — организмы, связанные контактами на этом
 * подшаге, и для группы все позиционные стадии внутренние.
 *
 * ОТНОСИТЕЛЬНО ЧЕГО МОМЕНТ. Скорость восстанавливается как (px - prevX) / h, и
 * точное приращение момента от поправок Δ за подшаг равно Σ m (prevX - c) × Δ / h,
 * где prevX — положение на НАЧАЛО подшага, до интегрирования. Относительно него и
 * считается; поворот снимается вокруг того же центра, и снятие гасит приращение ровно.
 *
 * Группа с закреплённой клеткой не трогается — у неё есть внешняя опора.
 *
 * ПОВОРОТ — ТОЛЬКО У ГРУППЫ С РАДИУСОМ ИНЕРЦИИ БОЛЬШЕ [minSpinArm] (SPIN_MIN_ARM в единицах мира): у одиночной
 * частицы инерция — квадрат ошибки округления центра масс, и поворот по ней — шум, делённый на шум (22.11,
 * физика во float). Суммы по группам — в double: их мало, а частица от этого дороже не становится.
 */
class InternalMomentum(n: Int, val minSpinArm: Float) {
    /** Частиц мира. Растёт дописыванием тела ([resize]); черновики подшага — с запасом ёмкости. */
    var n = n; private set
    private val minArm2 = minSpinArm.toDouble() * minSpinArm
    private var snapX = FloatArray(n)
    private var snapY = FloatArray(n)
    /** Организм каждой клетки на начало подшага и первая клетка каждого такого организма. */
    private var startOrg = IntArray(n)

    /**
     * Мир дописал тело: частиц теперь [newN]. Всё здесь — черновики подшага (mark пишет их до чтения), поэтому прежнее
     * содержимое не важно; заводить объект заново значило бы выделять массивы на весь мир при каждом рождении
     * (задача «без пересборок мира», 28.11.2026).
     */
    fun resize(newN: Int) {
        if (snapX.size < newN) {
            val cap = grownCapacity(snapX.size, newN)
            snapX = FloatArray(cap); snapY = FloatArray(cap); startOrg = IntArray(cap)
        }
        n = newN
    }
    private var startFirst = IntArray(0)
    /** Пары клеток всех контактов этого подшага, из КАЖДОГО прохода. См. noteContacts. */
    private var pairI = IntArray(1024)
    private var pairJ = IntArray(1024)
    private var pairN = 0

    private var parent = IntArray(0)
    private var gM = DoubleArray(0)
    private var gCx = DoubleArray(0)
    private var gCy = DoubleArray(0)
    private var gDx = DoubleArray(0)
    private var gDy = DoubleArray(0)
    private var gL = DoubleArray(0)
    private var gI = DoubleArray(0)
    private var gPinned = BooleanArray(0)

    /** Разбор: группа этой клетки — сколько момента снято, Σ m r × Δ. */
    var dbgCell = -1
    var dbgLint = 0.0

    /** Начало подшага, сразу после интегрирования. */
    fun mark(px: FloatArray, py: FloatArray, organismOf: IntArray, organismCount: Int) {
        System.arraycopy(px, 0, snapX, 0, n)
        System.arraycopy(py, 0, snapY, 0, n)
        System.arraycopy(organismOf, 0, startOrg, 0, n)
        if (startFirst.size < organismCount) startFirst = IntArray(maxOf(organismCount, startFirst.size * 2, 16))
        java.util.Arrays.fill(startFirst, 0, organismCount, -1)
        for (i in 0 until n) { val o = organismOf[i]; if (o in 0 until organismCount && startFirst[o] < 0) startFirst[o] = i }
        pairN = 0
    }

    /**
     * Запомнить пары контактов после прохода. Зовётся после КАЖДОГО solveContacts: после
     * разрыва посреди подшага список пересобирается, и пара, толкавшаяся в ранней
     * итерации и разошедшаяся, в последний список уже не попадёт, а импульс передала.
     * Пары хранятся клетками: номера организмов пересборка меняет.
     */
    fun noteContacts(contacts: BoundaryContacts) {
        val k = contacts.contactCount
        if (pairN + k > pairI.size) {
            val cap = maxOf(pairI.size * 2, pairN + k)
            pairI = pairI.copyOf(cap); pairJ = pairJ.copyOf(cap)
        }
        for (c in 0 until k) { pairI[pairN] = contacts.contactI(c); pairJ[pairN] = contacts.contactJ(c); pairN++ }
    }

    private fun find(o: Int): Int {
        var r = o
        while (parent[r] != r) r = parent[r]
        var x = o
        while (parent[x] != r) { val nx = parent[x]; parent[x] = r; x = nx }
        return r
    }

    /** Конец позиционного цикла, до updateVelocities. */
    fun cancel(organismOf: IntArray, organismCount: Int,
               px: FloatArray, py: FloatArray, prevX: FloatArray, prevY: FloatArray,
               invMass: FloatArray, unborn: BooleanArray? = null) {
        val c = organismCount
        if (c <= 0) return
        if (parent.size < c) {
            // Разрушение добавляет компоненты по одной: точный размер выделял заново
            // все девять массивов. Ёмкость растёт вдвое, живой диапазон по-прежнему c.
            // 61 байт на слот: 256 слотов ~15 КБ (L1), 2048 ~122 КБ (L2); с суммами в double — 89 байт.
            val capacity = maxOf(c, parent.size * 2, 16)
            parent = IntArray(capacity)
            gM = DoubleArray(capacity); gCx = DoubleArray(capacity); gCy = DoubleArray(capacity)
            gDx = DoubleArray(capacity); gDy = DoubleArray(capacity)
            gL = DoubleArray(capacity); gI = DoubleArray(capacity); gPinned = BooleanArray(capacity)
        }
        for (o in 0 until c) parent[o] = o
        // Разорванное ПОСРЕДИ подшага — всё ещё одна группа: до разрыва связь законно
        // передавала импульс между половинками, и снимать его с каждой нельзя.
        for (i in 0 until n) {
            val s = startOrg[i]
            if (s < 0 || s >= startFirst.size) continue
            val f = startFirst[s]
            if (f < 0 || f == i) continue
            val a = organismOf[i]; val b = organismOf[f]
            if (a == b || a !in 0 until c || b !in 0 until c) continue
            val ra = find(a); val rb = find(b)
            if (ra != rb) parent[ra] = rb
        }
        for (k in 0 until pairN) {
            val a = organismOf[pairI[k]]; val b = organismOf[pairJ[k]]
            if (a == b || a !in 0 until c || b !in 0 until c) continue
            val ra = find(a); val rb = find(b)
            if (ra != rb) parent[ra] = rb
        }
        // После объединений корни больше не меняются. Три прохода по клеткам
        // читают готовый номер группы; повторять find для каждой клетки незачем.
        // Новых массивов нет: parent уже занимает 4 байта на организм.
        for (o in 0 until c) parent[o] = find(o)
        java.util.Arrays.fill(gM, 0, c, 0.0)
        java.util.Arrays.fill(gCx, 0, c, 0.0); java.util.Arrays.fill(gCy, 0, c, 0.0)
        java.util.Arrays.fill(gDx, 0, c, 0.0); java.util.Arrays.fill(gDy, 0, c, 0.0)
        java.util.Arrays.fill(gL, 0, c, 0.0); java.util.Arrays.fill(gI, 0, c, 0.0)
        java.util.Arrays.fill(gPinned, 0, c, false)
        for (i in 0 until n) {
            val o = organismOf[i]
            if (o !in 0 until c) continue
            val g = parent[o]
            // Нерождённая клетка (рост тела) не закрепляет организм: см. BodyState.cellUnborn.
            if (invMass[i] <= 0.0f) { if (unborn == null || !unborn[i]) gPinned[g] = true; continue }
            val m = 1.0 / invMass[i]
            gM[g] += m; gCx[g] += m * prevX[i]; gCy[g] += m * prevY[i]
        }
        for (g in 0 until c) if (gM[g] > 0.0) { gCx[g] /= gM[g]; gCy[g] /= gM[g] }
        for (i in 0 until n) {
            val o = organismOf[i]
            if (o !in 0 until c || invMass[i] <= 0.0f) continue
            val g = parent[o]
            if (gPinned[g]) continue
            val m = 1.0 / invMass[i]
            val dx = px[i] - snapX[i]; val dy = py[i] - snapY[i]
            val rx = prevX[i] - gCx[g]; val ry = prevY[i] - gCy[g]
            gDx[g] += m * dx; gDy[g] += m * dy
            gL[g] += m * (rx * dy - ry * dx)
            gI[g] += m * (rx * rx + ry * ry)
        }
        if (dbgCell in 0 until n && organismOf[dbgCell] in 0 until c) dbgLint += gL[find(organismOf[dbgCell])]
        // Одни и те же три деления раньше выполнялись на КАЖДУЮ клетку группы.
        // Суммы уже собраны, поэтому вычисляем перенос и поворот один раз на группу.
        // Порядок накопления сумм и сами операции деления остаются прежними.
        for (g in 0 until c) {
            if (gPinned[g] || gM[g] <= 0.0) continue
            gDx[g] /= gM[g]; gDy[g] /= gM[g]
            gL[g] = if (gI[g] > gM[g] * minArm2) gL[g] / gI[g] else 0.0
        }
        for (i in 0 until n) {
            val o = organismOf[i]
            if (o !in 0 until c || invMass[i] <= 0.0f) continue
            val g = parent[o]
            if (gPinned[g] || gM[g] <= 0.0) continue
            val tx = gDx[g]; val ty = gDy[g]
            val w = gL[g]
            val rx = prevX[i] - gCx[g]; val ry = prevY[i] - gCy[g]
            px[i] = (px[i] - (tx - w * ry)).toFloat()
            py[i] = (py[i] - (ty + w * rx)).toFloat()
        }
    }
}
