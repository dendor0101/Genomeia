package io.github.some_example_name.old.bug

import io.github.some_example_name.old.systems.maps.MapSave
import java.io.File

/**
 * Запись мира на заданном тике повтора: -Dgenomeia.replaySaveAt=<эпоха>:<тик>[,<эпоха>:<тик>…].
 *
 * ЗАЧЕМ. Отчёт игрока — это часы игры, а разбирать баг нужно с места за пару секунд до него (просьба автора 26.11:
 * «один раз воспроизвести и сохранить мир перед тягой, чтобы не ждать каждый раз весь прогон»). Повтор доходит до тика,
 * держит там мир ([BugReplay.mustHold]), пишет его так же, как кнопка «Сохранить», но без журнала, и кладёт копию рядом
 * с .bug: `<имя отчёта>-e<эпоха>-t<тик>.map`. Её открывают как любой мир — перетащить в окно меню или двойным щелчком.
 *
 * ПОСЛЕ ЗАПИСИ ЭПОХА УЖЕ НЕ ИГРОКА. Снимок уплотняет мир физики (номера частиц, блоки решателя — MapSave.snapshot), и
 * с этого тика биты мира не те, что были у игрока: хэши дальше разошлись бы. Поэтому в эпохе записи хэши после неё не
 * сверяются, а вторая точка в той же эпохе не принимается. Рестарт строит мир заново, и следующая эпоха снова сверяется
 * целиком. После последней точки повтор останавливается, мир стоит на паузе на тике записи.
 *
 * Тик — номер, который печатает игра (отметки игрока, «Мир остановлен на тике»): мир пишется, когда этот тик досчитан.
 * Эпоха, начатая с загруженного мира, считает тики от его сохранения; если она началась позже заданного тика, мир
 * пишется на первом её тике — настоящий тик записи стоит в имени файла и в итоге повтора.
 */
class ReplaySaves(private val points: List<Point>) {

    class Point(val epoch: Int, val tick: Int) {
        /** Слот в песочнице повтора: в мир игрока он не попадает. */
        val slot get() = "replay-e$epoch-t$tick"
        /** Ждёт тика, пишется (превью снимается в следующем кадре), записан или не вышло. */
        var state = WAITING
        /** Тик, на котором мир сняли на самом деле (между тиками, под локом тика). */
        var savedTick = -1
        var file: File? = null
        var error: String? = null
    }

    val isEmpty get() = points.isEmpty()

    /** Ближайшая точка, которая ещё не записана, или null. */
    fun next(): Point? = points.firstOrNull { it.state != DONE }

    /** Эпоха, в которой мир уже снят: её хэши после записи не сверяются. */
    fun savedIn(epoch: Int): Boolean = points.any { it.epoch == epoch && it.state == DONE && it.error == null }

    /**
     * Держать мир: тик точки досчитан, а мир ещё не записан. После последней точки мир стоит на её тике, пока повтор
     * не закончится (BugReplay.finish ставит паузу): иначе поток мира успел бы уйти на несколько тиков вперёд.
     */
    fun mustHold(epoch: Int, tick: Int): Boolean {
        val point = next() ?: return points.isNotEmpty()
        return epoch == point.epoch && tick >= point.tick
    }

    /** Точка снята в [slot] на тике [tick]; false — это не запись повтора. */
    fun onSaved(slot: String, tick: Int): Boolean {
        val point = points.firstOrNull { it.state == SAVING && it.slot == slot } ?: return false
        point.savedTick = tick
        return true
    }

    /** Все точки записаны (или не вышли) — повтор дальше не нужен. */
    val allDone get() = points.all { it.state == DONE }

    /** Каждая точка записана в файл. Без точек — да. */
    val allSaved get() = points.all { it.file != null }

    /** Строки итога повтора: где мир записан, или почему нет. */
    fun describe(out: StringBuilder) {
        for (p in points) out.appendLine(
            when {
                p.file != null -> "Мир записан: эпоха ${p.epoch}, тик ${p.savedTick} → ${p.file}"
                p.error != null -> "Мир на эпохе ${p.epoch} тике ${p.tick} НЕ записан: ${p.error}"
                else -> "Мир на эпохе ${p.epoch} тике ${p.tick} НЕ записан: повтор до него не дошёл"
            }
        )
    }

    /** Скопировать записанный мир из песочницы рядом с .bug — песочницу следующий повтор того же файла стирает. */
    fun publish(point: Point, bug: File?) {
        val written = MapSave.mapFile(point.slot).file()
        val base = bug?.nameWithoutExtension ?: "replay"
        val target = File(bug?.absoluteFile?.parentFile ?: written.parentFile, "$base-e${point.epoch}-t${point.savedTick}.map")
        written.copyTo(target, overwrite = true)
        point.file = target
    }

    companion object {
        const val WAITING = 0
        const val SAVING = 1
        const val DONE = 2

        const val PROPERTY = "genomeia.replaySaveAt"

        /**
         * Точки из ключа: «1:87700» или «1:87700,5:73000», по порядку повтора. Две точки в одной эпохе — ошибка: после
         * первой записи мир этой эпохи уже не игрока (см. класс).
         */
        fun parse(value: String?): ReplaySaves {
            if (value.isNullOrBlank()) return ReplaySaves(emptyList())
            val points = value.split(',').map { it.trim() }.filter { it.isNotEmpty() }.map { item ->
                val parts = item.split(':')
                val epoch = parts.getOrNull(0)?.trim()?.toIntOrNull()
                val tick = parts.getOrNull(1)?.trim()?.toIntOrNull()
                require(parts.size == 2 && epoch != null && tick != null && epoch >= 1 && tick >= 0) {
                    "$PROPERTY: «$item» — нужно эпоха:тик, например 1:87700"
                }
                Point(epoch, tick)
            }.sortedWith(compareBy({ it.epoch }, { it.tick }))
            for (i in 1 until points.size) {
                require(points[i].epoch != points[i - 1].epoch) {
                    "$PROPERTY: две точки в эпохе ${points[i].epoch} — после первой записи мир этой эпохи уже не игрока"
                }
            }
            return ReplaySaves(points)
        }
    }
}
