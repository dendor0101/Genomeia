package io.github.some_example_name.old.bug

internal const val DIVISION_ORDER_KEY = "editor.divisionOrder"

/**
 * До появления метки редактор копировал соседей в HashMap. Для старых журналов
 * воспроизводим обход на устройстве записи, независимо от JVM самого повтора.
 * В 5952160a у клетки 42 на тике 960 было 54,41,52 на Android и 41,54,52 на ПК.
 * При трёх ключах старая библиотека Android выделяла 8 корзин, JDK 21 — 4.
 * Различие видно на SDK 27–33, на SDK 36 и 37 подходит порядок JDK 21.
 */
internal fun <T> replayDivisionLinks(links: Map<Int, T>, manifest: Map<String, String>): Map<Int, T> {
    if (links.size < 2 || DIVISION_ORDER_KEY in manifest) return links
    val web = manifest["platform"] == "WebGL"
    val oldAndroid = manifest["platform"] == "Android" && manifest["device.sdk"]?.toIntOrNull() in 1..33
    // Ближайшая степень двойки от floor(n / 0.75) + 1 либо ceil(n / 0.75).
    val capacity = links.size * 4 / 3 + if (oldAndroid || links.size % 3 != 0) 1 else 0
    val mask = Integer.highestOneBit(capacity - 1) * 2 - 1
    // TeaVM добавляла запись в начало цепочки. Для равных корзин остальные сохраняли порядок.
    val entries = if (web) links.entries.reversed() else links.entries
    return entries.sortedBy { (id, _) -> (if (web) id else id xor (id ushr 16)) and mask }
        .associate { it.key to it.value }
}
