package io.github.some_example_name.physics

import kotlin.math.abs
import kotlin.math.sqrt

fun BodyState.markInternal() {
    internalMom?.mark(px, py, organismOf, organismCount)
}

fun BodyState.cancelInternalSpin() {
    internalMom?.cancel(organismOf, organismCount, px, py, prevX, prevY, invMass, cellUnborn)
}

fun BodyState.cancelInternalDrift(beforeX: Float, beforeY: Float) {
    var afterX = 0.0f
    var afterY = 0.0f
    for (i in 0 until n) { afterX += px[i]; afterY += py[i] }
    val dx = (afterX - beforeX - dragShiftX) / n
    val dy = (afterY - beforeY - dragShiftY) / n
    for (i in 0 until n) { px[i] -= dx; py[i] -= dy }
}

/**
 * Shape matching, alpha = 1. Проекция кости на позу покоя.
 *
 * ГЛАВНЫЙ ИСТОЧНИК ПАРАЗИТНОГО ДРЕЙФА БЫЛ ИМЕННО ЗДЕСЬ — и это была не физика,
 * а сокращение значащих разрядов float32. Замер на этом теле, 600 кадров удержания
 * мышцы, суммарное смещение центра масс от каждой стадии (идеал — ноль):
 *
 *     стадия              как было      после починки
 *     solveConstraints    1.1e-05        1.8e-05
 *     solveAreas          6.0e-05        (см. AREA_COMPLIANCE)
 *     projectBone        -1.1e-02       -9.5e-06      в 1170 раз меньше
 *
 * То есть проекция кости текла в ТЫСЯЧУ раз сильнее, чем оба ограничения вместе.
 * updateVelocities делит это смещение на h, то есть умножает на 576, и оно попадает
 * прямо в скорость: суммарный импульс тела за 600 кадров был |P| = 9.8 при массе 370.
 * Отсюда и «мышца дёрнулась пару раз, а тело потом само куда-то уплывает».
 *
 * ПОЧЕМУ ТЕКЛО. Всё считалось в МИРОВЫХ координатах: px около 1.55, а смещение от
 * центра кости около 0.05. Разность двух чисел величиной 1.55 несёт ошибку 1e-7
 * АБСОЛЮТНУЮ, то есть 2e-6 ОТНОСИТЕЛЬНО самого смещения. В сумме по кластеру эти
 * ошибки не гасятся, и сумма w*q, которая обязана быть нулём по определению
 * центроида, оказывается порядка 1e-5. Ровно на неё центр масс кости и съезжает —
 * каждый подшаг, всегда примерно в одну сторону, потому что поза покоя постоянна.
 *
 * ТРИ ЛЕКАРСТВА, по вкладу (замер выше; разбирающий их стенд был одноразовым и
 * удалён, цифры перенесены сюда):
 *   1. локальное начало отсчёта — числа порядка размера кости, а не мира: 24x;
 *   2. смещения позы покоя q0 предпосчитаны и досажены суммой в ноль: само по себе
 *      почти ничего не даёт, но нужно для п.3 и убирает работу с горячего пути;
 *   3. суммарная поправка обнуляется ЯВНО: ещё 45x, итого 1170x.
 *
 * Зачёт УГЛОВОЙ поправки тоже пробовался и оказался вреден: линейная утечка от него
 * выросла с 9.5e-6 до 9.8e-5, а угловая не улучшилась. Дело в том, что оптимальный
 * угол best-fit сам по себе даёт нулевой угловой импульс — это условие
 * стационарности того максимума, который ищет полярное разложение. Угловая утечка
 * живёт не здесь, а в solveAreas.
 *
 * ЧЕМ ЗА ЭТО ЗАПЛАЧЕНО, честно. Прежняя версия в позе покоя давала РОВНО ноль:
 * она собирала позицию обратно из тех же самых сумм, из которых считала центроид,
 * и промахи взаимно уничтожались до бита. Здесь q0 предпосчитан, поэтому цель
 * отличается от body.x на 1e-7, и в покое остаётся ненулевая поправка. Замер,
 * 2400 кадров без всякой активности мышц: смещение центра масс 1.3e-3, и это
 * СЛУЧАЙНОЕ БЛУЖДАНИЕ (знак меняется), а не снос. Против 0.742 за 70 секунд после
 * одного сокращения — то есть проиграно 500x там, где выиграно 16x. Вернуть точный
 * ноль в покое, не отказываясь от предпосчитанного r0, у меня не получилось:
 * пробовал и мировые координаты вместо локальных (утечка в покое 1.7e-3, а выбег
 * ХУЖЕ: |P| 0.49 против 0.14), и отказ от досаживания суммы q0 в ноль (3.3e-3 и
 * |P| 0.42). Обе хуже по обоим показателям сразу.
 */
fun BodyState.projectBone(b: Int) {
    if (projectBoneInto(b, boneDx, boneDy)) boneCapHits++
}

