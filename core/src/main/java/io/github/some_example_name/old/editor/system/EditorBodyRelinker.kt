package io.github.some_example_name.old.editor.system

import io.github.some_example_name.old.editor.entities.CellReplay
import io.github.some_example_name.old.editor.system.command.BodyRelinker
import io.github.some_example_name.old.entities.ParticleEntity
import io.github.some_example_name.old.systems.genomics.genome.GenomeStage
import it.unimi.dsi.fastutil.ints.Int2IntOpenHashMap
import kotlin.math.abs
import kotlin.math.sqrt

/**
 * Выращенное тело редактора на последнем тике: номер клетки в геноме, место, радиус и тик рождения.
 * Места в редакторе не двигаются (CellReplay), поэтому последний тик — это и «где клетка стоит всю жизнь».
 */
class BodyLayout(
    val ids: IntArray,
    val x: FloatArray,
    val y: FloatArray,
    val r: FloatArray,
    val birth: IntArray
) {
    val size get() = ids.size
}

/**
 * ПЕРЕКРЫТИЕ = СВЯЗЬ ПОСЛЕ ПРАВКИ (решение автора 09.12: «если игрок делит клетки или двигает клетку на ранних стадиях,
 * у которой потом будет множество потомков, у которых будут пересечения с другими клетками, то нужно пересчитать и
 * соединить те клетки, которые будут потом пересекаться на следующих тиках»).
 *
 * Связи клетки записываются при её делении — по раскладке того момента. Правка ранней стадии (деление, сдвиг, удаление,
 * смена деления) двигает и её потомков на поздних тиках, а их списки связей остаются прежними: клетки встают
 * внахлёст без связи (отчёт 79d2fb086fce: «cells will often not connect properly after dividing»). Поэтому после каждой
 * правки сравнивается раскладка до и после, и для СДВИНУТЫХ или новых клеток дописываются связи со всеми, кого они
 * перекрывают, — в деление той из пары, что рождается позже (к её рождению сосед уже есть). Нетронутые клетки не
 * трогаются: во встроенных геномах (Octopod, пауки) перекрытия без связи стоят сотнями, и связать их все значило бы
 * сделать других существ.
 *
 * Поиск — без перебора всех пар (тела по 10k клеток): клетки по x, каждая сравнивается только с теми, что ближе по x,
 * чем сумма радиусов. Только на правку игрока, не на тик. Детерминированно: порядок — по x, затем по номеру.
 */
class EditorBodyRelinker(
    private val cellReplay: CellReplay,
    private val particleEntity: ParticleEntity,
    private val genome: () -> List<GenomeStage>
) : BodyRelinker {

    override fun stages(): List<GenomeStage> = genome()

    override fun snapshot(): BodyLayout {
        val last = cellReplay.getTickCount() - 1
        if (last < 0) return BodyLayout(IntArray(0), FloatArray(0), FloatArray(0), FloatArray(0), IntArray(0))
        val birth = Int2IntOpenHashMap().apply { defaultReturnValue(-1) }
        for (t in 0..last) cellReplay.forEachInTick(t) { _, _, id, _, _, _ -> if (!birth.containsKey(id)) birth.put(id, t) }
        var n = 0
        cellReplay.forEachInTick(last) { _, _, _, _, _, _ -> n++ }
        val ids = IntArray(n); val x = FloatArray(n); val y = FloatArray(n); val r = FloatArray(n); val born = IntArray(n)
        var k = 0
        cellReplay.forEachInTick(last) { _, index, id, _, _, _ ->
            ids[k] = id; x[k] = particleEntity.x(index); y[k] = particleEntity.y(index)
            r[k] = particleEntity.radius[index]; born[k] = birth.get(id); k++
        }
        return BodyLayout(ids, x, y, r, born)
    }

    override fun missingLinks(before: BodyLayout): Map<Int, Map<Int, Float>> {
        val after = snapshot()
        val moved = BodyOverlaps.moved(before, after)
        if (moved.none { it }) return emptyMap()
        val lists = HashMap<Int, Set<Int>>()
        for (stage in stages()) for (action in stage.cellActions.values) {
            val divide = action.divide ?: continue
            lists[divide.id] = divide.physicalLink.keys
        }
        return BodyOverlaps.missingLinks(after, moved, lists)
    }
}

