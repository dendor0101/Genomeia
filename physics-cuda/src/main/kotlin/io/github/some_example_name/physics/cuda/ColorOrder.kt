package io.github.some_example_name.physics.cuda

import io.github.some_example_name.physics.LinkPassExport

/**
 * ОПЫТ ДЛЯ РЕШЕНИЯ АВТОРА, НЕ ЗАКОН (26.11.2026, docs/CUDA_PORT.md, «Порядок по цветам»).
 *
 * Карта идёт по уровням зависимостей (LinkPassExport): биты те же, что у Kotlin, но у худшего блока мира тел до 1000
 * клеток 415 уровней по 4 связи, и проход стоит столько, сколько эти 415 шагов с барьером, сколько бы блоков ни было.
 * Раскраска — другой порядок Гаусса—Зейделя: связи блока жадно красятся по возрастанию номера (наименьший цвет, которого
 * ещё нет ни у одной связи этих двух частиц), потом решаются цвет за цветом (назад — с последнего), а внутри цвета — в
 * любом порядке: связи одного цвета частиц не делят. Тот же мир — 6.6 цвета на блок в среднем, 10 наибольшее.
 *
 * Биты другие у всех версий — Kotlin, Rust, карты: решатель в игре так не считает. Как в таком порядке сходится решатель
 * (дрожь, разрывы, скорость тел), здесь не проверяется — это работа для стендов, если автор решит менять порядок.
 *
 * Возвращает ту же выгрузку с другими группами: ядра карты и эталон Kotlin (linkPassByGroups) принимают её как есть.
 */
fun LinkPassExport.colored(): LinkPassExport {
    var most = 0
    for (b in 0 until blockCount) most = maxOf(most, linkStart[b + 1] - linkStart[b])
    val ids = IntArray(most); val colorOf = IntArray(most)
    val count = IntArray(MAX_COLORS + 1)
    // Цвета на частице, по биту на цвет. Между блоками не сбрасывается: частицы у блоков разные.
    val used = LongArray(n)
    val newLinkOf = IntArray(linkOf.size)
    val newBlockGroup = IntArray(blockCount + 1)
    var groupStart = IntArray(blockCount * 8 + 1)
    var g = 0
    for (b in 0 until blockCount) {
        newBlockGroup[b] = g
        val from = linkStart[b]; val m = linkStart[b + 1] - from
        linkOf.copyInto(ids, 0, from, from + m)
        java.util.Arrays.sort(ids, 0, m) // список блока решателя идёт по номерам связей
        var colors = 0
        for (k in 0 until m) {
            val c = ids[k]; val i = conA[c]; val j = conB[c]
            val free = (used[i] or used[j]).inv()
            check(free != 0L) { "у частиц связи $c больше $MAX_COLORS цветов" }
            val bit = free and -free
            used[i] = used[i] or bit; used[j] = used[j] or bit
            val color = java.lang.Long.numberOfTrailingZeros(bit)
            colorOf[k] = color
            if (color + 1 > colors) colors = color + 1
        }
        // Устойчивая сортировка подсчётом: по цвету, внутри цвета — по номеру.
        java.util.Arrays.fill(count, 0, colors + 1, 0)
        for (k in 0 until m) count[colorOf[k] + 1]++
        for (l in 0 until colors) count[l + 1] += count[l]
        if (g + colors + 1 > groupStart.size) groupStart = groupStart.copyOf(maxOf(groupStart.size * 2, g + colors + 1))
        for (l in 0 until colors) groupStart[g + l] = from + count[l]
        for (k in 0 until m) newLinkOf[from + count[colorOf[k]]++] = ids[k]
        g += colors
    }
    newBlockGroup[blockCount] = g
    groupStart = groupStart.copyOf(g + 1)
    groupStart[g] = linkOf.size
    return LinkPassExport(n, alpha, kind, fiberK, backwards, blockCount, firstParticle, linkStart, newLinkOf, newBlockGroup,
        groupStart, px, py, invMass, conA, conB, conRest, conMuscle, conDead, conBoundary, conCellScale, conSoftness,
        conFiberC2, muscleScaleOf)
}

/** Цветов не больше, чем бит в Long: у частицы тела игрока связей около шести, жадной раскраске хватает 2·6 − 1. */
private const val MAX_COLORS = 64