/**
 * Проекция кости с черновиками поправок [boneDx]/[boneDy] снаружи: у каждого воркера
 * свои (ParallelBlocks). Возвращает, сработал ли потолок смещения — счётчик ведёт
 * вызывающий.
 */
internal fun BodyState.projectBoneInto(b: Int, boneDx: FloatArray, boneDy: FloatArray): Boolean {
    val ids = rigidBones[b]
    val q0x = boneRestQx[b]
    val q0y = boneRestQy[b]
    // Массивы — в локальные, длины — до циклов: кость проецируется каждый подшаг, пять проходов по её клеткам
    // (см. lengthsBeforeLoop).
    val px = px; val py = py; val matchWeight = matchWeight; val restInvMass = restInvMass
    lengthsBeforeLoop(px.size or py.size or matchWeight.size or restInvMass.size or ids.size or q0x.size or q0y.size or
        boneDx.size or boneDy.size)

    // Начало отсчёта — первая вершина кости. Дальше все числа порядка размера
    // кости, и сокращения значащих разрядов больше нет.
    val ox = px[ids[0]]; val oy = py[ids[0]]

    // ВЕС КЛЕТКИ — ЕЁ МАССА × matchWeight (закон с 01.12.2026, находка 44, вариант Г). С весом 1 на клетку проекция
    // держала на месте средний центр клеток, а не центр масс: у кости из клеток разной массы каждая проекция сдвигала
    // центр масс — импульс из ниоткуда (у летающего куска эпохи 5 — (−15, −213) за 7023 тика). matchWeight остаётся
    // признаком «клетка в позе» (0 — нерождённая, не включённая). Вес делится один раз, в первом проходе, и лежит в
    // boneDx[k], пока третий проход не заменит его поправкой.
    var cx = 0.0f; var cy = 0.0f; var wsum = 0.0f
    for (k in ids.indices) {
        val i = ids[k]
        val mw = matchWeight[i]
        val w = if (mw == 0.0f) 0.0f else mw / restInvMass[i]
        boneDx[k] = w
        cx += w * (px[i] - ox); cy += w * (py[i] - oy)
        wsum += w
    }
    // Кость без рождённых клеток (рост тела: у нерождённых вес ноль) не проецируется.
    if (wsum <= 0.0f) return false
    cx /= wsum; cy /= wsum

    var s = 0.0f; var t = 0.0f
    for (k in ids.indices) {
        val i = ids[k]
        val w = boneDx[k]
        val ppx = (px[i] - ox) - cx; val ppy = (py[i] - oy) - cy
        s += w * (q0x[k] * ppx + q0y[k] * ppy)
        t += w * (q0x[k] * ppy - q0y[k] * ppx)
    }
    val norm = sqrt(s * s + t * t)
    if (norm < 1e-12f) return false
    val cos = s / norm; val sin = t / norm

    // Считаются ПОПРАВКИ, а не сразу позиции: только по ним и можно обнулить
    // утечку. Сама поправка мала (1e-6), поэтому её сумма считается точно.
    var sdx = 0.0f; var sdy = 0.0f
    for (k in ids.indices) {
        val i = ids[k]
        val w = boneDx[k]
        val tx = ox + cx + cos * q0x[k] - sin * q0y[k]
        val ty = oy + cy + sin * q0x[k] + cos * q0y[k]
        boneDx[k] = tx - px[i]; boneDy[k] = ty - py[i]
        sdx += w * boneDx[k]; sdy += w * boneDy[k]
    }
    val mdx = sdx / wsum; val mdy = sdy / wsum

    // ПОТОЛОК НА СМЕЩЕНИЕ ЗА ПОДШАГ — см. BONE_MAX_STEP.
    //
    // Масштабируется ВЕСЬ набор поправок ОДНИМ множителем, и это принципиально:
    // сумма поправок уже обнулена выше, а умножение нуля на что угодно остаётся
    // нулём. Обрезать поправки по отдельности было бы нельзя — сохранение центра
    // масс, ради которого весь этот код и переписан, сломалось бы сразу.
    var maxD2 = 0.0f
    for (k in ids.indices) {
        // Нерождённая клетка (вес ноль, рост тела) кость не ограничивает и не двигается ею.
        if (matchWeight[ids[k]] == 0.0f) continue
        val dx = boneDx[k] - mdx
        val dy = boneDy[k] - mdy
        val d2 = dx * dx + dy * dy
        if (d2 > maxD2) maxD2 = d2
    }
    var scale = 1.0f
    val cap = BONE_MAX_STEP * linkScale
    val capped = maxD2 > cap * cap
    if (capped) scale = cap / sqrt(maxD2)

    for (k in ids.indices) {
        val i = ids[k]
        if (matchWeight[i] == 0.0f) continue
        px[i] += (boneDx[k] - mdx) * scale
        py[i] += (boneDy[k] - mdy) * scale
    }
    return capped
}