/** Чистая часть пересчёта — без сущностей редактора, для тестов. */
object BodyOverlaps {
    /** Клетка «сдвинута», если её место или радиус изменились больше чем на это (единицы мира). */
    const val MOVE_EPS = 1e-3f

    /** По клеткам [after]: новая или сдвинутая относительно [before]. */
    fun moved(before: BodyLayout, after: BodyLayout): BooleanArray {
        val at = Int2IntOpenHashMap().apply { defaultReturnValue(-1) }
        for (k in 0 until before.size) at.put(before.ids[k], k)
        return BooleanArray(after.size) { k ->
            val b = at.get(after.ids[k])
            b < 0 || abs(before.x[b] - after.x[k]) > MOVE_EPS || abs(before.y[b] - after.y[k]) > MOVE_EPS ||
                abs(before.r[b] - after.r[k]) > MOVE_EPS
        }
    }

    /**
     * Связь пары из генома в мире появится, только если её перечисляет позже рождённая: к рождению ранней поздней ещё
     * нет. Родились на одном тике — хватит любой из двух (GenomeManager.addInvertedDivideLinks отражает внутри стадии).
     * Поэтому «12 перечисляет 25, а 25 родится позже» — пара без связи (запись 79d2fb086fce, клетки 12 и 25).
     * [lists] — номер клетки, рождённой делением → кого перечисляет её деление.
     */
    fun linked(a: Int, birthA: Int, b: Int, birthB: Int, lists: Map<Int, Set<Int>>): Boolean = when {
        birthA == birthB -> lists[a]?.contains(b) == true || lists[b]?.contains(a) == true
        birthA > birthB -> lists[a]?.contains(b) == true
        else -> lists[b]?.contains(a) == true
    }

    /**
     * Перекрытые пары без связи, где хоть одна клетка [moved]: позже рождённая → (сосед → длина). Перекрытие — как у
     * соседей при делении (CellSearchManager.getAllCloseNeighboursEditor): расстояние не больше суммы радиусов.
     */
    fun missingLinks(after: BodyLayout, moved: BooleanArray, lists: Map<Int, Set<Int>>): Map<Int, Map<Int, Float>> {
        val n = after.size
        var maxR = 0f
        for (k in 0 until n) maxR = maxOf(maxR, after.r[k])
        val order = (0 until n).sortedWith(compareBy({ after.x[it] }, { after.ids[it] }))
        val result = LinkedHashMap<Int, MutableMap<Int, Float>>()
        for (i in order.indices) {
            val a = order[i]
            for (j in i + 1 until order.size) {
                val b = order[j]
                val dx = after.x[b] - after.x[a]
                if (dx > after.r[a] + maxR) break
                if (!moved[a] && !moved[b]) continue
                val dy = after.y[b] - after.y[a]
                val rr = after.r[a] + after.r[b]
                if (dx * dx + dy * dy > rr * rr) continue
                val idA = after.ids[a]; val idB = after.ids[b]
                if (linked(idA, after.birth[a], idB, after.birth[b], lists)) continue
                var later = if (after.birth[a] != after.birth[b]) { if (after.birth[a] > after.birth[b]) idA else idB } else maxOf(idA, idB)
                if (later !in lists) later = if (later == idA) idB else idA
                if (later !in lists) continue
                val other = if (later == idA) idB else idA
                result.getOrPut(later) { LinkedHashMap() }[other] = sqrt(dx * dx + dy * dy)
            }
        }
        return result
    }
}
