package io.github.some_example_name.physics

/** Минимальный положительный радиус без обхода мира после локального изменения поверхности. */
class ContactRadiusMinimum(n: Int) {
    /** Частиц мира: листья дерева [0, n). Массив радиусов может быть длиннее — с запасом ёмкости (Capacity.kt). */
    private var n = n
    private var base = baseFor(n)
    private var tree = FloatArray(base * 2) { Float.POSITIVE_INFINITY }
    val value: Float get() = if (tree[1].isFinite()) tree[1] else 0.0f

    fun reset(radius: FloatArray) {
        tree.fill(Float.POSITIVE_INFINITY)
        for (i in 0 until minOf(n, radius.size)) if (radius[i] > 0.0f) tree[base + i] = radius[i]
        for (i in base - 1 downTo 1) tree[i] = minOf(tree[2 * i], tree[2 * i + 1])
    }

    /**
     * Мир дописал частицы до [newN] (их радиус контакта пока 0 — вне дерева). Пока листьев хватает, дерево то же: листья
     * новых пусты с постройки, а у прежних — их радиусы (update ведёт их на каждом изменении). Иначе — дерево вдвое
     * шире заново по [radius], как прежде на каждом новом теле (29.11.2026: «без пересборок мира»).
     */
    fun grow(newN: Int, radius: FloatArray) {
        n = newN
        if (newN <= base) return
        base = baseFor(newN)
        tree = FloatArray(base * 2)
        reset(radius)
    }

    fun update(v: Int, radius: Float) {
        var i = base + v
        val value = if (radius > 0.0f) radius else Float.POSITIVE_INFINITY
        if (tree[i] == value) return
        tree[i] = value
        while (i > 1) {
            i = i ushr 1
            val next = minOf(tree[2 * i], tree[2 * i + 1])
            if (tree[i] == next) break
            tree[i] = next
        }
    }

    private companion object {
        fun baseFor(n: Int): Int = Integer.highestOneBit(maxOf(1, n - 1)) shl 1
    }
}
