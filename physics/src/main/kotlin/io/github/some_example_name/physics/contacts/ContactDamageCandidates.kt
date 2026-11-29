package io.github.some_example_name.physics

/**
 * Клетки, уже глубоко перекрытые в начале подшага. После открытия контура
 * это может оказаться единственным свидетельством пробоя: к prepare клетка
 * успевает выйти из радиуса с внутренней стороны ткани.
 *
 * До updateBones ещё неизвестно, кого защищает жёсткая кость. Здесь только
 * собираем уникальные ID, а правило смерти применяется в solveContacts.
 * Тот же список хранит итоговые заявки: линейный поиск дублей в killList
 * превращал массовое повреждение в O(k²). Здесь вставка O(1) в прежнем порядке.
 * 5 байт/частицу на список (два списка — ~1 МБ на 100k, больше L1,
 * около L2 ПК; на телефоне может быть больше L2).
 * Записи только по задетым клеткам; очистка O(число заявок), без прохода по миру
 * и без выделений памяти при массовом разрушении.
 */
internal class ContactDamageCandidates(capacity: Int) {
    var ids = IntArray(capacity); private set
    private var marked = BooleanArray(capacity)
    var count = 0
        private set

    /**
     * Мир дописал частицы до [n] (BoundaryContacts.grow): список пуст, как новый (прежде он и заводился новым), а место
     * под частицы растёт с запасом (Capacity.kt) — без выделения на весь мир при каждом новом теле.
     */
    fun grow(n: Int) {
        clear()
        if (marked.size >= n) return
        val cap = grownCapacity(marked.size, n)
        ids = IntArray(cap); marked = BooleanArray(cap)
    }

    fun add(v: Int) {
        if (marked[v]) return
        marked[v] = true
        ids[count++] = v
    }

    fun clear() {
        for (k in 0 until count) marked[ids[k]] = false
        count = 0
    }
}
