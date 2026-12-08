package io.github.some_example_name.physics

/** Неизменяемые пары исходных связей, без Long-объектов и узлов HashSet.
 * Поиск нужен при загрузке/диагностике, не в проходе контактов. 8 байт на пару:
 * около 2,1 МиБ на 269k связей; последовательная загрузка и двоичный поиск.
 * Формат ключа сохранён ради прежних инструментов и побитового A/B.
 *
 * ДОПИСЫВАНИЕ БЕЗ КОПИИ (задача «без пересборок мира», 29.11.2026): [plus] прежде копировал все ключи мира и сортировал
 * их заново на каждом новом теле. Ключи нового тела больше всех прежних (его номера частиц — после прежних), поэтому
 * склейка уже упорядочена: они дописываются в общий массив с запасом ёмкости ([keys] длиннее [size]), а прежний объект
 * остаётся верным видом на начало массива. Чужое дописывание поверх (plus от устаревшего вида) не дописывает, а копирует:
 * хвост массива принадлежит виду с длиной [Tail.end].
 */
class LinkedPairs private constructor(private val keys: LongArray, private val size: Int, private val tail: Tail) {
    /** Сколько ключей общего массива уже занято каким-либо видом. */
    private class Tail(var end: Int)

    private constructor(keys: LongArray) : this(keys, keys.size, Tail(keys.size))

    fun contains(key: Long): Boolean = java.util.Arrays.binarySearch(keys, 0, size, key) >= 0

    /** Число ключей и ключ по месту — по возрастанию: совместный проход с другим упорядоченным списком (запекание пар покоя). */
    internal val keyCount: Int get() = size
    internal fun keyAt(k: Int): Long = keys[k]

    /** Эти пары и [other] вместе (мир дописал тело — его пары с большими номерами). */
    fun plus(other: LinkedPairs): LinkedPairs {
        val m = other.size
        if (m == 0) return this
        val ordered = size == 0 || other.keys[0] > keys[size - 1]
        if (ordered && tail.end == size) {
            // Хвост общего массива свободен: дописать на место (с запасом, если не помещается).
            val need = size + m
            val arr = if (keys.size >= need) keys else keys.copyOf(grownCapacity(keys.size, need))
            System.arraycopy(other.keys, 0, arr, size, m)
            return if (arr === keys) { tail.end = need; LinkedPairs(arr, need, tail) } else LinkedPairs(arr, need, Tail(need))
        }
        // Как прежде: склейка и сортировка (ключи нового тела не после прежних — мир за миллион частиц — или хвост занят).
        val merged = keys.copyOf(size + m)
        System.arraycopy(other.keys, 0, merged, size, m)
        merged.sort()
        return LinkedPairs(merged)
    }

    companion object {
        fun from(a: IntArray, b: IntArray, count: Int): LinkedPairs {
            val keys = LongArray(count) { c ->
                minOf(a[c], b[c]).toLong() * 1000003L + maxOf(a[c], b[c]).toLong()
            }
            keys.sort()
            var size = 0
            for (k in keys.indices) if (size == 0 || keys[k] != keys[size - 1]) keys[size++] = keys[k]
            return LinkedPairs(if (size == keys.size) keys else keys.copyOf(size))
        }
    }
}
