package io.github.some_example_name.physics

import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.min
import kotlin.math.sqrt

/**
 * САМОКОНТАКТ ГРАНИЧНОГО КОНТУРА: хеш-сетка, DDA, CCD и импульсное разрешение.
 *
 * Перенесено из прототипа prototypes/xpbd-ccd-demo.html. Здесь ОДНА реализация на всех:
 * ею пользовались и DemoSession, и зеркало SwimSolver (удалено 26.11.2026). Дублировать её было нельзя — за время
 * работы над стендом копия решателя трижды молча разъезжалась с оригиналом, и каждый
 * раз это стоило часа поисков. Общий класс делает совпадение структурным, а не удачей.
 *
 * ЧТО СЮДА ВХОДИТ И ПОЧЕМУ ИМЕННО ТАК
 * -----------------------------------
 *
 * ТОЛЬКО ГРАНИЧНЫЕ КЛЕТКИ. Внутренние в контактах не участвуют вообще — их держат
 * связи и площади. Это главная оптимизация: у тела 947 клеток и около 200 граничных,
 * то есть работы впятеро меньше, чем при честном переборе всех. Внутренняя клетка
 * физически не может оказаться снаружи, не протащив за собой границу, а границу мы
 * и стережём.
 *
 * СВЯЗАННЫЕ ПАРЫ НЕ СТАЛКИВАЮТСЯ. Это не оптимизация, а необходимость: в покое соседи
 * стоят на 0.6 при сумме радиусов 1.0, то есть перекрываются на 40% и были бы в
 * вечном контакте. Проверка идёт по списку смежности, а не по расстоянию.
 *
 * DDA ПО СВИП-ПУТИ (Amanatides & Woo). В сетку кладётся не точка, а весь отрезок,
 * пройденный за подшаг. Отсюда отсутствие туннелирования: даже если частица за подшаг
 * перелетела двадцать ячеек, обойдутся все двадцать, а не только концы.
 *
 * CCD ОБРЕЗАЕТ ПОДШАГ ПО ВРЕМЕНИ ПЕРВОГО КОНТАКТА. Ищется наименьшее t, при котором
 * круги сходятся до «ядра» core*(ri+rj). Обрезка только УМЕНЬШАЕТ перемещение, значит
 * энергии не добавляет никогда.
 *
 * ЭНЕРГИЯ. Позиционный решатель делает удар абсолютно неупругим — вся нормальная
 * скорость съедена. Скоростной проход возвращает ровно долю e от той скорости, с
 * которой тела РЕАЛЬНО сближались (она снимается ДО позиционного решателя, в cVn).
 * При e <= 1 энергия не может вырасти. Трение ограничено накопленным нормальным
 * импульсом — кулоновский конус, а не произвольное торможение.
 */
class BoundaryContacts(
    n: Int,
    /** Индексы граничных клеток. Только они участвуют в контактах. */
    internal var verts: IntArray,
    /** Смежность в формате CSR: adjStart[i]..adjStart[i+1] — соседи клетки i. */
    internal var adjStart: IntArray,
    internal var adj: IntArray,
    radius: FloatArray,
    /** Сторона ячейки сетки. Должна быть не меньше наибольшего диаметра контакта. */
    internal var cellSize: Float,
    private val contactScale: Float,
    internal val ccdCore: Float,
    /**
     * Доля скорости сближения, возвращаемая отскоком. См. solveRestitution.
     */
    @Suppress("unused")
    internal val restitution: Float,
    /** Трение касания; клиент меняет его на ходу (WorldEnvironment.contactFriction, PhysicsWorld.setEnvironment). */
    internal var friction: Float,
    /** Средняя длина связи — масштаб, в котором задан потолок поправки. */
    internal val meanLink: Float,
    /** Потолок поправки контакта за подшаг, в долях средней связи. */
    private val contactMaxStep: Float,
    /**
     * РАДИУС КОНТАКТА, взятый из ГЕОМЕТРИИ ГРАНИЦЫ, а не из радиуса клетки.
     *
     * Непроницаемость мембраны держится на одном условии: круги двух СОСЕДНИХ
     * граничных клеток обязаны перекрываться, иначе между ними остаётся щель, и
     * пройти сквозь неё можно не нарушив ни одного правила. Радиус клетки этого не
     * гарантирует — он рисовальный и задаётся в редакторе как угодно. В теле с
     * клетками 0.5 и 0.2 при шаге решётки 0.6 круги мелких по прежней формуле
     * накрывали 0.48 из 0.6, то есть в мембране была дыра шириной 0.12.
     *
     * Поэтому радиус берётся как ПОЛОВИНА САМОГО ДЛИННОГО ГРАНИЧНОГО РЕБРА клетки,
     * умноженная на небольшой запас. Тогда соседи по контуру перекрываются ВСЕГДА,
     * какие бы радиусы ни нарисовал игрок.
     *
     * Окно для этого числа узкое с обеих сторон, и обе границы измерены:
     * длиннейшее граничное ребро 0.0364 — ниже него щель; ближайшая НЕСВЯЗАННАЯ
     * пара граничных клеток 0.0418 — выше него они попадают в вечный ложный
     * контакт и тело само себя распирает. Запас между ними всего 1.15x.
     *
     * ПРИ ПЕРЕНОСЕ: тело растёт, и длина рёбер меняется. Радиус надо пересчитывать
     * при изменении топологии, а не один раз на старте. И проверять, что запас
     * 1.15x не съеден: если у какой-то клетки граничное ребро станет длиннее
     * ближайшей несвязанной пары, кругами на вершинах мембрану уже не сшить, и
     * придётся сталкиваться с РЕБРОМ как с отрезком.
     */
    contactRadius: FloatArray,
    config: ContactConfig = ContactConfig(),
) : Cloneable {
    /** Число частиц мира. Растёт, когда мир дописывает тело (grow). */
    internal var n = n; private set
    private var radius = radius
    private var contactRadius = contactRadius
    private val optionContactOmegaH = config.CONTACT_OMEGA_H
    internal val optionBpMargin = config.BP_MARGIN
    internal val optionCtSweepFlip = config.CT_SWEEP_FLIP
    private val optionCcdAlways = config.CCD_ALWAYS
    internal val optionCcdGate = config.CCD_GATE
    internal val optionPierceTear = config.PIERCE_TEAR
    private val optionPierceDepth = config.PIERCE_DEPTH
    private val optionRestFull = config.REST_FULL
    private val optionBpCheck = config.BP_CHECK
    internal val optionXpbdWarmStart = config.XPBD_WARM_START
    private var optionAblegacy = config.abLegacy
    internal val optionContactCompliance = config.CONTACT_COMPLIANCE
    internal val optionContactOmegaPair = config.CONTACT_OMEGA_PAIR
    private val optionContactSeal = config.CONTACT_SEAL
    var abLegacy: Boolean
        get() = optionAblegacy
        set(value) { optionAblegacy = value }

    // --- сетка широкой фазы ---
    //
    // ОТКРЫТАЯ АДРЕСАЦИЯ НА МАССИВАХ, А НЕ HashMap<Long, IntArray>. Сетка пересобирается
    // на КАЖДОМ подшаге (16 за тик), и каждая вставка с каждым запросом упаковывали ключ
    // в Long и шли в хеш-карту. Замер на теле из 1900 клеток: подготовка контактов —
    // пятая часть тика.
    //
    // Ячейка занята, если её метка равна метке этого подшага: чистить таблицу между
    // подшагами не нужно вовсе. Клетки ячейки лежат односвязным списком в общих массивах,
    // и новая цепляется В ХВОСТ — порядок обхода ячейки прежний, а от него зависит порядок
    // пар и, через него, результат.
    // --- пары-кандидаты ---
    internal var pairA = IntArray(4096)
    internal var pairB = IntArray(4096)
    internal var pairN = 0

    /**
     * БЛИЖНИЕ КАНДИДАТЫ — это и есть весь список пар: nearA/nearB указывают на pairA/pairB. В список
     * попадают только пары, которые могут коснуться (reach): дальние не дают ни отката, ни контакта,
     * ни гибели от перекрытия, а поиску пробоя после отсева по расстоянию тоже не нужны. Замер 10.11,
     * 34 червя: 119 тысяч пар на 3.4 тысячи контактов, и каждый подшаг все они проходили слияние и отбор.
     */
    internal var nearA = IntArray(4096)
    internal var nearB = IntArray(4096)
    // Номер записи покоя стабилен между перестройками широкой фазы. JFR 13.10:
    // повторный поиск по строке rest занимал 5.4% CPU на записи из 5620 тиков.
    // Добавлено 4 байта на кандидата: 4096 пар = 16 КБ (часть L1), 100k пар = 0.4 МБ (часть L2).
    // Массив читается потоком вместе с nearA/B, без новой хеш-таблицы и обхода клеток.
    internal var nearRestSlot = IntArray(4096)
    internal var nearN = 0

    /**
     * СПИСОК ПАР ЖИВЁТ ДОЛЬШЕ ОДНОГО ПОДШАГА.
     *
     * Широкая фаза строилась заново каждый подшаг — шестнадцать раз за тик по всему
     * контуру. На настоящей сессии игрока это 16.9% тика, при том что сам решатель
     * контактов — 0.6%: почти всё время уходило на то, чтобы заново выяснить, кто с кем
     * РЯДОМ, хотя за подшаг никто далеко не уезжает.
     *
     * Теперь ячейка сетки берётся с запасом (`optionBpMargin` от наибольшего радиуса), а
     * вершина перекладывается, только когда отъехала от своей привязки (bpX, bpY)
     * дальше половины запаса. Пока это не случилось ни с одной, список заведомо полон:
     * две вершины могут коснуться, только если между ними меньше суммы радиусов, а их
     * привязки тогда ближе стороны ячейки — значит пара в переборе 3x3 есть.
     * До 22.10 запас был общим: одна уехавшая вершина перестраивала весь мир. См.
     * AnchoredContactGrid.
     */
    internal var bpX = FloatArray(n)
    internal var bpY = FloatArray(n)
    /** Длина пути вершины на подшаге её привязки: у быстрой вершины начало пути дальше
     * половины запаса от привязки, это надо добавить к допуску пары. См. reach. */
    internal var bpSweep = FloatArray(n)
    internal var bpValid = false
    internal var bpMargin = 0.0f
    /** Разбор: сколько раз за прогон широкая фаза строилась заново и сколько раз звали. */
    var bpBuilds = 0L
    var bpCalls = 0L
    /** Разбор: сколько перекрывшихся пар не попало в список кандидатов. См. CT_BPCHECK. */
    var bpMissed = 0L
    /** Разбор: обновлений кандидатов с задетыми событием вершинами (pending) и неподвижных среди них — их обратный поиск. */
    var bpLocal = 0L
    var bpLocalStatic = 0L
    /** Разбор: полных пересборок широкой фазы (все вершины заново). */
    var bpFull = 0L
    private var mark = IntArray(n)
    private var stamp = 0

    /**
     * Номер прохода поиска пар ([stamp] у мира и копий островов, у воркеров — в [ParallelCandidates]) растёт на каждую
     * вершину запроса. На большом мире Int пройдёт круг за часы игры, и тогда номер совпадёт со старой пометкой соседа:
     * пара пропадёт. В параллельном поиске это ещё и недетерминированно, потому что воркеры разбирают куски как успеют.
     * Раз в тик, в главном потоке до островов (копии делят с миром массив пометок), номер за половиной Int обнуляется
     * вместе с пометками: за один тик к нему не прибавится и SUBSTEPS × n. На пары это не влияет, биты те же.
     * Нашла сессия rust-port 01.12.2026.
     */
    /** Разбор: таймеры стадий мира включены (ставит solveTick); наносекунды широкой фазы за всё время — [dbgBroadNs]. */
    internal var dbgTimeOn = false
    var dbgBroadNs = 0L

    internal fun renewQueryMarks() {
        if (stamp > STAMP_RENEW_AT) { java.util.Arrays.fill(mark, 0); stamp = 0 }
        parallelCandidates?.renewMarks()
    }

    /** Для оракула переполнения: пометки и номер прохода мира и воркеров (как будто Int прошёл почти круг). */
    internal fun dbgSetQueryStamp(markValue: Int, stampValue: Int) {
        java.util.Arrays.fill(mark, markValue); stamp = stampValue
        parallelCandidates?.dbgSetStamps(markValue, stampValue)
    }

    /** Для оракула переполнения: (номер прохода, наибольшая пометка) мира, затем каждого воркера параллельного поиска. */
    internal fun dbgQueryStamps(): List<IntArray> {
        val out = ArrayList<IntArray>()
        out.add(intArrayOf(stamp, mark.maxOrNull() ?: 0))
        parallelCandidates?.let { pc -> for (w in 0 until pc.workers) out.add(pc.dbgStamp(w)) }
        return out
    }

    // --- контакты ---
    internal var cI = IntArray(4096)
    internal var cJ = IntArray(4096)
    internal var cNx = FloatArray(4096)
    internal var cNy = FloatArray(4096)
    internal var cVn = FloatArray(4096)
    internal var cLam = FloatArray(4096)
    /** Накопленный множитель контакта. См. optionXpbdWarmStart. */
    internal var cLamTot = FloatArray(4096)
    /** Перенесённая часть множителя после потолка; ниже неё множитель не опускается. -1 — ещё не считана. */
    internal var cLamInit = FloatArray(4096)
    internal var cN = 0

    private var toi = FloatArray(n)
    /** Острова CCD: клетки, связанные опасными парами. См. ccdClamp. */
    private var ccdParent = IntArray(n)
    private var islM = FloatArray(n)
    private var islX = FloatArray(n)
    private var islY = FloatArray(n)

    /** Накопитель сил на клетку за подшаг. См. applyForces. */
    internal var frcX = FloatArray(n)
    internal var frcY = FloatArray(n)
    internal var frcW = FloatArray(n)
    /** Доля, на которую урезан суммарный толчок клетки потолком. См. applyForces. */
    internal var frcS = FloatArray(n)
    /** Импульс каждого контакта, чтобы урезать его СИММЕТРИЧНО обоим концам. */
    internal var cAx = FloatArray(4096)
    internal var cAy = FloatArray(4096)
    private var frcZ = IntArray(n)
    /**
     * Число контактов ЖЁСТКОГО КЛАСТЕРА, а не отдельной его клетки.
     *
     * Нужно потому, что applyRigid двигает весь кластер целиком: пять касающихся
     * клеток одной кости дают кости пять полных сил, то есть пятикратную жёсткость
     * при её же массе в знаменателе. Считая контакты по клетке, расщепление массы
     * этого не видит. Замер на кирпиче: рывок за кость разгонялся до 10.7 связей/с
     * при вложенных рукой 3.1, и потолок скорости срабатывал 262 раза.
     */
    private var boneZ = IntArray(0)
    private var boneZStamp = IntArray(0)
    internal var frcStamp = IntArray(n) { -1 }
    private var frcList = IntArray(256)
    private var frcN = 0
    internal var pass = 0
    /**
     * ЗАЯВКИ НА СМЕРТЬ КЛЕТКИ: центр одной зашёл внутрь радиуса другой.
     *
     * Условие «центр внутри радиуса»
     * строго строже условия контакта: контакт есть при d < ri + rj, а центр внутри —
     * при d < rj, что заведомо меньше. Значит все кандидаты уже лежат в списке
     * контактов, и проверка сводится к одному сравнению в цикле, который и так идёт.
     * Но конечной позиции недостаточно при открытии новой поверхности:
     * начальное перекрытие сохраняет уже существующий проход CCD, см. startDeep.
     *
     * Решатель сам никого не убивает: он складывает номера сюда, а хозяин тела
     * разбирается с топологией после подшага. Убивать посреди обхода нельзя — список
     * контактов и смежность собраны на текущую топологию.
     */
    private var damage = ContactDamageCandidates(n)
    val killN: Int get() = damage.count
    val killList: IntArray get() = damage.ids
    internal var startDeep = ContactDamageCandidates(n)

    /**
     * ГИБЕЛЬ ДЕЛАЕТ УСТАРЕВШИМИ КАСАНИЯ ТОЛЬКО СВОИХ ОРГАНИЗМОВ (01.12.2026, детерминизм островов).
     *
     * После гибели посреди подшага (BodyState.finishContactStage → applyKills) у задетых организмов касания этого
     * подшага устарели: погибшие клетки выведены из касаний, отломки сдвинуты (fractureOrientation), организм мог
     * разделиться. Отскок и отметка частиц касаний (markVelocityTouched) такие касания пропускают.
     *
     * Прежде пропускал весь мир (признак contactsStale): гибель в одном теле снимала отскок у касаний всех тел мира в
     * этом подшаге, а с островами — только у тел, идущих с миром, ведь остров без события свой отскок делает. Режим
     * островов игра выбирает по замеру времени (IslandChooser), поэтому биты зависели от замера, и повтор .bug на другой
     * машине мог разойтись с записью. Разбор IslandEventsTest: гибель клеток разорванного квадрата на подшаге 5, у пары
     * соседей далеко от него 6 сближающихся касаний; скорость клетки соседа без островов 3.186, с островами 3.129.
     *
     * Задеты организмы клеток из заявок на гибель (номера до деления) и все родившиеся делением при этой гибели (номер не
     * меньше [staleFreshFrom]). Пометка — номером подшага с гибелью, без очистки массива. Цена — проход по заявкам на
     * гибель и одна проверка на касание в отскоке, только в подшагах с гибелью.
     */
    private var staleOrg = IntArray(0)
    private var staleStamp = 0
    private var staleFreshFrom = Int.MAX_VALUE
    /** Без номеров организмов ([organismOf]) устаревшими считаются все касания — как было прежде у всего мира. */
    private var staleAll = false
    /** В этом подшаге была гибель: касания задетых организмов устарели ([staleContact]). */
    internal var staleOn = false
        private set

    /** Начало стадии касаний после решения: устаревших касаний нет. */
    internal fun clearStale() { staleOn = false }

    /** До гибели этого подшага (applyKills): пометить организмы заявок на гибель; [organismCount] — число организмов до неё. */
    internal fun markStaleOrganisms(organismCount: Int) {
        staleOn = true
        val of = organismOf
        if (of == null) { staleAll = true; return }
        staleAll = false
        if (staleOrg.size < organismCount) staleOrg = IntArray(grownCapacity(staleOrg.size, organismCount))
        if (staleStamp == Int.MAX_VALUE) { java.util.Arrays.fill(staleOrg, 0); staleStamp = 0 }
        val s = ++staleStamp
        val ids = damage.ids
        for (k in 0 until damage.count) staleOrg[of[ids[k]]] = s
        staleFreshFrom = organismCount
    }

    /** Касание [c] устарело гибелью этого подшага ([markStaleOrganisms]): у одной из его клеток организм задет. */
    internal fun staleContact(c: Int): Boolean {
        if (staleAll) return true
        val of = organismOf!!
        return staleOrganism(of[cI[c]]) || staleOrganism(of[cJ[c]])
    }

    private fun staleOrganism(o: Int): Boolean = o >= staleFreshFrom || staleOrg[o] == staleStamp

    /**
     * ПРОБИТАЯ МЕМБРАНА: рёбра контура, сквозь которые ПРОШЁЛ центр чужой клетки.
     *
     * Исходная посылка «контур непроницаем» оказалась неверной: контакт — сила, а силу
     * всегда можно пересилить. Рукой свободную частицу протаскивало сквозь медузу
     * насквозь, не порвав ни одной связи (стенд PERF_PUSH). Значит мембрана должна не
     * «не пускать», а ЛИБО не пустить, ЛИБО порваться — и последнее надо ловить прямо,
     * геометрией, а не надеяться на силу.
     *
     * Проверка точная: отрезок пути клетки за подшаг против отрезка граничного ребра.
     * Центр не может оказаться внутри, не пересёкши контур. Замер на том же стенде:
     * за 3840 подшагов пересечение случилось РОВНО ОДИН раз — в момент входа. То есть
     * правило срабатывает по делу и не сыплет разрывами.
     *
     * Складываем пары клеток ребра, хозяин тела сам найдёт связь и порвёт её: рвать
     * посреди обхода нельзя, список контактов собран на текущую топологию.
     */
    var pierceN = 0
        private set
    var pierceA = IntArray(16)
        private set
    var pierceB = IntArray(16)
        private set

    /** Граничные рёбра каждой клетки: bndStart[i]..bndStart[i+1] — номера в bndOther. */
    internal var bndStart = IntArray(0)
    internal var bndOther = IntArray(0)
    /** Внутренняя вершина ребра, параллельно bndOther. -1 у голого ребра. */
    internal var bndOpp = IntArray(0)

    /** Хозяин тела разобрал пробои — список можно чистить. */
    fun clearPierce() { pierceN = 0 }

    private fun pierce(a: Int, b: Int) {
        for (k in 0 until pierceN) if ((pierceA[k] == a && pierceB[k] == b) || (pierceA[k] == b && pierceB[k] == a)) return
        if (pierceN == pierceA.size) { pierceA = pierceA.copyOf(pierceN * 2); pierceB = pierceB.copyOf(pierceN * 2) }
        pierceA[pierceN] = a; pierceB[pierceN] = b; pierceN++
    }

    /**
     * ПРОШЛА ЛИ КЛЕТКА СКВОЗЬ РЕБРО. Отрезок пути (1->2) против отрезка ребра (3-4).
     *
     * Мало пересечься — надо УЙТИ ЗА ребро на заметную глубину. На покоящемся стыке двух
     * кусков клетки стоят вплотную к чужому контуру и дрожат около его линии в последнем
     * знаке: голое пересечение отрезков там срабатывает постоянно, и тело рвёт само себя
     * (проверка «тело не должно ехать» падала на 6.5 при пороге 1). Поэтому требуем, чтобы
     * конец пути отстоял от линии ребра не меньше чем на `depth`.
     */
    private fun segCross(x1: Float, y1: Float, x2: Float, y2: Float,
                         x3: Float, y3: Float, x4: Float, y4: Float, depth: Float): Boolean {
        val d1 = (x2 - x1) * (y3 - y1) - (y2 - y1) * (x3 - x1)
        val d2 = (x2 - x1) * (y4 - y1) - (y2 - y1) * (x4 - x1)
        if ((d1 > 0.0f) == (d2 > 0.0f)) return false
        val ex = x4 - x3; val ey = y4 - y3
        val d3 = ex * (y1 - y3) - ey * (x1 - x3)
        val d4 = ex * (y2 - y3) - ey * (x2 - x3)
        if ((d3 > 0.0f) == (d4 > 0.0f)) return false
        val len2 = ex * ex + ey * ey
        if (len2 < 1e-18f) return false
        // |d4| / |ребро| — это и есть расстояние от конца пути до линии ребра.
        return d4 * d4 > depth * depth * len2
    }

    /**
     * ПРОВЕРКА ПРОБОЯ ПОСЛЕ КАЖДОЙ ИТЕРАЦИИ РЕШАТЕЛЯ, а не только на нулевой.
     *
     * Поиск пробоя живёт в prepare, а prepare зовётся раз в подшаг, на нулевой итерации.
     * Значит проверяется только движение, которое клетка успела сделать к этому моменту:
     * интегрирование плюс стадии нулевой итерации. Смещение остальных трёх итераций —
     * связей, площадей, изгиба, проекции кости и контактов — не проверялось вовсе, а на
     * таране именно решатель и заводит клетку внутрь, расталкивая сжатую ткань.
     *
     * Список пар-кандидатов тот же, что собрал prepare в этом подшаге, поэтому проверка
     * ничего не строит заново и стоит столько же, сколько стоила одна.
     */
    fun scanPierce(px: FloatArray, py: FloatArray, qx: FloatArray, qy: FloatArray) {
        if (optionPierceTear) findPierce(px, py, qx, qy)
    }

    /**
     * ПЕРЕСЕЧЕНИЕ ТОЛЬКО СНАРУЖИ ВНУТРЬ. Именно этого правилу пробоя и не хватало.
     *
     * Голое пересечение отрезков не различает сторон, и на покоящемся стыке двух кусков
     * срабатывало постоянно: клетки стоят вплотную к чужому контуру (круги соседей по
     * контуру обязаны перекрываться, см. optionContactSeal), то есть почти НА линии соседнего
     * ребра, и дрожание в последнем знаке переставляет их с одной стороны прямой на
     * другую. Проверка «тело не трогают, оно не должно ехать» падала на 127 при пороге 1 —
     * мембрана шинковала сама себя. Лечили это порогом по глубине, и он одновременно и не
     * спасал (1.37 при пороге 1), и терял настоящие пробои.
     *
     * Сторона известна локально: у граничного ребра ровно один живой треугольник, и его
     * третья вершина лежит ВНУТРИ тела (boundOpp). Значит внешняя нормаль берётся без
     * обхода контура и без намотки, а пробоем считается только переход с внешней стороны
     * на внутреннюю ЗА ОДИН ПОДШАГ — то есть по свёрнутому пути, как и просит CCD.
     * Дрожание около линии такого перехода не даёт: оно симметрично, а это условие нет.
     */
    private fun inward(qx: FloatArray, qy: FloatArray, px: FloatArray, py: FloatArray,
                       i: Int, a: Int, b: Int, opp: Int): Boolean {
        // Голое ребро: ни одного треугольника, внутренней стороны нет вовсе.
        if (opp < 0) return false
        // ЗНАК СЧИТАЕТСЯ В СИСТЕМЕ САМОГО РЕБРА, ОТДЕЛЬНО НА НАЧАЛО И НА КОНЕЦ ПОДШАГА.
        //
        // Сначала я брал нормаль по КОНЕЧНОМУ положению ребра и сравнивал с ним обе точки
        // пути клетки. На таране это почти не срабатывает: там не клетка влетает в ткань,
        // а ТКАНЬ НАБЕГАЕТ НА КЛЕТКУ, и собственный путь клетки конечного положения ребра
        // может не пересекать вовсе. Замер: 23 срабатывания за 90 тиков при семистах
        // проникших клетках. В системе ребра движение становится относительным, и
        // набегающая мембрана ловится так же, как влетающая клетка.
        val ex0 = qx[b] - qx[a]; val ey0 = qy[b] - qy[a]
        val ex1 = px[b] - px[a]; val ey1 = py[b] - py[a]
        if (ex0 * ex0 + ey0 * ey0 < 1e-18f || ex1 * ex1 + ey1 * ey1 < 1e-18f) return false
        var n0x = -ey0; var n0y = ex0
        if (n0x * (qx[opp] - qx[a]) + n0y * (qy[opp] - qy[a]) > 0.0f) { n0x = -n0x; n0y = -n0y }
        var n1x = -ey1; var n1y = ex1
        if (n1x * (px[opp] - px[a]) + n1y * (py[opp] - py[a]) > 0.0f) { n1x = -n1x; n1y = -n1y }
        val s0 = n0x * (qx[i] - qx[a]) + n0y * (qy[i] - qy[a])
        val s1 = n1x * (px[i] - px[a]) + n1y * (py[i] - py[a])
        val el2 = ex1 * ex1 + ey1 * ey1
        val t = ((px[i] - px[a]) * ex1 + (py[i] - py[a]) * ey1) / el2
        // РАЗБОР: по какой именно причине ребро не считается пробитым. Без разделения
        // «не дошла» и «уже была внутри» починить нечего — это разные болезни.
        if (i == pierceWatch) {
            pwEdges++
            if (s1 < 0.0f) {
                pwEndedIn++
                if (t <= -0.1f || t >= 1.1f) pwOffEnd++
                else if (s0 <= 0.0f) pwWasIn++
            }
        }
        // Было снаружи, стало внутри — и ровно это пробой.
        if (s0 <= 0.0f || s1 >= 0.0f) return false
        // Поперёк ребра, а не мимо его концов: иначе рвалось бы ребро, через которое
        // клетка и не проходила. Запас по десятой доле — на наклон ребра за подшаг.
        return t > -0.1f && t < 1.1f
    }

    /**
     * ПРОБОЙ КЛЕТКИ [i] ПО РЁБРАМ ВОКРУГ КЛЕТКИ КОНТУРА [j] И ЕЁ СОСЕДЕЙ. См. findPierce.
     */
    private fun pierceAround(qx: FloatArray, qy: FloatArray, px: FloatArray, py: FloatArray,
                             i: Int, j: Int, org: IntArray, out: PierceBuffer) {
        if (org[i] == org[j]) return
        // Ребро с концом без касаний (присоска, cellNoContact) проницаемо: мембрана там дырявая
        // нарочно, еду втягивают сквозь неё. Иначе втянутая еда «пробивала» ребро присоски
        // (отчёт 04.11 18:42: связь зиготы с присоской рвалась при всасывании, причина «пробой»).
        val nc = noContact
        // Контур частицы с группой касаний (террейн) пробоем не рвётся: сквозь террейн не пускают
        // касания с CCD, а рвать его незачем. Пары с террейном — большая часть пар у пещер, и поиск
        // пробоя по ним занимал треть тика (профиль 04.11).
        val g = group
        if (g != null && g[j] != 0) return
        // Только рёбра самой вершины j: пересечённое ребро находится через пару с его ближним концом,
        // она проходит отсев findPierceRange. Второй шаг по контуру здесь больше не нужен.
        for (s2 in bndStart[j] until bndEnd[j]) {
            val o = bndOther[s2]
            if (nc != null && nc[o]) continue
            if (o != i && org[o] == org[j] && inward(qx, qy, px, py, i, j, o, bndOpp[s2])) {
                out.add(j, o); if (i == pierceWatch) pwHits++
            }
        }
    }

    /**
     * ОТСЕВ ПОИСКА ПРОБОЯ ПО РАССТОЯНИЮ. Чтобы пересечь ребро, центр клетки в конце подшага должен
     * оказаться у самого ребра: от его ближнего конца не дальше половины длины плюс сдвиг за подшаг.
     * Граница для рёбер вокруг подвижной вершины контура — [moverReach], неподвижной — [staticReach].
     * Замер 10.11, 34 червя, 16 подшагов: на настоящих пробоях центр клетки ближе 1.5 контактного
     * радиуса к концу ребра (725 из 728 случаев), а таких пар 1–2.5%, поэтому поиск стоил 27% всей
     * работы впустую. Длина ребра — настоящая, чтобы не терять редкие случаи на длинных рёбрах.
     *
     * С 01.12.2026 граница считается по требованию (findPierceRange), а не проходом по всем подвижным вершинам: проход
     * шёл раз в два подшага, а с законом «список пар каждый подшаг» — на каждом (S24, толпа 30k: +0.06 мс к тику).
     * Нужна же она только паре разных организмов, прошедшей отсев по сумме радиусов, — их единицы на тысячи вершин.
     * Массивы [pierceReach] и [pierceMove] остались выгрузке для карты (CUDA): их заполняет [exportPierceBounds].
     */
    internal var pierceReach = FloatArray(0)
    internal var pierceMove = FloatArray(0)

    /**
     * Живая длина границ отсева (01.12.2026): прежде массивы заводились заново нулями точно по n, когда n вырастало (на
     * первом шаге после каждого нового тела), — теперь они с запасом, а при росте n обнуляются на месте на всём [0, n):
     * значения те же, что у новых массивов (их прежние значения читать нельзя).
     */
    private var pierceBoundsN = 0

    private fun ensurePierceBounds() {
        if (pierceBoundsN >= n) return
        if (pierceReach.size < n) { val cap = particleCapacity(pierceReach.size, n); pierceReach = FloatArray(cap); pierceMove = FloatArray(cap) }
        else { java.util.Arrays.fill(pierceReach, 0, n, 0.0f); java.util.Arrays.fill(pierceMove, 0, n, 0.0f) }
        pierceBoundsN = n
    }

    internal val moverVertexCount: Int get() = moverCount

    /** Граница неподвижной вершины: половина самого длинного её ребра, её соседи не движутся. */
    private fun staticReach(v: Int, px: FloatArray, py: FloatArray): Float {
        var maxLen2 = 0.0f
        for (s in bndStart[v] until bndEnd[v]) {
            val o = bndOther[s]
            val ex = px[o] - px[v]; val ey = py[o] - py[v]
            val len2 = ex * ex + ey * ey
            if (len2 > maxLen2) maxLen2 = len2
        }
        return 0.5f * sqrt(maxLen2)
    }

    /**
     * Граница подвижной вершины [v]: половина самой длинной её стороны контура плюс тройной наибольший сдвиг за подшаг —
     * её и соседей по контуру. Ход — с запасом вдвое: граница служила два подшага (список пар обновлялся через подшаг);
     * теперь она считается на месте, запас оставлен прежним — меньший сузил бы отсев пробоя (другая физика, не мерено).
     * Арифметика та же, что у прохода до 01.12.2026, — те же биты.
     */
    private fun moverReach(v: Int, px: FloatArray, py: FloatArray, qx: FloatArray, qy: FloatArray): Float {
        val mx = px[v] - qx[v]; val my = py[v] - qy[v]
        var maxMove2 = mx * mx + my * my
        var maxLen2 = 0.0f
        for (s in bndStart[v] until bndEnd[v]) {
            val o = bndOther[s]
            val ex = px[o] - px[v]; val ey = py[o] - py[v]
            val len2 = ex * ex + ey * ey
            if (len2 > maxLen2) maxLen2 = len2
            val ox = px[o] - qx[o]; val oy = py[o] - qy[o]
            val move2 = ox * ox + oy * oy
            if (move2 > maxMove2) maxMove2 = move2
        }
        return 0.5f * sqrt(maxLen2) + 3.0f * sqrt(maxMove2)
    }

    /**
     * Границы отсева всех подвижных вершин — в [pierceReach] и [pierceMove], только для выгрузки на карту (SubstepExport):
     * поиск пробоя здесь считает их по требованию ([moverReach]). Неподвижные — по месту (staticReach), у них нули.
     */
    internal fun exportPierceBounds(px: FloatArray, py: FloatArray, qx: FloatArray, qy: FloatArray) {
        ensurePierceBounds()
        for (a in 0 until moverCount) {
            val v = movers[a]
            val mx = px[v] - qx[v]; val my = py[v] - qy[v]
            pierceMove[v] = sqrt(mx * mx + my * my)
            pierceReach[v] = moverReach(v, px, py, qx, qy)
        }
    }

    private var serialPierce = PierceBuffer()
    private var parallelPierce: ParallelPierce? = null

    internal val candidatePairCount: Int get() = pairN

    /** Найденные рёбра — в общий список, в порядке кусков (см. ParallelPierce). */
    internal fun addPierces(found: PierceBuffer) {
        var k = 0
        while (k < found.n) { pierce(found.edges[k], found.edges[k + 1]); k += 2 }
    }

    /**
     * ПОИСК ПРОБОЯ. Идёт по УЖЕ ГОТОВОМУ списку пар-кандидатов, поэтому почти ничего не
     * стоит: у клетки контура не больше пары граничных рёбер, то есть на пару приходится
     * до четырёх проверок отрезков по двадцать операций каждая.
     *
     * Полный перебор (каждая вершина против всех 436 рёбер) обошёлся бы в 190 тысяч
     * проверок за подшаг, три миллиона за тик — вот это было бы дорого. По кандидатам
     * выходит порядка тысячи за подшаг.
     *
     * На толпе это уже не тысяча. Замер 09.11, 34 червя (96k клеток, 16 подшагов): ~186 тысяч пар и
     * ~500 тысяч проверок рёбер за подшаг, подтверждается 0.07%; в профиле 34% тика в одном потоке.
     * Удешевить саму проверку не вышло, все варианты побитово совпали, мс на тик в одном потоке (два
     * прогона): как есть 597/626; конец подшага первым 603/615; без повторной проверки ребра той же
     * клеткой 637/716; нормали рёбер заранее, одной записью на ребро 685/702. На 8 воркерах разницы
     * тоже нет. Снизить цену можно только числом проверок, а это уже другая физика.
     */
    private fun findPierce(px: FloatArray, py: FloatArray, qx: FloatArray, qy: FloatArray) {
        // Поверхность подключена под нынешнее число частиц: её начала строк — начала строк топологии, а они с
        // запасом ёмкости (Capacity.kt, 29.11.2026) — длина не меньше n + 1, а не ровно.
        if (bndStart.size < n + 1) return
        val org = organismOf ?: return
        // ДВА ОГРАНИЧИТЕЛЯ, без которых правило рвёт тело само по себе.
        //
        // Первый: пробить можно только ЧУЖУЮ мембрану. Своя клетка лежит у своего же
        // контура вплотную (круги соседей по контуру обязаны перекрываться, см.
        // optionContactSeal), то есть почти на линии соседнего ребра, и любое дрожание в
        // последнем знаке переставляет её с одной стороны прямой на другую. Проверка
        // «тело не трогают, оно не должно ехать» падала на 127 при пороге 1: мембрана
        // шинковала сама себя.
        //
        // Второй: клетка должна ЗАМЕТНО сдвинуться. Пересечение на нулевом отрезке —
        // всегда про округление, а не про движение.
        val w = workers
        // Разбор по одной клетке (CT_WATCH) пишет общие счётчики — только в одном потоке.
        if (w != null && w.count > 1 && pairN >= PARALLEL_PAIRS_MIN && pierceWatch < 0) {
            (parallelPierce ?: ParallelPierce(this, w.count).also { parallelPierce = it }).run(w, px, py, qx, qy, org)
        } else {
            serialPierce.n = 0
            findPierceRange(0, pairN, px, py, qx, qy, org, serialPierce)
            addPierces(serialPierce)
        }
        // ОДНА СТРОКА НА ПОДШАГ, И ТОЛЬКО КОГДА КЛЕТКА РЕАЛЬНО ШЛА: «чужих пар 0»
        // означает, что пробой её даже не смотрел, а «уже была внутри» — что смотрел и
        // отказался, потому что начало подшага она встретила уже за линией.
        if (pierceWatch >= 0 && pwLeft > 0) {
            val mw = sqrt((px[pierceWatch] - qx[pierceWatch]) * (px[pierceWatch] - qx[pierceWatch]) +
                (py[pierceWatch] - qy[pierceWatch]) * (py[pierceWatch] - qy[pierceWatch])) / meanLink
            if (mw > pwMinMove) {
                pwLeft--
                // ПОЛНЫЙ ПЕРЕБОР ПО ОДНОЙ КЛЕТКЕ: нашёл бы пробой тот же знаковый фильтр,
                // если бы смотрел ВСЕ рёбра контура, а не только рёбра вокруг партнёров по
                // паре? Это и есть проверка на покрытие. Счётчики причин на время перебора
                // сохраняются, иначе разбор сам себя затопчет.
                val sE = pwEdges; val sI = pwEndedIn; val sW = pwWasIn; val sO = pwOffEnd
                var full = 0; var fa = -1; var fb = -1
                val iw = pierceWatch
                for (a in 0 until n) {
                    if (bndEnd[a] <= bndStart[a] || org[a] == org[iw]) continue
                    for (s2 in bndStart[a] until bndEnd[a]) {
                        val b = bndOther[s2]
                        if (a > b || a == iw || b == iw) continue
                        if (inward(qx, qy, px, py, iw, a, b, bndOpp[s2])) {
                            full++; if (fa < 0) { fa = a; fb = b }
                        }
                    }
                }
                pwEdges = sE; pwEndedIn = sI; pwWasIn = sW; pwOffEnd = sO
                if (full > 0) {
                    val dla = sqrt((px[iw] - px[fa]) * (px[iw] - px[fa]) + (py[iw] - py[fa]) * (py[iw] - py[fa])) / meanLink
                    val dlb = sqrt((px[iw] - px[fb]) * (px[iw] - px[fb]) + (py[iw] - py[fb]) * (py[iw] - py[fb])) / meanLink
                    val el = sqrt((px[fa] - px[fb]) * (px[fa] - px[fb]) + (py[fa] - py[fb]) * (py[fa] - py[fb])) / meanLink
                    println(("[полный] тик %d #%d: ПОЛНЫЙ ПЕРЕБОР НАШЁЛ %d, ребро #%d-#%d длиной %.2f св, " +
                        "до концов %.2f и %.2f св, радиусы %.2f/%.2f/%.2f (своё/конец/конец)")
                        .format(tickNo, iw, full, fa, fb, el, dla, dlb,
                            contactRadius[iw] / meanLink, contactRadius[fa] / meanLink, contactRadius[fb] / meanLink))
                }
                println("[пробой] тик %d #%d ход %.3f св, чужих пар %d, рёбер %d, кончила внутри %d (мимо концов %d, была внутри %d), пробоев %d"
                    .format(tickNo, pierceWatch, mw, pwPairs, pwEdges, pwEndedIn, pwOffEnd, pwWasIn, pwHits))
            }
        }
        pwPairs = 0; pwEdges = 0; pwEndedIn = 0; pwWasIn = 0; pwOffEnd = 0; pwHits = 0
    }

    /** Пары кандидатов [from, to): найденные рёбра в [out], в порядке пар. См. findPierce. */
    internal fun findPierceRange(from: Int, to: Int, px: FloatArray, py: FloatArray, qx: FloatArray, qy: FloatArray,
                                 org: IntArray, out: PierceBuffer) {
        val minMove = 1e-3f * meanLink
        val grp = group
        val inv = lastInvMass!!
        for (p in from until to) {
            val i = pairA[p]; val j = pairB[p]
            if (org[i] == org[j]) continue
            // Пара с террейном (группа касаний) пробоем не проверяется ни в какую сторону: см. pierceAround.
            if (grp != null && (grp[i] != 0 || grp[j] != 0)) continue
            val dx = px[i] - px[j]; val dy = py[i] - py[j]
            val d2 = dx * dx + dy * dy
            // ТОЛЬКО ПАРЫ, КОТОРЫЕ СПИСОК СОДЕРЖИТ ЗАВЕДОМО (закон 01.12.2026, детерминизм островов). Полнота списка
            // обещана лишь для пар ближе суммы радиусов касания (см. bpX); пары дальше в нём есть или нет — смотря по
            // истории привязок вершин, а она у острова своя (запас с нуля), у мира своя. Пробой через такого «дальнего
            // партнёра» находился в одном режиме и не находился в другом. Потери нет: сторона контура не длиннее
            // LINK_MAX_STRETCH × покой, а радиус касания её концов — не меньше половины покоя × CONTACT_SEAL (те же 1.05),
            // поэтому вершина, пересёкшая ребро, ближе к его ближнему концу, чем половина ребра плюс свой сдвиг за подшаг,
            // то есть ближе суммы радиусов, пока сдвиг меньше её собственного радиуса.
            val g = contactRadius[i] + contactRadius[j]
            if (d2 > g * g) continue
            // Сдвиг за этот подшаг и граница вокруг партнёра — на месте, и граница только у сдвинувшейся вершины.
            val mi = sqrt((px[i] - qx[i]) * (px[i] - qx[i]) + (py[i] - qy[i]) * (py[i] - qy[i]))
            val mj = sqrt((px[j] - qx[j]) * (px[j] - qx[j]) + (py[j] - qy[j]) * (py[j] - qy[j]))
            if (mi > minMove) {
                val ri = (if (inv[j] > 0.0f) moverReach(j, px, py, qx, qy) else staticReach(j, px, py)) + mi
                if (d2 <= ri * ri) pierceAround(qx, qy, px, py, i, j, org, out)
            }
            if (mj > minMove) {
                val rj = (if (inv[i] > 0.0f) moverReach(i, px, py, qx, qy) else staticReach(i, px, py)) + mj
                if (d2 <= rj * rj) pierceAround(qx, qy, px, py, j, i, org, out)
            }
            if (i == pierceWatch || j == pierceWatch) pwPairs++
        }
    }

    /** Кто в каком организме — ставит хозяин тела. Нужно поиску пробоя. */
    var organismOf: IntArray? = null

    /**
     * Клетки без касаний (BodyState.cellNoContact) — ставит хозяин тела. Учитываются при обновлении
     * набора по месту ([updateSurface]); после полной пересборки хозяин отдаёт их тем же путём
     * (BodyState.applyNoContact).
     */
    var noContact: BooleanArray? = null

    /** Группы касаний (BodyState.cellGroup) — ставит хозяин тела; одна ненулевая группа не сталкивается ([bonded]). */
    var group: IntArray? = null

    // --- РАЗБОР ПРОБОЯ ПО ОДНОЙ КЛЕТКЕ (CT_WATCH=номер). Только для дознания. ---
    /** Клетка, по которой печатать разбор пробоя. -1 — молчать. */
    var pierceWatch = config["CT_WATCH"]?.toIntOrNull() ?: -1
    /** Номер тика — ставит хозяин. Нужен только трассе, чтобы привязать её к журналу. */
    var tickNo = 0
    /** Печатать только подшаги, где клетка прошла больше этого в долях связи. */
    private val pwMinMove = config["CT_WATCH_MOVE"]?.toFloatOrNull() ?: 0.2f
    private var pwLeft = config["CT_WATCH_LINES"]?.toIntOrNull() ?: 300
    private var pwPairs = 0
    private var pwEdges = 0
    private var pwEndedIn = 0
    private var pwWasIn = 0
    private var pwOffEnd = 0
    private var pwHits = 0

    /**
     * Сколько раз контакт ПРИТЯНУЛ пару вместо того, чтобы оттолкнуть.
     *
     * У ограничения с накопленным множителем это возможно: пока пара ещё перекрыта,
     * но уже расходится, приращение выходит отрицательным и растворяет накопленный
     * множитель. Для двустороннего ограничения это правильно, для контакта — нет:
     * контакт умеет только толкать. Отсюда и берётся прилипание.
     */
    var attractN = 0
        private set

    /** Порог смерти в долях контактного радиуса и выключатель. Ставит хозяин. */
    var killOnDeep = false
    var killDepth = 1.0f

    /**
     * НЕУЯЗВИМОСТЬ ДЕЛЯЩИХСЯ: клетка, у которой дорастает связь (новорождённая и её соседи по
     * связям, BodyState.markGrowingCells), глубоким касанием не убивает и не гибнет — пара
     * только расталкивается. Новорождённая появляется почти в родителе (деление), и соседи
     * родителя иначе убили бы её в первом же подшаге. Метка — номер шага: immuneStamp[i] ==
     * immuneNow. Читается только на пути смерти (редко). Ставит хозяин.
     */
    var immuneStamp = IntArray(0)
    var immuneNow = -1

    /**
     * МЯГКИЙ СТАРТ КАСАНИЙ НОВОРОЖДЁННОЙ: доля расстояния упора по клетке (BodyGrowth.
     * rampNewbornContacts), у пары — меньшая из двух. Null — никто не растёт: в паре одна
     * проверка. Ставит хозяин раз в шаг.
     *
     * ТОЛЬКО ВНУТРИ СВОЕГО ОРГАНИЗМА (20.11.2026, рост из зиготы, reference.md, находка 30). Мягкий
     * старт бережёт соседей родителя, из которого дочь выходит. Упор в неподвижную частицу (рельеф,
     * стенка) и в чужое тело — полный с первого подшага: прежде новорождённая у стены первые
     * BIRTH_GROW_TICKS тиков почти не отталкивалась, дорастающие связи затягивали её в стену, а за
     * ней — соседей и следующие стадии; так же она рождалась в чужой ткани. Стенды роста (ровная
     * решётка): «в стену» прошло 41 → 93 сцены из 123, проникновение 82 → 18 сцен, погибло клеток
     * 219 → 25; «два тела рядом» прошло 26 → 53 из 76, порвано связей 1375 → 142.
     */
    var contactRamp: FloatArray? = null

    private fun ramped(i: Int, j: Int, rr: Float): Float {
        val ramp = contactRamp ?: return rr
        val w = lastInvMass
        if (w != null && (w[i] <= 0.0f || w[j] <= 0.0f)) return rr
        val org = organismOf
        if (org != null && org[i] != org[j]) return rr
        val f = minOf(ramp[i], ramp[j])
        return if (f < 1f) rr * f else rr
    }

    private fun killImmune(i: Int, j: Int): Boolean {
        val s = immuneStamp
        return (i < s.size && s[i] == immuneNow) || (j < s.size && s[j] == immuneNow)
    }

    /** Сколько пар в списке контактов этого подшага и какие. Нужно снятию остатка по группам. */
    /**
     * ДАВЛЕНИЕ КОНТАКТА НА КЛЕТКУ: сумма модулей толчков, которые контакты дали клетке,
     * в единицах смещения. Копится, пока хозяин не обнулит. Null — не копить.
     */
    var pressure: FloatArray? = null

    /** Сколько толчков контакта получила клетка за тик. Пара к pressure. */
    var pressureN: IntArray? = null

    val contactCount: Int get() = cN
    /** Упор ли контакт [c] в неподвижное (свой закон, см. cFixed) — для тестов и разбора. */
    internal fun contactIsFixed(c: Int): Boolean = cFixed[c] == KIND_FIXED || cFixed[c] == KIND_PUSHED
    /** Касание ли контакт [c] клеток одного организма (свой закон скорости, см. cFixed) — для тестов и разбора. */
    internal fun contactIsOwn(c: Int): Boolean = cFixed[c] == KIND_OWN || cFixed[c] == KIND_OWN_PUSHED
    fun contactI(c: Int): Int = cI[c]
    fun contactJ(c: Int): Int = cJ[c]

    internal var toVelocity = false
    internal var velH = 1.0f
    /** Перенесённые множители: при optionXpbdWarmStart или в старом режиме optionAblegacy. */
    private var lam = ContactLambdaCache()

    /** Пары, которые могут касаться в позе покоя, — запечены на тело. См. RestPairs. */
    internal var rest = RestPairs.EMPTY
    /**
     * Что сейчас с каждой записью rest: REST_NONE; REST_TOUCH — перекрыта в покое и из
     * контактов исключена (см. bonded); REST_SPACING — бывшие соседи, упор на расстоянии
     * покоя вместо суммы радиусов (см. CONTACT_REST_SPACING).
     */
    // internal — их читает выгрузка для карты (PairsExport, SubstepExport).
    internal var restState = ByteArray(0)
    /** Мест пар, под которые заведён [restState] (массив — с запасом ёмкости, см. appendRestPairs). */
    internal var restStateN = 0
    internal var restTouchN = 0
    internal var restSpacingN = 0
    /** Клетка в контактах на этой топологии. */
    private var onBound = BooleanArray(n)
    internal var vertCount = verts.size
    private var vertSlot = IntArray(n) { -1 }

    /**
     * Вершина ли контура частица [i] (устройство тика на карте, вариант Б: признак упоров посреди тика проверяется по задетым
     * частицам, а не проходом по всем вершинам — у миллиона это ~1 мс на остановку).
     */
    fun isContourVertex(i: Int): Boolean = i in vertSlot.indices && vertSlot[i] >= 0
    internal var adjEnd = IntArray(n) { adjStart[it + 1] }
    internal var bndEnd = IntArray(n)
    private var maxRadius = 0.0f
    /** Наибольший радиус касания нынешнего контура — запас разбиения на острова (TickScope.kt). */
    internal val maxContactRadiusNow: Float get() = maxRadius
    private var radiusMinimum = ContactRadiusMinimum(n)
    val minContactRadius: Float get() = radiusMinimum.value

    // Контакты получают только граница и свободные клетки. После разрыва новая
    // поверхность включается через updateSurface до следующего прохода решателя.

    /** Расстояние упора каждого контакта этого подшага. */
    internal var cRR = FloatArray(4096)

    private fun restStateOf(i: Int, j: Int): Int {
        val rp = rest
        for (s in rp.start[i] until rp.start[i + 1]) if (rp.other[s] == j) return restState[s].toInt()
        return REST_NONE
    }

    private fun contactDistance(i: Int, j: Int): Float = ramped(i, j, restContactDistance(i, j))

    private fun restContactDistance(i: Int, j: Int): Float {
        val rr = contactRadius[i] + contactRadius[j]
        if (!CONTACT_REST_SPACING || optionAblegacy || restSpacingN == 0) return rr
        val rp = rest
        for (s in rp.start[i] until rp.start[i + 1]) {
            if (rp.other[s] != j) continue
            if (restState[s].toInt() != REST_SPACING) return rr
            val d = rp.dist[s]
            return if (d < rr) d else rr
        }
        return rr
    }

    private fun pairContactDistance(p: Int, rr: Float): Float = ramped(nearA[p], nearB[p], pairRestDistance(p, rr))

    private fun pairRestDistance(p: Int, rr: Float): Float {
        if (!CONTACT_REST_SPACING || optionAblegacy || restSpacingN == 0) return rr
        var s = nearRestSlot[p]
        if (s == -2) {
            s = -1
            val i = nearA[p]; val j = nearB[p]; val rp = rest
            for (k in rp.start[i] until rp.start[i + 1]) {
                if (rp.other[k] == j) { s = k; break }
            }
            nearRestSlot[p] = s
        }
        if (s < 0 || restState[s].toInt() != REST_SPACING) return rr
        val d = rest.dist[s]
        return if (d < rr) d else rr
    }

    // --- жёсткие кластеры: масса, центр, момент инерции на подшаг ---
    internal var boneOf: IntArray? = null
    internal var boneM = FloatArray(0)
    internal var boneCx = FloatArray(0)
    internal var boneCy = FloatArray(0)
    internal var boneI = FloatArray(0)
    private var boneIds: Array<IntArray> = emptyArray()

    // --- буфер DDA ---
    private var ddaX = IntArray(DDA_MAX)
    private var ddaY = IntArray(DDA_MAX)

    /** Диагностика: сколько контактов и сколько раз CCD обрезал подшаг. */
    var lastContacts = 0
        private set
    var lastToiClamps = 0
        private set
    /**
     * Отладка стендов (standsCheck -Pdetail): заявка на смерть пары (i, j) на расстоянии d.
     * atStart — пара была глубоко уже в начале подшага (startDeep), иначе её застал решатель
     * контакта. Null — никто не слушает. Вызывается только на заявке, в горячий цикл не входит.
     */
    var dbgKillHook: ((i: Int, j: Int, d: Float, atStart: Boolean) -> Unit)? = null
    var dbgCcdTotal = 0L
    var dbgCcdWorst = 0.0f
    var dbgCcdI = -1
    var dbgCcdJ = -1
    var dbgCcdMoveA = 0.0f
    var dbgCcdMoveJ = 0.0f

    /**
     * Суммарный нормальный импульс контактов с последнего обнуления.
     *
     * Мера ДРЕБЕЗГА, и она работает только потому, что гравитации нет: покоящийся
     * контакт ничем не нагружен, поэтому любой ненулевой импульс в спокойной фазе —
     * это работа решателя против самого себя, а не удержание веса. Обнуляется
     * снаружи, копится сама. Одно сложение на контакт.
     */
    var impulseAccum = 0.0f

    /**
     * Сколько перекрывшихся пар НЕ попало в список контактов.
     *
     * Полный перебор, как и maxPenetration, — то есть истина, не зависящая от
     * широкой фазы. Отличает две совсем разные причины проникновения: если число
     * ноль, а проникновение есть, значит решатель не справился (мягкость, нехватка
     * подшагов, потолок поправки). Если число большое — пары до решателя вовсе не
     * дошли, и виновата широкая фаза или момент, в который её строят.
     */
    fun missedOverlaps(px: FloatArray, py: FloatArray): Int {
        val inList = LongArray(cN)
        for (c in 0 until cN) {
            val a = minOf(cI[c], cJ[c]).toLong(); val b = maxOf(cI[c], cJ[c]).toLong()
            inList[c] = a * 1000003L + b
        }
        inList.sort()
        var missed = 0
        for (a in 0 until vertCount) {
            val i = verts[a]
            for (b in a + 1 until vertCount) {
                val j = verts[b]
                if (bonded(i, j)) continue
                val dx = px[i] - px[j]; val dy = py[i] - py[j]
                val rr = contactDistance(i, j)
                if (dx * dx + dy * dy >= rr * rr) continue
                val k = minOf(i, j).toLong() * 1000003L + maxOf(i, j).toLong()
                if (java.util.Arrays.binarySearch(inList, k) < 0) missed++
            }
        }
        return missed
    }

    /**
     * Наибольшее проникновение среди НЕСВЯЗАННЫХ граничных пар, в долях порога контакта.
     * 0 — никто никого не касается, 1 — пара сошлась в точку. Прямая проверка того,
     * что контакты работают: в нормальной работе должно оставаться заметно меньше 1.
     */
    /** Радиус контакта клетки — для отрисовки настоящей геометрии, а не рисовального радиуса. */
    /** Участвует ли клетка в контактах вообще: только для диагностики. */
    fun inContactSet(i: Int): Boolean = onBound[i]

    fun contactRadiusOf(i: Int): Float = contactRadius[i]

    /**
     * КЛЕТКА УМЕРЛА ПОСРЕДИ ТИКА: вывести её из столкновений, НЕ перестраивая топологию.
     *
     * Полная пересборка стоит дороже всего остального разрыва вместе взятого, а смерть
     * приходит из контактов, то есть изнутри итерации решателя: до 64 раз за тик. Разрыв
     * ткани эту цену не платит — он гасит ребро на месте и перестраивается один раз в
     * конце тика (см. killEdgeNow). Смерть теперь работает так же: радиус обнуляется
     * здесь, список пар перестраивается следующим prepare, структура — в конце тика.
     */
    fun dropFromContacts(i: Int) { contactRadius[i] = 0.0f; radiusMinimum.update(i, 0.0f); markPending(i) }

    /** Нынешняя мягкость контакта — для стендов. См. optionContactOmegaPair. */
    val omegaPair: Float get() = optionContactOmegaPair
    val compliance: Float get() = optionContactCompliance

    fun restTouchingCount(): Int = restTouchN

    /** Разбор журнала игрока: расстояние упора пары (сумма радиусов или расстояние покоя). */
    fun contactDistanceOf(i: Int, j: Int): Float = contactDistance(i, j)

    /** Разбор журнала игрока: исключена ли пара из столкновений (связь или касание в покое). */
    fun isBonded(i: Int, j: Int): Boolean = bonded(i, j)

    /** Разбор журнала игрока: накопленный множитель пары; ноль, если пара не в контакте. */
    fun lambdaOf(i: Int, j: Int): Float {
        for (c in 0 until cN) if ((cI[c] == i && cJ[c] == j) || (cI[c] == j && cJ[c] == i)) return cLamTot[c]
        return lam.getOrDefault(pairKey(i, j), 0.0f)
    }

    /** Отладка одной пары: сколько контакт оттолкнул и сколько ПРИТЯНУЛ, в смещении. */
    var dbgPair = -1L
    var dbgPairPush = 0.0f
    var dbgPairPull = 0.0f
    var dbgPairLam = 0.0f
    fun pairKeyOf(i: Int, j: Int): Long = pairKey(i, j)

    /**
     * Какие пары перекрыты в позе покоя на ЭТОЙ топологии. Зовётся при каждой сборке.
     *
     * Условие прежнее: обе клетки в контактах, в позе покоя ближе суммы их нынешних
     * контактных радиусов и не связаны сейчас. Бывшие соседи сталкиваются с упором на
     * расстоянии покоя, остальные из контактов исключаются — см. bonded.
     *
     * ПЕРЕБОР ЗАПЕЧЁННЫХ КАНДИДАТОВ, А НЕ СЕТКИ. Раньше клетки контура раскладывались по
     * хеш-сетке позы покоя, а пары складывались в HashSet и HashMap — и так на каждой
     * пересборке после разрыва, то есть десятки раз за тик на ударе. Кандидаты — все пары,
     * которые могут перекрыться при каком-нибудь контуре, — от разрывов не зависят и
     * считаются один раз, см. bakeRestPairs.
     */
    /**
     * СОСТОЯНИЕ ПАР ПОКОЯ ПЕРЕСЧИТЫВАЕТСЯ ТОЛЬКО У ЗАДЕТЫХ КЛЕТОК.
     *
     * Состояние пары (i, j) зависит ровно от трёх вещей: радиусов обеих клеток, того,
     * на контуре ли j, и того, связаны ли i с j. Значит поменяться оно может только у
     * клетки, у которой изменилось хоть что-то из этого. Пересборка гасит одно-два ребра,
     * то есть задетых клеток единицы, а проход шёл по всем — на тяжёлом прогоне это
     * 5–7 мс из сорока, больше любого другого куска пересборки.
     *
     * Задетых находим сравнением с прошлым состоянием: радиус, признак контура и СТЕПЕНЬ
     * смежности. Степени довольно, потому что пересборка только УДАЛЯЕТ связи — при
     * удалении степень обязана измениться, а список соседей при той же степени остаться
     * прежним не может.
     */
    private var prevRadius = FloatArray(n)
    private var prevBound = BooleanArray(n)
    private var prevDeg = IntArray(n)
    private var restValid = false
    private var dirtyBuf = IntArray(64)
    /** Разбор: сколько клеток пришлось пересчитать в парах покоя за прогон. */
    var restDirtyTotal = 0L
    var restFullRebuilds = 0L

    private fun applyRestPairs(rp: RestPairs) {
        val sameRp = rest === rp && restStateN == rp.total
        rest = rp
        // Другая таблица пар покоя — сохранённые слоты пар недействительны: список пар заново.
        if (!sameRp) { bpValid = false; bpEpoch++ }
        if (restStateN != rp.total) { restState = ByteArray(rp.total); restStateN = rp.total; restValid = false }
        var maxR = 0.0f
        for (vi in 0 until vertCount) { val v = verts[vi]; if (contactRadius[v] > maxR) maxR = contactRadius[v] }

        // Список задетых клеток: у кого изменился радиус, признак контура или степень.
        var dirtyN = 0
        var tooMany = false
        if (restValid && sameRp) {
            for (i in 0 until n) {
                val d = adjEnd[i] - adjStart[i]
                if (contactRadius[i] == prevRadius[i] && onBound[i] == prevBound[i] && d == prevDeg[i]) continue
                if (dirtyN == dirtyBuf.size) {
                    if (dirtyBuf.size >= n / 4) { tooMany = true; break }
                    dirtyBuf = dirtyBuf.copyOf(dirtyBuf.size * 2)
                }
                dirtyBuf[dirtyN++] = i
            }
        }
        val local = restValid && sameRp && !tooMany && !optionRestFull
        if (!local) {
            restState.fill(0)
            restTouchN = 0; restSpacingN = 0
            restFullRebuilds++
        } else {
            restDirtyTotal += dirtyN.toLong()
            // Гасим прежнее состояние только у задетых пар: и сама пара, и её зеркало.
            for (k in 0 until dirtyN) {
                val i = dirtyBuf[k]
                for (sIdx in rp.start[i] until rp.start[i + 1]) {
                    val st = restState[sIdx].toInt()
                    if (st == REST_NONE) continue
                    if (st == REST_SPACING) restSpacingN-- else restTouchN--
                    restState[sIdx] = 0; restState[rp.mirror[sIdx]] = 0
                }
            }
        }
        for (i in 0 until n) { prevRadius[i] = contactRadius[i]; prevBound[i] = onBound[i]; prevDeg[i] = adjEnd[i] - adjStart[i] }
        restValid = true
        if (maxR <= 0.0f) return
        val scan: IntArray = if (local) dirtyBuf else verts
        val scanN = if (local) dirtyN else vertCount
        for (kk in 0 until scanN) {
            val i = scan[kk]
            if (!onBound[i]) continue
            for (s in rp.start[i] until rp.start[i + 1]) {
                val j = rp.other[s]
                // При локальном пересчёте пара берётся С ОБЕИХ сторон: задета может быть
                // как раз клетка с большим номером, а пара хранится у обеих.
                if (!local && j <= i) continue
                if (!onBound[j]) continue
                val rr = contactRadius[i] + contactRadius[j]
                if (rp.d2[s] >= rr * rr) continue
                var linked = false
                for (k in adjStart[i] until adjEnd[i]) if (adj[k] == j) { linked = true; break }
                if (linked) continue
                // ПАРА, КОТОРАЯ КОГДА-ЛИБО БЫЛА СВЯЗАНА, ОСВОБОЖДЕНИЯ НЕ ПОЛУЧАЕТ.
                // Кандидаты считаются по ИСХОДНОЙ позе покоя, где связь ещё цела. После
                // разрыва такая пара перестаёт быть «связанной», в позе покоя стоит
                // вплотную — и попадала в исключения, то есть столкновения выключались
                // ровно на свежем изломе. Замер: 704 из 751 порванной пары (94%).
                val st = if (rp.ever[s]) REST_SPACING else REST_TOUCH
                if (restState[s].toInt() == st) continue      // уже стоит — не считать дважды
                restState[s] = st.toByte(); restState[rp.mirror[s]] = st.toByte()
                if (st == REST_SPACING) restSpacingN++ else restTouchN++
            }
        }
    }

    /**
     * ПЕРЕСОБРАТЬ ПОД НОВУЮ ТОПОЛОГИЮ НА МЕСТЕ, не заводя объект заново.
     *
     * После разрыва меняются связи и контур, а всё остальное — массивы на клетку, буферы
     * контактов, сетка — остаётся. Новый объект на каждой пересборке заводил их заново,
     * вместе с сеткой широкой фазы, и это было заметной долей цены разрыва. Результат тот же, что у нового объекта: всё, что
     * переживает подшаг, живёт на метках прохода (stamp, pass) и к старой топологии не
     * привязано, а счётчики разбора обнуляются здесь, как обнулялись у нового.
     */
    fun reconfigure(
        conA: IntArray, conB: IntArray, conCount: Int,
        boundA: IntArray, boundB: IntArray, boundCount: Int,
        /** Внутренняя вершина каждого граничного ребра, -1 у голого. См. findPierce. */
        boundOpp: IntArray,
        restX: FloatArray, restY: FloatArray,
        /** Клетки без единой связи в ПОЛНОМ графе связей. */
        isolated: BooleanArray?,
        /** Умершие клетки в контактах не участвуют вовсе. См. cellDead в демо. */
        dead: BooleanArray?,
        /** Запечённые кандидаты касания в покое. Null — запечь по нынешним радиусам, см. build. */
        restPairs: RestPairs?,
        /** Пары, связанные на ЦЕЛОМ теле. Нужны, только если restPairs не передан. */
        everLinked: LinkedPairs?,
        /**
         * Смежность и контур клеток сразу заменит поверхность (attachSurface после вызова), и её массивы живут дальше
         * (уплотнение на месте, LocalSurface.compactInPlace, 30.11.2026): сюда ничего не пишется, иначе затёрлась бы
         * поверхность, с которой касания делят массивы. Смежность по связям, которая нужна внутри вызова (одинокая
         * клетка, пары покоя: «связаны ли» и prevDeg), строится, как прежде, но в свой черновик [cfgAdj]; строки контура
         * здесь никто не читает — их не строим. Итог тот же (отпечаток стенда событий; без черновика «связаны ли» читало
         * чужие строки, и биты расходились).
         */
        fromSurface: Boolean = false,
    ) {
        var tCfg = System.nanoTime()
        fun cfgLap(k: Int) { val now = System.nanoTime(); cfgNs[k] += now - tCfg; tCfg = now }
        adjStart = IntArray(n + 1)
        adjEnd = IntArray(n)
        if (!fromSurface) { bndStart = IntArray(n + 1); bndEnd = IntArray(n) }
        val deg = cfgDeg
        java.util.Arrays.fill(deg, 0)
        for (c in 0 until conCount) { deg[conA[c]]++; deg[conB[c]]++ }
        adjStart[0] = 0
        for (i in 0 until n) adjStart[i + 1] = adjStart[i] + deg[i]
        if (fromSurface) {
            if (cfgAdj.size < adjStart[n]) cfgAdj = IntArray(grownCapacity(cfgAdj.size, adjStart[n]))
            adj = cfgAdj
        } else if (adj.size < adjStart[n]) adj = IntArray(adjStart[n] * 2)
        System.arraycopy(adjStart, 0, deg, 0, n)
        for (c in 0 until conCount) {
            adj[deg[conA[c]]++] = conB[c]
            adj[deg[conB[c]]++] = conA[c]
        }

        for (i in 0 until n) adjEnd[i] = adjStart[i + 1]

        cfgLap(0)
        java.util.Arrays.fill(onBound, false)
        for (e in 0 until boundCount) { onBound[boundA[e]] = true; onBound[boundB[e]] = true }
        // Одиночные клетки тоже участвуют в контактах, хотя ни на каком контуре
        // не лежат: связей у них нет вовсе, поэтому граничным ребром их не поймать.
        //
        // Признак приходит СНАРУЖИ и не выводится из смежности выше. Смежность
        // построена по conA/conB, а там намеренно НЕТ внутрикостных связей, и
        // «степень ноль» пометила бы всю внутренность костей — они полезли бы в
        // контакты со своим же телом. На этом уже спотыкались, когда по conA/conB
        // считали связные компоненты и получили 126 организмов вместо двух.
        if (isolated != null) for (i in 0 until n) if (isolated[i]) onBound[i] = true
        if (dead != null) for (i in 0 until n) if (dead[i]) onBound[i] = false
        var nv = 0
        for (i in 0 until n) if (onBound[i]) nv++
        if (verts.size < n) verts = IntArray(n)
        vertCount = nv
        vertSlot.fill(-1)
        run { var k = 0; for (i in 0 until n) if (onBound[i]) { vertSlot[i] = k; verts[k++] = i } }

        // Радиус контакта — половина самого длинного граничного ребра клетки,
        // с запасом. См. contactRadius: круги соседей по контуру обязаны
        // перекрываться, иначе в мембране остаётся щель.
        // Граничные рёбра каждой клетки — для поиска пробоя, см. findPierce. Из поверхности — её же (fromSurface).
        if (!fromSurface) {
            if (bndStart.size != n + 1) bndStart = IntArray(n + 1)
            java.util.Arrays.fill(bndStart, 0)
            for (e in 0 until boundCount) { bndStart[boundA[e]]++; bndStart[boundB[e]]++ }
            var acc = 0
            for (i in 0 until n) { val d = bndStart[i]; bndStart[i] = acc; acc += d }
            bndStart[n] = acc
            if (bndOther.size < acc) bndOther = IntArray(acc)
            if (bndOpp.size < acc) bndOpp = IntArray(acc)
            val fill = IntArray(n + 1)
            System.arraycopy(bndStart, 0, fill, 0, n + 1)
            for (e in 0 until boundCount) {
                bndOpp[fill[boundA[e]]] = boundOpp[e]
                bndOther[fill[boundA[e]]++] = boundB[e]
                bndOpp[fill[boundB[e]]] = boundOpp[e]
                bndOther[fill[boundB[e]]++] = boundA[e]
            }
            for (i in 0 until n) bndEnd[i] = bndStart[i + 1]
        }
        cfgLap(1)
        java.util.Arrays.fill(contactRadius, 0.0f)
        for (e in 0 until boundCount) {
            val a = boundA[e]; val b = boundB[e]
            val dx = (restX[a] - restX[b]).toFloat()
            val dy = (restY[a] - restY[b]).toFloat()
            val half = 0.5f * kotlin.math.sqrt(dx * dx + dy * dy) * optionContactSeal
            if (half > contactRadius[a]) contactRadius[a] = half
            if (half > contactRadius[b]) contactRadius[b] = half
        }
        // НУЛЕВОЙ РАДИУС ПОЛОЖЕН ТОЛЬКО УКРЫТОЙ КЛЕТКЕ.
        //
        // Ноль означает «клетка со всех сторон закрыта живой тканью»: пройти к ней можно
        // только сквозь контур, поэтому собственный контакт ей не нужен. Ради этого
        // внутренние клетки из столкновений и исключены — их большинство, и на них
        // держится вся скорость контактов.
        //
        // НО РОВНО ТО ЖЕ СОСТОЯНИЕ — ни одного граничного ребра — возникает у клетки,
        // которая ПОТЕРЯЛА все связи: разрушение оторвало её от тела. Граничных рёбер у
        // неё больше нет, радиус остаётся нулевым, и клетка превращается в призрак,
        // который летит сквозь любую ткань и любую стенку, потому что для контактов её
        // не существует. Именно так помеченный игроком кусок прошёл сквозь неподвижные
        // частицы бассейна (журнал marked-log.txt, клетки #340..#342: «связей живых 0 из
        // 0, контактный радиус 0.000»).
        //
        // Укрывает клетку ЖИВАЯ СВЯЗЬ, поэтому проверка идёт по графу живых связей: в
        // reconfigure приходят только живые, списки сжимаются на разрыве.
        //
        // Радиус отломанной клетке даётся тот же, что свободной частице: она ею и стала.
        for (i in 0 until n) {
            if (contactRadius[i] > 0.0f) continue
            val lone = adjEnd[i] == adjStart[i]
            if (lone || (isolated != null && isolated[i])) contactRadius[i] = radius[i] * contactScale
        }
        // У МЁРТВОЙ КЛЕТКИ КОНТАКТА НЕТ, И ЭТО НЕ ДЕЛАЕТ ЕЁ ПРИЗРАКОМ: хозяин её
        // замораживает (invMass = 0, см. applyKills). Невидимая мёртвая клетка, которая
        // продолжала бы толкаться, была бы хуже, чем ничего: игрок видел бы, как ткань
        // отлетает от пустого места.
        if (dead != null) for (i in 0 until n) if (dead[i]) contactRadius[i] = 0.0f

        // Сторона ячейки — наибольший диаметр контакта ПЛЮС ЗАПАС. Меньше диаметра
        // нельзя: пара из соседних ячеек тогда могла бы не попасть в перебор 3x3.
        // Запас — чтобы список пар жил дольше одного подшага, см. bpMargin.
        var maxR = 0.0f
        for (vi in 0 until vertCount) { val v = verts[vi]; if (contactRadius[v] > maxR) maxR = contactRadius[v] }
        // Отрицательный запас — только увеличить ячейку, список всё равно строить каждый
        // подшаг. Нужно, чтобы отделить влияние РАЗМЕРА ЯЧЕЙКИ от влияния того, что
        // список живёт дольше подшага: иначе не понять, из-за чего поменялась сцена.
        maxRadius = maxR
        radiusMinimum.reset(contactRadius)
        bpMargin = kotlin.math.abs(optionBpMargin) * maxR
        cellSize = maxOf(2.0f * maxR + bpMargin, 1e-6f)
        bpValid = false; staticValid = false; bpEpoch++
        clearPending()

        // Как у нового объекта: списков этого подшага нет, счётчики разбора с нуля.
        cN = 0; pairN = 0; attractN = 0; pierceN = 0
        damage.clear()
        startDeep.clear()
        lastContacts = 0; lastToiClamps = 0; impulseAccum = 0.0f
        dbgCcdTotal = 0L; dbgCcdWorst = 0.0f; dbgCcdI = -1; dbgCcdJ = -1; dbgCcdMoveA = 0.0f; dbgCcdMoveJ = 0.0f
        dbgPair = -1L; dbgPairPush = 0.0f; dbgPairPull = 0.0f; dbgPairLam = 0.0f

        cfgLap(2)
        applyRestPairs(restPairs ?: bakeRestPairs(n, contactRadius, restX, restY,
            everLinked ?: linkedPairs(conA, conB, conCount)))
        cfgLap(3)
    }

    /**
     * МИР ДОПИСАЛ ТЕЛО: частиц теперь [newN]. Массивы на частицу растут с копированием
     * прежнего; новые частицы пока вне контура — их подключит updateSurface по новой
     * поверхности, она же пометит их для широкой фазы (markPending): прежние вершины
     * остаются у своих привязок (до 29.11.2026 сетка пересобиралась целиком — S24 100k:
     * +46 мс к шагу после нового тела). Помощники параллельных частей остаются (см. ниже).
     */
    internal fun grow(newN: Int, radius: FloatArray) {
        val old = n
        n = newN
        this.radius = radius
        // ЗАПАС ЁМКОСТИ (Capacity.kt, 29.11.2026). Прежде здесь каждый массив по частице копировался точно под новый
        // размер, а сетки касаний, дерево наименьшего радиуса, списки кандидатов повреждений и пометки поиска пар у
        // воркеров заводились заново — проход по миру на каждое новое тело (20 из 88 мс вызова на S24 при 100k).
        // Теперь массивы растут в полтора раза и изредка, места новых частиц — значения по умолчанию, как у копии.
        // Остальное переиспользуется: сетки очищает ближайшая полная перестройка (bpValid = false ниже), список пар
        // потом упорядочивается канонически; кандидаты повреждений между тиками пусты (grow их чистит); дерево
        // радиуса уже держит радиусы прежних частиц, у новых он 0; пометки поиска сравниваются с растущим счётчиком.
        val cap = grownCapacity(contactRadius.size, newN)
        contactRadius = contactRadius.atLeast(cap)
        bpX = bpX.atLeast(cap); bpY = bpY.atLeast(cap); bpSweep = bpSweep.atLeast(cap)
        mark = mark.atLeast(cap)
        toi = toi.atLeast(cap); ccdParent = ccdParent.atLeast(cap)
        islM = islM.atLeast(cap); islX = islX.atLeast(cap); islY = islY.atLeast(cap)
        frcX = frcX.atLeast(cap); frcY = frcY.atLeast(cap); frcW = frcW.atLeast(cap)
        frcS = frcS.atLeast(cap); frcZ = frcZ.atLeast(cap)
        frcStamp = frcStamp.atLeast(cap)
        onBound = onBound.atLeast(cap)
        vertSlot = vertSlot.atLeast(cap)
        verts = verts.atLeast(cap)
        prevRadius = prevRadius.atLeast(cap); prevBound = prevBound.atLeast(cap); prevDeg = prevDeg.atLeast(cap)
        cfgDeg = cfgDeg.atLeast(cap + 1)
        movedMark = movedMark.atLeast(cap)
        pendingMark = pendingMark.atLeast(cap); isMover = isMover.atLeast(cap)
        if (inStatic.size != 0) inStatic = inStatic.atLeast(cap)
        staticGrid.growFeet(newN)
        for (a in arrayOf(contactRadius, bpX, bpY, bpSweep, toi, islM, islX, islY, frcX, frcY, frcW, frcS, prevRadius))
            java.util.Arrays.fill(a, old, newN, 0.0f)
        for (a in arrayOf(mark, ccdParent, frcZ, prevDeg, movedMark)) java.util.Arrays.fill(a, old, newN, 0)
        java.util.Arrays.fill(frcStamp, old, newN, -1); java.util.Arrays.fill(vertSlot, old, newN, -1)
        java.util.Arrays.fill(onBound, old, newN, false); java.util.Arrays.fill(prevBound, old, newN, false)
        damage.grow(newN); startDeep.grow(newN)
        radiusMinimum.grow(newN, contactRadius)
        for (g in shards) g.growFeet(newN)
        parallelCandidates?.growMarks(newN)
        // Помощники параллельных частей (пары, CCD, сборка, уехавшие, перекладка, кости) остаются (01.12.2026): у них нет
        // ничего по числу частиц — разбиение по числу воркеров и списки, растущие по ходу, всё пересчитывается в каждом
        // прогоне. Прежде их заводили заново на каждое новое тело (ПК 130k: ~4 МБ в шаге после).
        bpEpoch++
    }

    /**
     * МИР УПЛОТНЁН ИЛИ ЗАГРУЖЕН ИЗ СНИМКА: частиц теперь [newN]. Массивы на частицу заводятся
     * заново: всё, что в них живёт дольше подшага (радиусы, контур, вершины, пары покоя),
     * следом выставит reconfigure + attachSurface — тот же путь, что при загрузке. Объект
     * остаётся прежним, вместе с настройками, которые выставил клиент.
     */
    internal fun resize(newN: Int, radius: FloatArray) {
        n = newN
        this.radius = radius
        // Массивы — с прежней ёмкостью (Capacity.kt, 29.11.2026): иначе первое новое тело после уплотнения копировало бы
        // их все заново (grow). Содержимое — с нуля, как прежде; живая длина — n.
        //
        // ТЕ ЖЕ ОБЪЕКТЫ (30.11.2026, «без пересборок мира»): массив этой ёмкости заполняется на месте значением нового
        // (нули, у меток −1), а не заводится заново; сетки — очисткой (её же делает каждая полная пересборка сетки), список
        // повреждений — пустым. На телефоне выделение двух десятков массивов на весь мир стоило дороже заполнения.
        val cap = maxOf(newN, contactRadius.size)
        contactRadius = contactRadius.refilled(cap)
        bpX = bpX.refilled(cap); bpY = bpY.refilled(cap); bpSweep = bpSweep.refilled(cap)
        mark = mark.refilled(cap)
        toi = toi.refilled(cap); ccdParent = ccdParent.refilled(cap)
        islM = islM.refilled(cap); islX = islX.refilled(cap); islY = islY.refilled(cap)
        frcX = frcX.refilled(cap); frcY = frcY.refilled(cap); frcW = frcW.refilled(cap)
        frcS = frcS.refilled(cap); frcZ = frcZ.refilled(cap)
        frcStamp = frcStamp.refilled(cap, -1)
        damage.grow(cap); startDeep.grow(cap)
        onBound = onBound.refilled(cap)
        vertSlot = vertSlot.refilled(cap, -1)
        verts = verts.refilled(cap)
        prevRadius = prevRadius.refilled(cap); prevBound = prevBound.refilled(cap); prevDeg = prevDeg.refilled(cap)
        cfgDeg = cfgDeg.refilled(cap + 1)
        movedMark = movedMark.refilled(cap)
        // Номера прежние больше не годны: пометки широкой фазы и списки — с нуля, сетки — пустые (полная пересборка ниже).
        pendingMark = pendingMark.refilled(cap); pendingN = 0; isMover = isMover.refilled(cap); moverCount = 0
        inStatic = BooleanArray(0); inStaticAny = false; staticCount = 0
        staticGrid = staticGrid.emptyFor(cap)
        radiusMinimum = ContactRadiusMinimum(newN)
        shards = Array(shards.size) { shards[it].emptyFor(cap) }
        parallelCandidates = null; parallelPairs = null; parallelCcd = null
        parallelBuild = null; parallelMoved = null; parallelReinsert = null; parallelBones = null
        // Тёплый старт (необязательный) — множители прошлых подшагов по парам: после
        // пересборки мир начинает без них, как после загрузки снимка.
        lam.clear()
        bpValid = false; staticValid = false; bpEpoch++
    }

    /**
     * Пары покоя нового тела ([add] — в номерах тела, первая частица [n0]) дописываются к
     * прежним. Состояния новых пар пусты: их выставит updateSurface вместе с контуром.
     */
    internal fun appendRestPairs(add: RestPairs, n0: Int) {
        // ЗАПАС ЁМКОСТИ (Capacity.kt, 29.11.2026): прежде все пары мира и их состояния копировались точно под новый
        // размер на каждом новом теле. Теперь массивы растут в полтора раза и изредка; пишутся только строки и пары
        // нового тела. Прежний объект пар больше никто не держит (BodyState.restPairs берёт новый сразу после вызова).
        val rp = rest
        val m0 = rp.total
        val addN = add.n
        val start = rp.start.atLeast(grownCapacity(rp.start.size, n0 + addN + 1))
        for (i in rp.n + 1..n0) start[i] = m0
        for (i in 1..addN) start[n0 + i] = m0 + add.start[i]
        val total = m0 + add.total
        val cap = grownCapacity(rp.other.size, total)
        val other = rp.other.atLeast(cap); val mirror = rp.mirror.atLeast(cap)
        val d2 = rp.d2.atLeast(cap); val dist = rp.dist.atLeast(cap); val ever = rp.ever.atLeast(cap)
        for (s in 0 until add.total) {
            other[m0 + s] = add.other[s] + n0; mirror[m0 + s] = add.mirror[s] + m0
            d2[m0 + s] = add.d2[s]; dist[m0 + s] = add.dist[s]; ever[m0 + s] = add.ever[s]
        }
        rest = RestPairs(start, other, mirror, d2, dist, ever, n0 + addN, total)
        // Состояния прежних пар — как были, новых — пусты (как у копии прежде).
        restState = restState.atLeast(grownCapacity(restState.size, total))
        java.util.Arrays.fill(restState, restStateN, total, 0)
        restStateN = total
    }

    /** Нынешние пары покоя мира — после дописывания тела их держит и состояние решателя. */
    internal val restPairs: RestPairs get() = rest

    /** Подключение происходит только при загрузке/сбросе; строки имеют неизменную ёмкость. */
    fun attachSurface(surface: LocalSurface) {
        adjStart = surface.start; adj = surface.adj; adjEnd = surface.adjEnd
        bndStart = surface.start; bndOther = surface.boundary
        bndOpp = surface.opposite; bndEnd = surface.boundaryEnd
    }

    /** Обновить контактную геометрию только у затронутых клеток, не сбрасывая множители. */
    fun updateSurface(surface: LocalSurface, changed: IntArray, count: Int) {
        for (k in 0 until count) {
            val v = changed[k]
            val nc = noContact
            val active = surface.active[v] && !(nc != null && v < nc.size && nc[v])
            if (active != onBound[v]) {
                if (active) { vertSlot[v] = vertCount; verts[vertCount++] = v }
                else {
                    val slot = vertSlot[v]; val last = verts[--vertCount]
                    verts[slot] = last; vertSlot[last] = slot; vertSlot[v] = -1
                }
                onBound[v] = active
            }
            contactRadius[v] = surface.radius[v]
            radiusMinimum.update(v, contactRadius[v])
            maxRadius = maxOf(maxRadius, contactRadius[v])
            // reconfigure при сбросе сравнивает с последней, а не исходной поверхностью.
            prevRadius[v] = contactRadius[v]; prevBound[v] = onBound[v]
            prevDeg[v] = adjEnd[v] - adjStart[v]
        }
        // Размер ячейки не уменьшаем при разрыве; увеличение требуется только при
        // открытии более длинного ребра.
        bpMargin = kotlin.math.abs(optionBpMargin) * maxRadius
        val oldCell = cellSize
        cellSize = maxOf(2.0f * maxRadius + bpMargin, 1e-6f)
        bpEpoch++
        // ТОЛЬКО ЗАДЕТЫЕ ВЕРШИНЫ (новый закон 29.11.2026, см. pending): прежде любое обновление контура сбрасывало список
        // кандидатов мира целиком, а с 04.11 — ещё и неподвижную сетку, если задета она (террейн: 27 мс тика из 45).
        // Теперь вершины изменённого контура перекладываются одни — и в подвижной сетке, и в неподвижной. Другой шаг
        // ячейки — другие сетки: тогда полная пересборка.
        if (cellSize != oldCell) { bpValid = false; staticValid = false; clearPending() }
        else for (k in 0 until count) markPending(changed[k])
        val rp = rest
        for (k in 0 until count) {
            val v = changed[k]
            for (s in rp.start[v] until rp.start[v + 1]) {
                val old = restState[s].toInt()
                if (old == REST_NONE) continue
                if (old == REST_SPACING) restSpacingN-- else restTouchN--
                restState[s] = 0; restState[rp.mirror[s]] = 0
            }
        }
        for (k in 0 until count) {
            val v = changed[k]
            if (!onBound[v]) continue
            for (s in rp.start[v] until rp.start[v + 1]) {
                val j = rp.other[s]
                if (!onBound[j]) continue
                val rr = contactRadius[v] + contactRadius[j]
                if (rp.d2[s] >= rr * rr) continue
                var linked = false
                for (a in adjStart[v] until adjEnd[v]) if (adj[a] == j) { linked = true; break }
                if (linked || restState[s].toInt() != REST_NONE) continue
                val state = if (rp.ever[s]) REST_SPACING else REST_TOUCH
                restState[s] = state.toByte(); restState[rp.mirror[s]] = state.toByte()
                if (state == REST_SPACING) restSpacingN++ else restTouchN++
            }
        }
        restDirtyTotal += count
    }

    /** Разбор: смежность, контур, радиусы, пары покоя — наносекунды за прогон. */
    val cfgNs = LongArray(4)

    private var cfgDeg = IntArray(n + 1)
    /** Черновик смежности по связям для reconfigure(fromSurface): пишется до чтения, живёт между уплотнениями (30.11.2026). */
    private var cfgAdj = IntArray(0)

    /** Разбор: пара последнего maxPenetration. */
    var worstI = -1
    var worstJ = -1

    fun maxPenetration(px: FloatArray, py: FloatArray): Float {
        worstI = -1; worstJ = -1
        var worst = 0.0f
        for (a in 0 until vertCount) {
            val i = verts[a]
            for (b in a + 1 until vertCount) {
                val j = verts[b]
                if (bonded(i, j)) continue
                val dx = px[i] - px[j]; val dy = py[i] - py[j]
                val rr = contactDistance(i, j)
                val d2 = dx * dx + dy * dy
                if (d2 >= rr * rr) continue
                val pen = 1.0f - sqrt(d2) / rr
                if (pen > worst) { worst = pen; worstI = i; worstJ = j }
            }
        }
        return worst
    }

    private fun key(ix: Int, iy: Int): Long =
        ((ix + BIAS).toLong() shl 32) or ((iy + BIAS).toLong() and 0xFFFFFFFFL)

    /**
     * Растеризация отрезка в ячейки. Возвращает число ячеек, координаты в ddaX/ddaY.
     * Это и есть защита от туннелирования — обходятся ВСЕ ячейки пути, а не концы.
     */
    private fun dda(x0: Float, y0: Float, x1: Float, y1: Float): Int = ddaInto(x0, y0, x1, y1, ddaX, ddaY)

    /** dda в буферы вызывающего: у каждого воркера свои (ParallelCandidates). */
    internal fun ddaInto(x0: Float, y0: Float, x1: Float, y1: Float, ddaX: IntArray, ddaY: IntArray): Int {
        var ix = floor(x0 / cellSize).toInt()
        var iy = floor(y0 / cellSize).toInt()
        val ex = floor(x1 / cellSize).toInt()
        val ey = floor(y1 / cellSize).toInt()
        val dx = x1 - x0
        val dy = y1 - y0
        val stepX = if (dx > 0) 1 else if (dx < 0) -1 else 0
        val stepY = if (dy > 0) 1 else if (dy < 0) -1 else 0
        val adx = abs(dx); val ady = abs(dy)
        val tDX = if (adx > 1e-12f) cellSize / adx else Float.MAX_VALUE
        val tDY = if (ady > 1e-12f) cellSize / ady else Float.MAX_VALUE
        var tMX = if (adx > 1e-12f)
            (if (dx > 0) (ix + 1) * cellSize - x0 else x0 - ix * cellSize) / adx else Float.MAX_VALUE
        var tMY = if (ady > 1e-12f)
            (if (dy > 0) (iy + 1) * cellSize - y0 else y0 - iy * cellSize) / ady else Float.MAX_VALUE
        var c = 0
        ddaX[c] = ix; ddaY[c] = iy; c++
        while ((ix != ex || iy != ey) && c < DDA_MAX) {
            if (tMX < tMY) { tMX += tDX; ix += stepX } else { tMY += tDY; iy += stepY }
            ddaX[c] = ix; ddaY[c] = iy; c++
        }
        return c
    }

    /** Связаны ли клетки напрямую. Линейный поиск: степень вершины не больше восьми. */
    /**
     * Пара НЕ сталкивается: либо связана, либо перекрыта уже в позе покоя.
     *
     * Про связанные было с самого начала: соседи по решётке стоят ближе суммы
     * радиусов и были бы в вечном контакте.
     *
     * Про ПОКОЙ пришлось добавить после кирпича — тела целиком из кости. Радиус
     * контакта берётся по самому длинному граничному ребру клетки, иначе мембрану
     * не сшить; но тот же радиус накрывает и другие, более близкие соседства той
     * же клетки, если они не связаны. На теле с мягкой тканью запас был 1.62x и
     * всё сходилось, на кирпиче окна нет вовсе: в покое насчитывалось 134
     * постоянных контакта глубиной 0.0585.
     *
     * Постоянный контакт сам по себе не двигал бы тело — он симметричен. Но
     * позиционный решатель обходит контакты по Гауссу-Зейделю, порядок обхода
     * несимметричен, и за подшаг накапливается момент. Кирпич от этого крутился
     * со скоростью 0.066 рад/с из полного покоя, а с выключенными контактами
     * стоял идеально — по этому расхождению причина и нашлась.
     *
     * Пары, перекрытые в покое, — это ТКАНЬ, а не столкновение, и сталкивать их
     * не нужно: они и должны оставаться рядом. Считаются один раз при сборке.
     *
     * ПРИ ПЕРЕНОСЕ: тело растёт, и набор таких пар меняется вместе с топологией.
     * Пересчитывать вместе с contactRadius.
     */
    private fun bonded(i: Int, j: Int): Boolean {
        for (k in adjStart[i] until adjEnd[i]) if (adj[k] == j) return true
        val g = group
        if (g != null && i < g.size && j < g.size && g[i] != 0 && g[i] == g[j]) return true
        return restTouchN > 0 && restStateOf(i, j) == REST_TOUCH
    }

    private fun pairKey(i: Int, j: Int): Long =
        (if (i < j) i else j).toLong() * 1000003L + (if (i < j) j else i).toLong()

    /**
     * Подвижные вершины контура: invMass > 0, по возрастанию номера. Неподвижная (спящая,
     * мёртвая) от привязки уехать не может, проверять её незачем. Список строится заново
     * при полной перестройке; засыпание, пробуждение, гибель и смена контура правят его
     * поштучно (applyPending).
     */
    internal var movers = IntArray(0)
    internal var moverCount = 0
    /** Ближние — это весь список пар (у мира всегда; у острова свой список, IslandBroadphase). Нужно выгрузке для карты. */
    internal val nearIsPairs: Boolean get() = nearA === pairA && nearN == pairN
    /**
     * Поиск пробоя идёт (условия prepare и findPierce: CT_PIERCE, рёбра контура на каждую клетку, организмы). Начала строк
     * контура — с запасом ёмкости (29.11, ветка float-physics): «на каждую клетку» — не меньше n + 1, как у findPierce.
     */
    internal val pierceSearchOn: Boolean get() = optionPierceTear && bndStart.size >= n + 1 && organismOf != null

    /** Вершины, которые перекладываются в этом подшаге, и пометка «перекладывается». */
    internal var moved = IntArray(0); private set
    internal var movedCount = 0; private set
    private var movedMark = IntArray(n)
    private var movedStamp = 0

    /**
     * Подвижные вершины по своим привязкам: см. AnchoredContactGrid. С воркерами сетка
     * разложена на части по ячейкам (shardOf), и каждую часть перекладывает свой воркер
     * (ParallelReinsert). На результат раскладка не влияет: поиск соседей помечает
     * уже увиденных и сортирует пары вершины, порядок записей в ячейке ему безразличен.
     */
    private var shards = arrayOf(AnchoredContactGrid(n))

    internal val shardCount: Int get() = shards.size
    internal fun shard(s: Int): AnchoredContactGrid = shards[s]

    internal fun shardOf(cell: Long): Int =
        if (shards.size == 1) 0 else (((cell * -0x61c8864680b583ebL) ushr 33).toInt()) % shards.size

    /** Разложить записи по [count] частям; набор записей и привязки прежние. */
    private fun reshard(count: Int) {
        var live = 0
        for (g in shards) live += g.live
        val vs = IntArray(live); val ks = LongArray(live)
        var c = 0
        for (g in shards) {
            val tmpV = IntArray(g.live); val tmpK = LongArray(g.live)
            val m = g.liveEntries(tmpV, tmpK)
            System.arraycopy(tmpV, 0, vs, c, m); System.arraycopy(tmpK, 0, ks, c, m); c += m
        }
        shards = Array(count) { AnchoredContactGrid(n) }
        for (k in 0 until c) shards[shardOf(ks[k])].insert(vs[k], ks[k])
    }

    /** Разбор: сколько вершин переложено за прогон (без полных перестроек). */
    var bpMoved = 0L

    /**
     * Новые пары подшага и уцелевшие старые: ключ (меньший номер, больший номер).
     * Новые разделены: у пар из newKeys перекладываемая вершина меньшая, они идут по
     * возрастанию вершин сами и сортируются только внутри вершины; остальные (lowKeys)
     * сортируются целиком. Полная сортировка всех новых стоила 10 мс за тик на 100k.
     */
    private var keys = PairKeyBuffer()
    private var newKeys = keys.newKeys
    private var lowKeys = keys.lowKeys
    private var keptKeys = LongArray(256)
    /** Слот пары покоя уцелевшей пары (nearRestSlot): переезжает вместе с парой, искать заново не нужно. */
    private var keptSlot = IntArray(256)

    /** Воркеры параллельных частей подготовки; null — всё в вызывающем потоке. */
    var workers: PhysicsWorkers? = null
    private var parallelCandidates: ParallelCandidates? = null
    private var parallelPairs: ParallelPairs? = null
    private var parallelCcd: ParallelCcd? = null
    private var parallelBuild: ParallelBuild? = null
    private var parallelMoved: ParallelMoved? = null
    private var parallelReinsert: ParallelReinsert? = null
    private var parallelBones: ParallelBones? = null

    /** Порог перекладки: дальше половины запаса от привязки. */
    private fun movedLimit2(): Float { val lim = 0.5f * bpMargin; return lim * lim }

    /** Уехавшие из movers[from, to) в moved начиная с [at]; возвращает конец. */
    internal fun writeMoved(from: Int, to: Int, at: Int, px: FloatArray, py: FloatArray): Int {
        val lim2 = movedLimit2()
        var o = at
        for (a in from until to) {
            val v = movers[a]
            val dx = px[v] - bpX[v]; val dy = py[v] - bpY[v]
            if (dx * dx + dy * dy > lim2) moved[o++] = v
        }
        return o
    }

    internal fun countMoved(from: Int, to: Int, px: FloatArray, py: FloatArray): Int {
        val lim2 = movedLimit2()
        var c = 0
        for (a in from until to) {
            val v = movers[a]
            val dx = px[v] - bpX[v]; val dy = py[v] - bpY[v]
            if (dx * dx + dy * dy > lim2) c++
        }
        return c
    }
    // В младшем бите каждого ключа — признак ближней пары (reach): (ключ << 1) | ближняя.
    // Ключи различны, поэтому порядок по ним прежний, а признак переезжает вместе с парой
    // через сортировку и слияние. Номера частиц меньше 2^30, сдвиг не переполняет Long.

    /**
     * ЗАДЕТЫЕ СОБЫТИЕМ ВЕРШИНЫ (новый закон 29.11.2026, решение автора «всё локально»). Разрыв, гибель, рождение
     * клетки, новое тело, сон и пробуждение, смена группы касаний меняют у немногих вершин контур, радиус, подвижность
     * или то, связаны ли они (bonded). Прежде любое такое событие сбрасывало широкую фазу целиком (bpValid или
     * staticValid = false): все подвижные вершины мира перепривязывались и искали пары заново — на шаге после события
     * это была почти вся прибавка (S24 30k: +0.5…1.6 мс к шагу в 4.9, A21s: +6…9 мс, S24 100k: +2…4.6 мс, после нового
     * тела +46). Теперь событие только помечает вершину, а ближайшее обновление кандидатов (applyPending) вынимает её
     * из сеток, кладёт по нынешнему состоянию в подвижную, неподвижную или никуда, выбрасывает её пары и ищет их
     * заново: подвижная ищет сама, неподвижная — обратным поиском по подвижной сетке (queryStatic). Остальные вершины
     * остаются у своих привязок; полнота прежняя — у каждой подвижной привязка не дальше половины запаса. Состав
     * списка у дальних пар от этого другой, чем после полной пересборки, поэтому биты другие (закон), но касания,
     * откат CCD и пробой — те же пары: их ищут по расстоянию. Полная пересборка остаётся, где меняется сама сетка:
     * шаг ячейки, область тика (острова), загрузка и уплотнение. У копии касаний острова пометок нет (markPending):
     * остров, как и прежде, собирает широкую фазу с нуля, а запасы островов сбрасывает bpEpoch.
     */
    private var pending = IntArray(64)
    private var pendingN = 0
    private var pendingMark = BooleanArray(n)
    /** Вершина в списке подвижных (movers) и в подвижной сетке. У копии острова не ведётся. */
    private var isMover = BooleanArray(n)
    // Разбор помеченных за обновление: подвижные после события (по возрастанию — к перекладке), новые в списке
    // подвижных, неподвижные (обратный поиск пар) и все, чьи пары выбрасываются без поиска своими силами.
    private var pendMovers = IntArray(64); private var pendMoversN = 0
    private var pendAdded = IntArray(64); private var pendAddedN = 0
    private var pendStatic = IntArray(64); private var pendStaticN = 0
    private var pendOut = IntArray(64); private var pendOutN = 0
    private var scratchIds = IntArray(64)

    /** Вершина [v] задета событием: её место в широкой фазе — при ближайшем обновлении кандидатов. */
    internal fun markPending(v: Int) {
        // Копия касаний острова (IslandRun.kt) идёт на воркере, а массивы пометок общие с миром: у неё — с нуля, как прежде.
        if (islandVerts != null) { staticValid = false; return }
        if (!bpValid || !staticValid || pendingMark[v]) return   // полная пересборка возьмёт и её
        pendingMark[v] = true
        if (pendingN == pending.size) pending = pending.copyOf(pendingN * 2)
        pending[pendingN++] = v
    }

    /** Событие задело вершины (их пометили markPending): запасы широкой фазы островов собираются заново. */
    internal fun noteVerticesChanged() { bpEpoch++ }

    private fun clearPending() {
        for (k in 0 until pendingN) pendingMark[pending[k]] = false
        pendingN = 0
    }

    /** Есть вершины, помеченные событием ([markPending]) и ещё не разложенные обновлением кандидатов. */
    internal val hasPending: Boolean get() = pendingN > 0

    /**
     * ЗАКОН ШИРОКОЙ ФАЗЫ КАРТЫ (CUDA, 30.11): пометок карта не разбирает — после событий её ближайшее обновление пар
     * перестраивает обе сетки целиком (при пометках выгрузка велит ей это сама: full и staticRebuild, exportContactPairs).
     * Полнота та же, а список пар — как у полной пересборки, не как у обновления по месту (шаг 1 нового закона Kotlin,
     * markPending), и после событий посреди тика это меняет биты (сверка 30.11: поезд в стенку на 10 связей за тик расходится с
     * эталоном на втором тике, у клетки касаний 28 против 32). Эталоны Kotlin в сверках карты (BodyState.deferredTears и
     * тики карты в сверках устройства, BodyState.deviceLawBroadphase) берут этот закон отсюда: пометки есть — признаки
     * сбрасываются, и обновление идёт целиком, как у карты. Игра не зовёт.
     */
    internal fun deviceLawWhole() {
        if (pendingN == 0) return
        clearPending()
        bpValid = false; staticValid = false
    }

    /**
     * Широкую фазу ведёт карта (CUDA, кусок 29): тик посчитан там, её состояние годно, а здесь данные прежние, пока их не
     * перенесут ([importBroadphase]). Признаки годности ставятся, как поставило бы обновление пар этого тика здесь. Пометки
     * событий (markPending, шаг 1 нового закона Kotlin) карта не разбирает: при них выгрузка велит ей перестроить обе сетки
     * целиком (exportContactPairs), и пометки, которые она так отработала, снимаются; [keepPending] — пометки, которых карта
     * ещё не видела (вариант Б: событие последнего подшага после последнего обновления пар), остаются: следующая заливка
     * велит ей перестроить целиком (закон широкой фазы карты, [deviceLawWhole]).
     *
     * [invMass] — массив, который получил бы prepare этого тика (null — тик ещё продолжит Kotlin, prepare поставит сам).
     * Неподвижная сетка была недействительна — карта собрала её на первом обновлении тика из вершин контура с нулевой
     * обратной массой (контур и массы за тик на карте не меняются), и отметки ставятся по тому же правилу.
     */
    internal fun broadphaseOnDevice(invMass: FloatArray?, keepPending: Boolean = false) {
        if (invMass != null) {
            if (!staticValid) markStatic(invMass)
            lastInvMass = invMass
        }
        if (!keepPending) clearPending()
        bpValid = true; staticValid = true; heldByDevice = true
    }

    /** Отметки неподвижной сетки, как их ставит rebuildStaticGrid: все вершины контура в области (иначе на карту не берут). */
    private fun markStatic(invMass: FloatArray) {
        if (inStatic.size < n) inStatic = BooleanArray(maxOf(n, contactRadius.size)) else if (inStaticAny) java.util.Arrays.fill(inStatic, false)
        var count = 0
        for (a in 0 until vertCount) { val v = verts[a]; if (invMass[v] <= 0.0f) { inStatic[v] = true; count++ } }
        staticCount = count; inStaticAny = count > 0
    }

    /** Данные широкой фазы — на карте ([broadphaseOnDevice]), здесь — прежние до [importBroadphase]. */
    internal var heldByDevice = false; private set

    /**
     * Широкая фаза с карты (кусок 29): привязки ([count] частиц — у карты; меньше нынешнего числа — новое тело после её тика,
     * его вершины помечены и их разложит ближайшее обновление здесь), подвижные вершины, записи подвижной и неподвижной
     * сеток и список пар — как после обновления на карте. Порядок записей в ячейке на пары не влияет (список пар каноничен); слот
     * записи покоя пары — «ещё не искали» (−2): ленивый поиск по той же таблице даёт тот же. Отметки подвижных (isMover) и
     * неподвижных (inStatic) — по перенесённому, чтобы разбор пометок (applyPending) вынул из сеток именно то, что в них.
     * [valid] — признаки годны (продолжение посреди тика: карта уже обновляла пары, и пометки до её обновления она отработала
     * перестройкой целиком — снимаются); иначе — как есть, и пометки доживают до ближайшего обновления здесь: оно разложит их
     * по месту поверх перенесённого (состояние карты — до событий).
     */
    internal fun importBroadphase(count: Int, ax: FloatArray, ay: FloatArray, sweep: FloatArray, moverList: IntArray,
                                  gridKey: LongArray, gridV: IntArray, staticKey: LongArray, staticV: IntArray,
                                  pa: IntArray, pb: IntArray, valid: Boolean) {
        if (bpX.size < n) { bpX = bpX.atLeast(n); bpY = bpY.atLeast(n); bpSweep = bpSweep.atLeast(n) }
        System.arraycopy(ax, 0, bpX, 0, count); System.arraycopy(ay, 0, bpY, 0, count); System.arraycopy(sweep, 0, bpSweep, 0, count)
        if (isMover.size < n) isMover = isMover.atLeast(maxOf(n, contactRadius.size))
        for (a in 0 until moverCount) { val v = movers[a]; if (v < isMover.size) isMover[v] = false }
        if (movers.size < moverList.size) movers = IntArray(moverList.size)
        System.arraycopy(moverList, 0, movers, 0, moverList.size); moverCount = moverList.size
        for (a in 0 until moverCount) isMover[movers[a]] = true
        for (g in shards) { g.clear(); g.growFeet(n) }
        for (k in gridKey.indices) shards[shardOf(gridKey[k])].insert(gridV[k], gridKey[k])
        // Неподвижная сетка — с поштучным удалением (AnchoredContactGrid): записи заново, отметки и число — по её вершинам.
        if (inStatic.size < n) inStatic = BooleanArray(maxOf(n, contactRadius.size)) else if (inStaticAny) java.util.Arrays.fill(inStatic, false)
        staticGrid.clear()
        if (staticV.isNotEmpty()) staticGrid.growFeet(n)
        var verts = 0
        for (k in staticKey.indices) {
            val v = staticV[k]
            if (!inStatic[v]) { inStatic[v] = true; verts++ }
            staticGrid.insert(v, staticKey[k])
        }
        staticCount = verts; inStaticAny = verts > 0
        if (pairA.size < pa.size) { pairA = IntArray(pa.size); pairB = IntArray(pa.size) }
        System.arraycopy(pa, 0, pairA, 0, pa.size); System.arraycopy(pb, 0, pairB, 0, pb.size); pairN = pa.size
        if (nearRestSlot.size < pairN) nearRestSlot = nearRestSlot.copyOf(pairN * 2)
        java.util.Arrays.fill(nearRestSlot, 0, pairN, -2)
        ensureNearCapacity()
        if (valid) { bpValid = true; staticValid = true; clearPending() }
        heldByDevice = false
    }

    /** Данные широкой фазы карты не переносятся (здесь всё равно полная перестройка): ведёт снова Kotlin. */
    internal fun dropDeviceBroadphase() { heldByDevice = false }

    /**
     * НЕПОДВИЖНАЯ СЕТКА: вершины контура с invMass = 0 (спящие тела, мёртвые клетки).
     * Сдвинуться они не могут, поэтому раскладываются по ячейкам один раз, а не при
     * каждой перестройке кандидатов. С 29.11.2026 — с поштучным удалением, как подвижная
     * (AnchoredContactGrid): сон, пробуждение, гибель и смена контура перекладывают только
     * задетые вершины (pending); целиком — при полной пересборке.
     */
    private var staticGrid = AnchoredContactGrid(n)
    /** Годна ли неподвижная сетка. internal — её признак ставит и сбрасывает устройство тика на карте (DeviceTick.kt). */
    internal var staticValid = false
    /** Сколько вершин в неподвижной сетке. Ноль — её не спрашивают. */
    private var staticCount = 0

    /**
     * КАНДИДАТЫ ПОДШАГА: переложить уехавшие вершины и найти их пары.
     *
     * Полная перестройка (загрузка, сон, пробуждение, гибель, смена контура или
     * ячейки) перекладывает все подвижные вершины — это ровно
     * прежняя широкая фаза: тот же след, тот же перебор 3x3, тот же набор пар. Иначе
     * перекладываются только вершины, уехавшие от своей привязки дальше половины
     * запаса: их старые пары выбрасываются, новые ищутся заново, остальные остаются.
     *
     * ДВЕ НЕПОДВИЖНЫЕ ЧАСТИЦЫ — НЕ ПАРА: поправку им нечем делить (вес ноль у обеих),
     * убить нельзя (нужна сумма весов больше нуля), пробить нечем — они не движутся.
     * Поэтому спрашивают только перекладываемые: подвижную сетку и неподвижную.
     */
    private fun updateCandidates(px: FloatArray, py: FloatArray, qx: FloatArray, qy: FloatArray,
                                 invMass: FloatArray) {
        val full = !bpValid || !staticValid || bpMargin <= 0.0f || optionBpMargin < 0.0f
        if (moved.size < vertCount) moved = IntArray(vertCount)
        movedCount = 0
        var local = false
        if (full) {
            bpFull++
            if (!staticValid) rebuildStaticGrid(px, py, qx, qy, invMass)
            // Список подвижных ведёт только мир: у копии острова пометок нет (см. pending).
            val track = islandVerts == null
            if (track) for (a in 0 until moverCount) isMover[movers[a]] = false
            if (movers.size < vertCount) movers = IntArray(vertCount)
            moverCount = 0
            for (a in 0 until vertCount) { val v = verts[a]; if (invMass[v] > 0.0f && inScope(v)) movers[moverCount++] = v }
            // ПО ВОЗРАСТАНИЮ НОМЕРА: на этом держится канонический порядок новых пар — пары
            // с меньшей перекладываемой вершиной идут по вершинам подряд (см. newKeys).
            // Список вершин контура после разрыва уже не упорядочен: updateSurface
            // дописывает открывшиеся вершины в конец. До 23.10 здесь сортировки не было, и
            // после первого же разрыва порядок контактов переставал быть каноническим.
            java.util.Arrays.sort(movers, 0, moverCount)
            if (track) { for (a in 0 until moverCount) isMover[movers[a]] = true; clearPending() }
            for (g in shards) g.clear()
            System.arraycopy(movers, 0, moved, 0, moverCount)
            movedCount = moverCount
            bpValid = true
        } else {
            local = pendingN > 0
            if (local) { applyPending(px, py, qx, qy, invMass); bpLocal++; bpLocalStatic += pendStaticN }
            val w = workers
            movedCount = if (w != null && w.count > 1 && moverCount >= PARALLEL_PAIRS_MIN) {
                val pm = parallelMoved ?: ParallelMoved(this, w.count).also { parallelMoved = it }
                pm.find(w, moverCount, px, py)
            } else writeMoved(0, moverCount, 0, px, py)
            if (local) mergePendingMovers()
            if (movedCount == 0 && !local) return
            bpMoved += movedCount
        }
        bpBuilds++
        movedStamp++
        // Пары неподвижных и ушедших с контура задетых — выбрасываются вместе с парами перекладываемых (writeKept).
        if (local) for (k in 0 until pendOutN) movedMark[pendOut[k]] = movedStamp
        val wr = workers
        if (wr != null && wr.count > 1 && movedCount >= PARALLEL_QUERY_MIN) {
            if (shards.size != wr.count) reshard(wr.count)
            val pr = parallelReinsert ?: ParallelReinsert(this, wr.count).also { parallelReinsert = it }
            pr.run(wr, px, py, qx, qy)
        } else for (a in 0 until movedCount) {
            val v = moved[a]
            anchorVertex(v, px, py, qx, qy)
            for (g in shards) g.remove(v)
            val c = dda(qx[v], qy[v], px[v], py[v])
            for (k in 0 until c) { val cell = key(ddaX[k], ddaY[k]); shards[shardOf(cell)].insert(v, cell) }
        }
        // Уцелевшие пары: ни одна из вершин не перекладывается. Они уже в каноническом
        // порядке и остаются в нём.
        var kept = 0
        val w = workers
        val pp = if (w != null && w.count > 1) parallelPairs ?: ParallelPairs(this, w.count).also { parallelPairs = it } else null
        if (!full) {
            if (keptKeys.size < pairN) { keptKeys = LongArray(pairN * 2); keptSlot = IntArray(pairN * 2) }
            kept = if (pp != null && pairN >= PARALLEL_PAIRS_MIN) pp.keep(w!!, pairN) else writeKept(0, pairN, 0)
        }
        keys.newN = 0; keys.lowN = 0
        var lowRuns = 0
        if (w != null && w.count > 1 && movedCount >= PARALLEL_QUERY_MIN) {
            // Куски подряд по moved: склейка кусков по порядку даёт тот же newKeys, что
            // один проход; lowKeys всё равно сортируются целиком. См. ParallelCandidates.
            // Объект живёт и через новые тела (grow растит пометки): при другом числе воркеров — заново.
            val pc = parallelCandidates?.takeIf { it.workers == w.count }
                ?: ParallelCandidates(this, w.count).also { parallelCandidates = it }
            pc.run(w, px, py, qx, qy)
            for (k in 0 until pc.chunks) { pc.buffer(k).appendTo(keys); pc.lowRunEnd[k] = keys.lowN }
            lowRuns = pc.chunks
        } else {
            for (a in 0 until movedCount) {
                stamp++
                queryVertex(moved[a], px, py, qx, qy, mark, stamp, ddaX, ddaY, keys)
            }
        }
        // Задетые неподвижные — обратным поиском по подвижной сетке; их ключи в нижних, нижние — одной сортировкой.
        if (local && pendStaticN > 0) {
            for (k in 0 until pendStaticN) { stamp++; queryStatic(pendStatic[k], px, py, qx, qy) }
            lowRuns = 0
        }
        newKeys = keys.newKeys; lowKeys = keys.lowKeys
        val total = kept + keys.newN + keys.lowN
        if (nearRestSlot.size < total) nearRestSlot = nearRestSlot.copyOf(total * 2)
        val runEnds = if (lowRuns > 0) parallelCandidates!!.lowRunEnd else null
        if (pp != null && total >= PARALLEL_PAIRS_MIN && pp.merge(w!!, kept, keys.newN, keys.lowN, runEnds, lowRuns)) return
        mergePairs(kept, keys.newN, keys.lowN)
        ensureNearCapacity()
    }

    // --- куски подготовки для ParallelPairs: те же операции на отрезке ---

    /** Уцелевшие пары из pairA/B[from, to) в keptKeys начиная с [at]; возвращает конец. */
    internal fun writeKept(from: Int, to: Int, at: Int): Int {
        var o = at
        for (p in from until to) {
            val i = pairA[p]; val j = pairB[p]
            if (movedMark[i] == movedStamp || movedMark[j] == movedStamp) continue
            keptKeys[o] = packKey(i, j, true); keptSlot[o] = nearRestSlot[p]; o++
        }
        return o
    }

    internal fun countKept(from: Int, to: Int): Int {
        var c = 0
        for (p in from until to) if (movedMark[pairA[p]] != movedStamp && movedMark[pairB[p]] != movedStamp) c++
        return c
    }

    /**
     * Список ближних — сам список пар. Слот пары покоя ищется только для реально сблизившихся
     * пар (-2 — ещё не искали): предварительный поиск для всех кандидатов тратил больше, чем экономил.
     */
    internal fun ensureNearCapacity() {
        nearA = pairA; nearB = pairB; nearN = pairN
        if (nearRestSlot.size < pairN) nearRestSlot = nearRestSlot.copyOf(pairN * 2)
    }

    internal val keptKeyArray: LongArray get() = keptKeys
    internal fun keptSlotAt(k: Int): Int = keptSlot[k]
    internal val pairKeyBuffer: PairKeyBuffer get() = keys

    /** Под слияние ParallelPairs: ёмкость списка пар до раздачи кусков. */
    internal fun ensurePairCapacity(total: Int) {
        if (pairA.size < total) {
            var cap = pairA.size * 2
            while (cap < total) cap *= 2
            pairA = pairA.copyOf(cap); pairB = pairB.copyOf(cap)
        }
    }

    internal fun setPair(out: Int, k: Long, slot: Int) {
        nearRestSlot[out] = slot
        val pair = k ushr 1
        pairA[out] = (pair ushr 32).toInt()
        pairB[out] = (pair and 0xFFFFFFFFL).toInt()
    }

    internal fun finishParallelPairs(total: Int) { pairN = total }

    /**
     * МОЖЕТ ЛИ ПАРА КОСНУТЬСЯ, ПОКА ОБЕ ВЕРШИНЫ У СВОИХ ПРИВЯЗОК. Перебор 3x3 ячеек
     * берёт соседей на расстоянии до ~8 наибольших радиусов, а касание возможно только
     * ближе суммы радиусов. Пока каждая вершина не дальше половины запаса от своей
     * привязки, касающиеся вершины имеют привязки ближе суммы радиусов плюс запас; у
     * быстрой вершины начало пути подшага привязки может быть дальше — добавляется
     * длина этого пути. Остальные пары ни контакта, ни отката CCD, ни гибели от
     * глубокого перекрытия дать не могут, и CCD со сборкой контактов их не перебирают
     * (nearA). Сверка 23.10: с отсевом и без — побитово одно и то же на всех 6.2 млн
     * подшагов трёх записей окна. Из полного списка пары НЕ выбрасывались: пробой там
     * находился и через дальнего партнёра (запись 23.10, тик 342). С 01.12.2026 пробой
     * ищется только по парам ближе суммы радиусов (findPierceRange): у дальних пар в списке
     * всё зависит от истории привязок, и острова расходились с «весь мир».
     */
    /**
     * Пары одной перекладываемой вершины [v] в [out]: перебор 3x3 ячеек её следа в
     * подвижной и неподвижной сетках. Пометка [mark]/[stamp] и буферы dda — вызывающего:
     * у каждого воркера свои. Сетки и привязки здесь только читаются.
     */
    internal fun queryVertex(v: Int, px: FloatArray, py: FloatArray, qx: FloatArray, qy: FloatArray,
                             mark: IntArray, stamp: Int, ddaX: IntArray, ddaY: IntArray, out: PairKeyBuffer) {
        mark[v] = stamp
        val segment = out.newN
        val c = ddaInto(qx[v], qy[v], px[v], py[v], ddaX, ddaY)
        for (k in 0 until c) {
            val cx = ddaX[k]; val cy = ddaY[k]
            for (ox in -1..1) for (oy in -1..1) {
                val cell = key(cx + ox, cy + oy)
                val g = shards[shardOf(cell)]
                var e = g.first(cell)
                while (e >= 0) {
                    val j = g.ids[e]
                    e = g.next[e]
                    if (mark[j] == stamp) continue
                    mark[j] = stamp
                    // Пара двух перекладываемых берётся один раз — со стороны меньшего.
                    if (movedMark[j] == movedStamp && j < v) continue
                    if (bonded(v, j)) continue    // соседи по ткани не сталкиваются
                    if (!reach(v, j, bpX[j], bpY[j], bpSweep[j])) continue
                    if (j > v) out.addNew(packKey(v, j, true)) else out.addLow(packKey(j, v, true))
                }
                e = if (staticCount > 0) staticGrid.first(cell) else -1
                while (e >= 0) {
                    val j = staticGrid.ids[e]
                    e = staticGrid.next[e]
                    if (mark[j] == stamp) continue
                    mark[j] = stamp
                    if (bonded(v, j)) continue
                    // Неподвижная вершина не сдвигается: её место и есть привязка.
                    if (!reach(v, j, px[j], py[j], 0.0f)) continue
                    if (j > v) out.addNew(packKey(v, j, true)) else out.addLow(packKey(j, v, true))
                }
            }
        }
        // Пары этой вершины с большими номерами — по возрастанию партнёра. Их единицы.
        val nk = out.newKeys
        for (x in segment + 1 until out.newN) {
            val k = nk[x]; var y = x - 1
            while (y >= segment && nk[y] > k) { nk[y + 1] = nk[y]; y-- }
            nk[y + 1] = k
        }
    }

    /**
     * Помеченные событием вершины (pending): вынуть из сеток и разложить по нынешнему состоянию — подвижная (invMass > 0
     * на контуре своей области) в [pendMovers] к перекладке, неподвижная — сразу в неподвижную сетку и в [pendStatic] к
     * обратному поиску, ушедшая с контура — никуда. Пары всех неподвижных и ушедших выбрасываются ([pendOut]).
     * Список подвижных — прежний без вынутых плюс новые, по возрастанию номера, как у полной пересборки.
     */
    private fun applyPending(px: FloatArray, py: FloatArray, qx: FloatArray, qy: FloatArray, invMass: FloatArray) {
        val m = pendingN
        if (pendMovers.size < m) { pendMovers = IntArray(m); pendAdded = IntArray(m); pendStatic = IntArray(m); pendOut = IntArray(m) }
        pendMoversN = 0; pendAddedN = 0; pendStaticN = 0; pendOutN = 0
        if (inStatic.size < n) inStatic = inStatic.atLeast(maxOf(n, contactRadius.size))
        var removedMover = false
        for (k in 0 until m) {
            val v = pending[k]
            pendingMark[v] = false
            val wasMover = isMover[v]
            if (wasMover) { for (g in shards) g.remove(v); isMover[v] = false }
            if (inStatic[v]) { staticGrid.remove(v); inStatic[v] = false; staticCount-- }
            val on = onBound[v] && inScope(v)
            if (on && invMass[v] > 0.0f) {
                isMover[v] = true
                pendMovers[pendMoversN++] = v
                if (!wasMover) pendAdded[pendAddedN++] = v
                continue
            }
            if (wasMover) removedMover = true
            pendOut[pendOutN++] = v
            if (!on) continue
            inStatic[v] = true; inStaticAny = true; staticCount++
            val c = dda(qx[v], qy[v], px[v], py[v])
            for (q in 0 until c) staticGrid.insert(v, key(ddaX[q], ddaY[q]))
            pendStatic[pendStaticN++] = v
        }
        pendingN = 0
        if (removedMover || pendAddedN > 0) {
            java.util.Arrays.sort(pendAdded, 0, pendAddedN)
            val total = moverCount + pendAddedN
            if (scratchIds.size < total) scratchIds = IntArray(maxOf(total, vertCount))
            val out = scratchIds
            var i = 0; var j = 0; var o = 0
            while (i < moverCount || j < pendAddedN) {
                val a = if (i < moverCount) movers[i] else Int.MAX_VALUE
                val b = if (j < pendAddedN) pendAdded[j] else Int.MAX_VALUE
                if (a < b) { if (isMover[a]) out[o++] = a; i++ } else { out[o++] = b; j++ }
            }
            scratchIds = movers; movers = out; moverCount = o
        }
        java.util.Arrays.sort(pendMovers, 0, pendMoversN)
    }

    /** Подвижные задетые — в moved к уехавшим, по возрастанию номера, без повторов. */
    private fun mergePendingMovers() {
        val pm = pendMoversN
        if (pm == 0) return
        val mc = movedCount
        if (scratchIds.size < mc + pm) scratchIds = IntArray(maxOf(mc + pm, vertCount))
        val out = scratchIds
        var i = 0; var j = 0; var o = 0
        while (i < mc || j < pm) {
            val a = if (i < mc) moved[i] else Int.MAX_VALUE
            val b = if (j < pm) pendMovers[j] else Int.MAX_VALUE
            when {
                a < b -> { out[o++] = a; i++ }
                b < a -> { out[o++] = b; j++ }
                else -> { out[o++] = a; i++; j++ }
            }
        }
        if (moved.size < o) moved = IntArray(maxOf(o, vertCount))
        System.arraycopy(out, 0, moved, 0, o)
        movedCount = o
    }

    /**
     * ОБРАТНЫЙ ПОИСК ПАР ЗАДЕТОЙ НЕПОДВИЖНОЙ [s]: подвижные с привязкой в соседних ячейках её следа. Условие то же, что
     * у прямого поиска подвижной (queryVertex, неподвижная сетка): reach по привязке подвижной и месту неподвижной;
     * соседство ячеек симметрично, поэтому находится ровно то, что нашёл бы прямой поиск от каждой. Перекладываемые
     * в этом обновлении пропускаются — их пары с [s] найдёт их прямой поиск.
     */
    private fun queryStatic(s: Int, px: FloatArray, py: FloatArray, qx: FloatArray, qy: FloatArray) {
        mark[s] = stamp
        val c = dda(qx[s], qy[s], px[s], py[s])
        for (k in 0 until c) {
            val cx = ddaX[k]; val cy = ddaY[k]
            for (ox in -1..1) for (oy in -1..1) {
                val cell = key(cx + ox, cy + oy)
                val g = shards[shardOf(cell)]
                var e = g.first(cell)
                while (e >= 0) {
                    val u = g.ids[e]
                    e = g.next[e]
                    if (mark[u] == stamp) continue
                    mark[u] = stamp
                    if (movedMark[u] == movedStamp) continue
                    if (bonded(u, s)) continue
                    if (!reach(u, s, px[s], py[s], 0.0f)) continue
                    keys.addLow(if (u < s) packKey(u, s, true) else packKey(s, u, true))
                }
            }
        }
    }

    /** Новая привязка перекладываемой вершины: пометка, место, длина пути подшага. */
    internal fun anchorVertex(v: Int, px: FloatArray, py: FloatArray, qx: FloatArray, qy: FloatArray) {
        movedMark[v] = movedStamp
        bpX[v] = px[v]; bpY[v] = py[v]
        val sx = px[v] - qx[v]; val sy = py[v] - qy[v]
        bpSweep[v] = sqrt(sx * sx + sy * sy)
    }

    internal fun cellKey(ix: Int, iy: Int): Long = key(ix, iy)

    private fun reach(v: Int, j: Int, jx: Float, jy: Float, jSweep: Float): Boolean {
        val lim = contactRadius[v] + contactRadius[j] + bpMargin + bpSweep[v] + jSweep
        val dx = bpX[v] - jx; val dy = bpY[v] - jy
        return dx * dx + dy * dy <= lim * lim
    }

    /** Вершины, лежащие в неподвижной сетке. Ведётся поштучно (applyPending), целиком — rebuildStaticGrid. */
    private var inStatic = BooleanArray(0)
    private var inStaticAny = false
    /** Обратные массы последнего prepare. */
    private var lastInvMass: FloatArray? = null

    /**
     * ОБЛАСТЬ ТИКА (острова, TickScope.kt): номер области каждой вершины (-1 мир, k ≥ 0 остров k; null — островов
     * нет) и область, которую сейчас собирает широкая фаза. Вершины чужой области в сетку не попадают вовсе — ни
     * подвижными, ни неподвижными: остров по построению не может их коснуться. Смена области пересобирает широкую фазу
     * с нуля — биты от этого те же (опыт 25.11: полная пересборка каждый подшаг даёт ту же сумму мира).
     */
    internal var vertexScope: IntArray? = null
    internal var scope = SCOPE_WORLD
        private set

    internal fun setScope(sc: Int) {
        scope = sc
        bpValid = false; staticValid = false
    }

    /** Вершина в области тика (выгрузке для карты: области островов на карту не перенесены). */
    internal fun inScopeOf(v: Int): Boolean = inScope(v)

    private fun inScope(v: Int): Boolean {
        val vs = vertexScope ?: return true
        val sc = scope
        return sc == SCOPE_ALL || (if (v < vs.size) vs[v] else SCOPE_WORLD) == sc
    }

    // --- КОПИЯ КАСАНИЙ ДЛЯ ВОРКЕРА ОСТРОВОВ (IslandRun.kt, docs/physics/islands.md) ---
    //
    // Остров решает свои касания сам, параллельно с другими островами. Копия делит с миром топологию и массивы НА
    // ВЕРШИНУ (привязки широкой фазы, силы, время удара, метки): острова не делят вершин, каждый пишет только свои.
    // Свои у копии — всё, что не по номеру вершины: списки пар и касаний, сетка широкой фазы, буферы гибели и пробоя,
    // черновики костей, CCD и решения. Свой и список вершин контура — вершины острова в порядке списка мира: циклы по
    // контуру (сброс времени удара в CCD и т. п.) у мира идут по всем вершинам, у копии — только по своим, иначе один
    // остров затирал бы рабочие массивы другого посреди его подшага. Кости — только свои (их массы и центры).
    //
    // Метки (stamp, movedStamp, pass) идут по общим массивам на вершину: у копий они продолжаются от метки мира, а после
    // островов мир берёт наибольшую ([mergeIslandFork]) — равенство со старой меткой у вершины невозможно.

    /** Вершины контура острова (копия): свой список; у мира — null. */
    private var islandVerts: IntArray? = null
    /** Кости острова (копия): own[islandBoneFrom until islandBoneTo]; у мира — null, кости все. */
    private var islandBones: IntArray? = null
    private var islandBoneFrom = 0
    private var islandBoneTo = 0

    /** Вершин в списке контура: островам — для их списков вершин (TickScope.kt). */
    internal val vertexCount: Int get() = vertCount
    internal fun vertexAt(a: Int): Int = verts[a]

    /**
     * Сбросы широкой фазы мира: пересборка, дописывание тела, другие пары покоя, обновление контура, явный сброс (сон,
     * гибель, группы касаний). Смена области тика (setScope) и копии островов его не трогают. Запас широкой фазы
     * острова (IslandBroadphase) годен, только пока он тот же: всё, что сбросило бы широкую фазу мира, сбрасывает и его.
     */
    internal var bpEpoch = 0L
        private set

    /**
     * Копия для воркера островов на этот тик. [prev] — его копия прошлого тика: её списки и сетка переходят без
     * выделения (если мир не вырос). Копия без воркеров: остров целиком идёт в одном потоке.
     */
    internal fun islandFork(prev: BoundaryContacts?): BoundaryContacts {
        val f = clone() as BoundaryContacts
        val p = if (prev != null && prev.n == n) prev else null
        f.islandVerts = p?.islandVerts ?: IntArray(64)
        f.verts = f.islandVerts!!; f.vertCount = 0
        f.islandBones = null; f.islandBoneFrom = 0; f.islandBoneTo = 0
        // Сетка, пары и подвижные вершины — из запаса острова (setIsland): здесь только заглушки.
        f.pairA = IntArray(0); f.pairB = IntArray(0); f.pairN = 0
        f.nearA = f.pairA; f.nearB = f.pairB; f.nearRestSlot = IntArray(0); f.nearN = 0
        f.cI = p?.cI ?: IntArray(4096); f.cJ = p?.cJ ?: IntArray(4096)
        f.cNx = p?.cNx ?: FloatArray(4096); f.cNy = p?.cNy ?: FloatArray(4096); f.cVn = p?.cVn ?: FloatArray(4096)
        f.cLam = p?.cLam ?: FloatArray(4096); f.cLamTot = p?.cLamTot ?: FloatArray(4096)
        f.cLamInit = p?.cLamInit ?: FloatArray(4096); f.cAx = p?.cAx ?: FloatArray(4096); f.cAy = p?.cAy ?: FloatArray(4096)
        f.cRR = p?.cRR ?: FloatArray(4096); f.cBone = p?.cBone ?: BooleanArray(4096); f.cFixed = p?.cFixed ?: ByteArray(4096)
        f.cN = 0
        f.frcList = p?.frcList ?: IntArray(256); f.frcN = 0
        f.boneZ = p?.boneZ ?: IntArray(0); f.boneZStamp = p?.boneZStamp ?: IntArray(0)
        f.damage = p?.damage ?: ContactDamageCandidates(n); f.startDeep = p?.startDeep ?: ContactDamageCandidates(n)
        f.damage.clear(); f.startDeep.clear()
        f.pierceN = 0; f.pierceA = p?.pierceA ?: IntArray(16); f.pierceB = p?.pierceB ?: IntArray(16)
        f.serialPierce = p?.serialPierce ?: PierceBuffer(); f.parallelPierce = null
        f.lam = p?.lam ?: ContactLambdaCache()
        f.ddaX = p?.ddaX ?: IntArray(DDA_MAX); f.ddaY = p?.ddaY ?: IntArray(DDA_MAX)
        f.movers = IntArray(0); f.moverCount = 0
        f.moved = p?.moved ?: IntArray(0); f.movedCount = 0
        f.shards = emptyArray()
        f.keys = p?.keys ?: PairKeyBuffer(); f.newKeys = f.keys.newKeys; f.lowKeys = f.keys.lowKeys
        f.keptKeys = p?.keptKeys ?: LongArray(256); f.keptSlot = p?.keptSlot ?: IntArray(256)
        f.staticGrid = p?.staticGrid ?: AnchoredContactGrid(0, 64); f.staticValid = false; f.staticCount = 0
        // Пометок задетых вершин у копии нет (markPending): массивы мира ей не отдаются.
        f.pending = IntArray(0); f.pendingN = 0; f.pendingMark = BooleanArray(0); f.isMover = BooleanArray(0)
        f.inStatic = p?.inStatic ?: BooleanArray(0); f.inStaticAny = p?.inStaticAny ?: false
        f.ccdBoneT = p?.ccdBoneT ?: FloatArray(0); f.ccdBoneRep = p?.ccdBoneRep ?: IntArray(0)
        f.ccdBoneStamp = p?.ccdBoneStamp ?: IntArray(0); f.ccdBoneHit = p?.ccdBoneHit ?: IntArray(0)
        f.ccdBonePass = p?.ccdBonePass ?: 0
        f.passCache = p?.passCache ?: ContactPassCache()
        f.fixedList = p?.fixedList ?: IntArray(256); f.fixedN = 0; f.solvingFixed = false; f.fixedSweepNow = 0
        f.btKeys = p?.btKeys ?: LongArray(256); f.btVals = p?.btVals ?: IntArray(256); f.btStamp = p?.btStamp ?: IntArray(256)
        f.btGen = p?.btGen ?: 0; f.btUsed = 0
        f.rigidBatch = p?.rigidBatch ?: RigidContactBatch(SPIN_MIN_ARM * meanLink)
        f.parallelSolveSerial = p?.parallelSolveSerial ?: ContactSolveSink()
        f.dirtyBuf = p?.dirtyBuf ?: IntArray(64)
        f.workers = null
        f.parallelCandidates = null; f.parallelPairs = null; f.parallelCcd = null; f.parallelBuild = null
        f.parallelMoved = null; f.parallelReinsert = null; f.parallelBones = null; f.parallelPrepare = null
        f.parallelSolve = null
        f.dbgKillHook = null; f.lastInvMass = null
        f.bpValid = false
        return f
    }

    /**
     * Копия обходит остров [k]: его вершины контура src[from until to] (в порядке списка мира), его кости
     * bones[boneFrom until boneTo], направление обхода касаний — как у мира в начале тика ([ctBackwards0]): за тик
     * оно меняется на каждом решении, и остров начинает с той же фазы, что и мир. Широкая фаза — запас острова [bp]:
     * с прошлого тика ([reuse]) или с нуля; [slots] — места вершин в списках островов (сетка с местными номерами).
     */
    internal fun setIsland(k: Int, src: IntArray, from: Int, to: Int, bones: IntArray, boneFrom: Int, boneTo: Int,
                           ctBackwards0: Boolean, bp: IslandBroadphase, reuse: Boolean, slots: IntArray) {
        var own = islandVerts!!
        if (own.size < to - from) { own = IntArray(maxOf(to - from, own.size * 2)); islandVerts = own }
        System.arraycopy(src, from, own, 0, to - from)
        verts = own; vertCount = to - from
        islandBones = bones; islandBoneFrom = boneFrom; islandBoneTo = boneTo
        scope = k
        ctBackwards = ctBackwards0
        cN = 0; frcN = 0; pierceN = 0; fixedN = 0
        solvingFixed = false; fixedSweepNow = 0
        damage.clear(); startDeep.clear()
        if (reuse) bp.grid.useSlots(slots)
        else { bp.grid.resetLocal(slots, to - from); bp.pairN = 0; bp.nearN = 0; bp.moverCount = 0 }
        shards = bp.shards
        pairA = bp.pairA; pairB = bp.pairB; pairN = bp.pairN
        nearA = pairA; nearB = pairB; nearN = bp.nearN; nearRestSlot = bp.nearRestSlot
        movers = bp.movers; moverCount = bp.moverCount
        // У острова неподвижных вершин нет: при запасе неподвижная сетка «собрана» пустой.
        bpValid = reuse; staticValid = reuse; staticCount = 0
    }

    /** После острова: сетка, пары и подвижные вершины копии — обратно в запас острова (массивы могли вырасти). */
    internal fun releaseIslandBroadphase(bp: IslandBroadphase) {
        bp.pairA = pairA; bp.pairB = pairB; bp.pairN = pairN
        bp.nearRestSlot = nearRestSlot; bp.nearN = nearN
        bp.movers = movers; bp.moverCount = moverCount
        bp.valid = bpValid && staticValid && nearA === pairA
    }

    /** После островов: метки на общих массивах вершин — наибольшие из копий, счётчики разбора — суммой. */
    internal fun mergeIslandFork(f: BoundaryContacts, bpBuilds0: Long, bpCalls0: Long, bpMoved0: Long, ccdTotal0: Long) {
        if (f.stamp > stamp) stamp = f.stamp
        if (f.movedStamp > movedStamp) movedStamp = f.movedStamp
        if (f.pass > pass) pass = f.pass
        bpBuilds += f.bpBuilds - bpBuilds0; bpCalls += f.bpCalls - bpCalls0; bpMoved += f.bpMoved - bpMoved0
        dbgCcdTotal += f.dbgCcdTotal - ccdTotal0
    }

    override fun clone(): Any = super.clone()

    private fun rebuildStaticGrid(px: FloatArray, py: FloatArray, qx: FloatArray, qy: FloatArray,
                                  invMass: FloatArray) {
        staticCount = 0
        for (a in 0 until vertCount) if (invMass[verts[a]] <= 0.0f && inScope(verts[a])) staticCount++
        staticGrid.clear()
        if (staticCount > 0) staticGrid.growFeet(n)
        // Без неподвижных вершин прошлой сборки чистить нечего: у копии острова (IslandRun.kt) их не бывает, а проход
        // по всем частицам мира шёл бы на каждый остров.
        if (inStatic.size < n) inStatic = BooleanArray(maxOf(n, contactRadius.size))
        else if (inStaticAny) java.util.Arrays.fill(inStatic, false)
        inStaticAny = staticCount > 0
        for (a in 0 until vertCount) {
            val v = verts[a]
            if (invMass[v] > 0.0f || !inScope(v)) continue
            inStatic[v] = true
            val c = dda(qx[v], qy[v], px[v], py[v])
            for (k in 0 until c) staticGrid.insert(v, key(ddaX[k], ddaY[k]))
        }
        staticValid = true
    }

    private fun packKey(lo: Int, hi: Int, near: Boolean): Long =
        (((lo.toLong() shl 32) or hi.toLong()) shl 1) or (if (near) 1L else 0L)


    /**
     * ПОРЯДОК ПАР КАНОНИЧЕН И НЕ ЗАВИСИТ ОТ СЕТКИ.
     *
     * Контакты решаются Гауссом-Зейделем по списку, то есть порядок — часть физики.
     * А складывался он из порядка обхода ячеек, и стоило поменять их СТОРОНУ, как
     * менялся и он: стенд ловил это сразу — в сцене «бассейн одиночных» дребезг за
     * шесть спокойных секунд прыгал с 4.2 до 1045.6, хотя ни одна пара не терялась
     * (проверено полным перебором, см. CT_BPCHECK). Порядок задаётся явно: по меньшему
     * номеру клетки, потом по большему. Уцелевшие пары уже в нём, сортируются только
     * новые, дальше слияние за один проход.
     */
    private fun mergePairs(kept: Int, fresh: Int, low: Int) {
        java.util.Arrays.sort(lowKeys, 0, low)
        val total = kept + fresh + low
        if (pairA.size < total) {
            var cap = pairA.size * 2
            while (cap < total) cap *= 2
            pairA = pairA.copyOf(cap); pairB = pairB.copyOf(cap)
        }
        var i = 0; var j = 0; var l = 0; var out = 0
        while (out < total) {
            // Наименьший из трёх голов; ключи различны (одна пара — один источник).
            var k = Long.MAX_VALUE; var from = 0
            if (i < kept) { k = keptKeys[i]; from = 1 }
            if (j < fresh && newKeys[j] < k) { k = newKeys[j]; from = 2 }
            if (l < low && lowKeys[l] < k) { k = lowKeys[l]; from = 3 }
            nearRestSlot[out] = if (from == 1) keptSlot[i] else -2
            when (from) { 1 -> i++; 2 -> j++; else -> l++ }
            val pair = k ushr 1
            pairA[out] = (pair ushr 32).toInt()
            pairB[out] = (pair and 0xFFFFFFFFL).toInt()
            out++
        }
        pairN = out
    }

    /**
     * Сверка на карте (опыт с CUDA, docs/CUDA_PORT.md): точка подготовки после списка пар, до CCD. Ставит только сверка
     * (BodyState.prepareContactStage при ловушке dbgContactHook); без неё — одна проверка на подшаг.
     */
    internal var dbgBeforeCcd: (() -> Unit)? = null

    /** Сверка на карте: точка подготовки до обновления списка пар (широкая фаза, кусок 5и). Ставит только сверка. */
    internal var dbgBeforePairs: (() -> Unit)? = null

    /** Записи неподвижной сетки (ключ ячейки, вершина) — для выгрузки на карту. */
    internal fun staticEntries(): Pair<LongArray, IntArray> {
        val m = staticGrid.live
        val v = IntArray(m); val k = LongArray(m)
        val c = staticGrid.liveEntries(v, k)
        return (if (c == m) k else k.copyOf(c)) to (if (c == m) v else v.copyOf(c))
    }

    /** Текущее направление обхода контактов. См. optionCtSweepFlip. */
    internal var ctBackwards = false

    /**
     * Обрезка подшага по времени первого контакта.
     *
     * ОБРЕЗАЕТСЯ ТОЛЬКО ВЗАИМНОЕ ДВИЖЕНИЕ, центр масс острова свой ход сохраняет.
     *
     * Прежняя версия откатывала каждую клетку к её собственному toi. Это откат и
     * общего переноса пары, а updateVelocities превращает откат в скорость — то есть
     * CCD отнимал у пары импульс, которого у неё никто не забирал. Замер по стадиям на
     * решётке без среды: все стадии давали dP ровно ноль, кроме этой — 26.7, после
     * четырёх срабатываний на втором кадре. Этого хватило, чтобы тело уехало на 13
     * связей.
     *
     * Остров — клетки, связанные опасными парами. После отката каждому острову
     * возвращается отнятый у него импульс, поровну на единицу массы. Проскоку это не
     * мешает: общий сдвиг всех клеток острова взаимных положений не меняет, и в
     * конце подшага пара стоит ровно там же, где стояла бы при старом откате.
     */
    private fun ccdClamp(px: FloatArray, py: FloatArray, qx: FloatArray, qy: FloatArray,
                         invMass: FloatArray) {
        lastToiClamps = 0
        startDeep.clear()
        // Только ближние кандидаты: дальняя пара за подшаг не сойдётся. См. nearA.
        if (nearN == 0) return
        var hit = false
        val w = workers
        if (w != null && w.count > 1 && nearN >= PARALLEL_PAIRS_MIN) {
            // Пары, которые тело пропустило бы без единой записи, отсеиваются
            // параллельно; остальные — подряд в исходном порядке. См. ParallelCcd.
            val pc = parallelCcd ?: ParallelCcd(this, w.count).also { parallelCcd = it }
            pc.scan(w, nearN, px, py, qx, qy, invMass)
            for (k in 0 until pc.chunks) {
                val list = pc.found(k)
                for (x in 0 until pc.foundCount(k)) hit = ccdPair(list[x], hit, px, py, qx, qy, invMass)
            }
        } else for (p in 0 until nearN) hit = ccdPair(p, hit, px, py, qx, qy, invMass)
        if (!hit) return
        finishCcd(px, py, qx, qy, invMass)
    }

    /**
     * Пару [p] тело CCD пропустит, ничего не записав: не глубокое перекрытие и путь
     * короче зазора до ядра. Те же условия и та же арифметика, что в ccdPair.
     */
    internal fun ccdSkips(p: Int, px: FloatArray, py: FloatArray, qx: FloatArray, qy: FloatArray,
                          invMass: FloatArray): Boolean {
        val a = nearA[p]; val j = nearB[p]
        val d0x = qx[a] - qx[j]; val d0y = qy[a] - qy[j]
        val dvx = (px[a] - qx[a]) - (px[j] - qx[j])
        val dvy = (py[a] - qy[a]) - (py[j] - qy[j])
        val rc = ccdCore * (contactRadius[a] + contactRadius[j])
        val d02 = d0x * d0x + d0y * d0y
        if (killOnDeep) {
            val depth = killDepth * maxOf(contactRadius[a], contactRadius[j])
            if (d02 < depth * depth && invMass[a] + invMass[j] > 0.0f) return false
        }
        val move2 = dvx * dvx + dvy * dvy
        val gate = optionCcdGate * (contactRadius[a] + contactRadius[j])
        if (move2 > gate * gate) return false
        if (d02 > 4.0f * (rc * rc + move2)) return true
        val reach = rc + sqrt(move2)
        return d02 >= reach * reach
    }

    /** Тело цикла CCD для пары [p]. [hitBefore] — было ли уже пересечение; возвращает новое. */
    private fun ccdPair(p: Int, hitBefore: Boolean, px: FloatArray, py: FloatArray, qx: FloatArray,
                        qy: FloatArray, invMass: FloatArray): Boolean {
        var hit = hitBefore
        val a = nearA[p]; val j = nearB[p]
        val d0x = qx[a] - qx[j]; val d0y = qy[a] - qy[j]
        val dvx = (px[a] - qx[a]) - (px[j] - qx[j])
        val dvy = (py[a] - qy[a]) - (py[j] - qy[j])
        val rc = ccdCore * (contactRadius[a] + contactRadius[j])
        val d02 = d0x * d0x + d0y * d0y
        if (killOnDeep) {
            // 20.10, запись игрока, тик 11226: после разрыва №761 стала
            // граничной. В начале подшага №822 уже внутри её радиуса
            // (0.012950 < 0.015119), к prepare вышла (0.018656).
            // CCD у расходящейся пары законно не находит будущего удара,
            // но это не отменяет УЖЕ случившееся глубокое перекрытие.
            // Соседи отсеяны широкой фазой; порог смерти остаётся прежним.
            val depth = killDepth * maxOf(contactRadius[a], contactRadius[j])
            if (d02 < depth * depth && invMass[a] + invMass[j] > 0.0f && !killImmune(a, j)) {
                startDeep.add(a); startDeep.add(j)
                dbgKillHook?.invoke(a, j, sqrt(d02), true)
            }
        }

        // Достаточный критерий пропуска — путь короче ЗАЗОРА до ядра.
        // Полный контактный диаметр здесь неверен: при начальном зазоре 0.1
        // центры могут поменяться местами, пройдя всего 0.9 диаметра.
        val move2 = dvx * dvx + dvy * dvy
        val gate = optionCcdGate * (contactRadius[a] + contactRadius[j])
        if (move2 <= gate * gate) {
            // Дальняя пара: (rc + |dv|)^2 <= 2*(rc^2 + |dv|^2).
            // Берём более свободную верхнюю оценку с запасом от округления;
            // если она уже не достигает пары, прежний sqrt тоже отверг бы её.
            if (d02 > 4.0f * (rc * rc + move2)) return hit
            val reach = rc + sqrt(move2)
            if (d02 >= reach * reach) return hit
        }
        if (move2 > dbgCcdWorst * dbgCcdWorst * rc * rc) {
            dbgCcdWorst = sqrt(move2) / rc; dbgCcdI = a; dbgCcdJ = j
            dbgCcdMoveA = sqrt((px[a] - qx[a]) * (px[a] - qx[a]) + (py[a] - qy[a]) * (py[a] - qy[a]))
            dbgCcdMoveJ = sqrt((px[j] - qx[j]) * (px[j] - qx[j]) + (py[j] - qy[j]) * (py[j] - qy[j]))
        }

        val c = d02 - rc * rc
        if (c <= 0) return hit                       // уже внутри ядра — дело решателя
        val aa = dvx * dvx + dvy * dvy
        if (aa < 1e-18f) return hit
        val bb = 2.0f * (d0x * dvx + d0y * dvy)
        if (bb >= 0) return hit                      // расходятся
        val disc = bb * bb - 4.0f * aa * c
        if (disc < 0) return hit
        val t = (-bb - sqrt(disc)) / (2.0f * aa)
        if (t < 0 || t >= 1) return hit
        if (!hit) {
            // До первого пересечения рабочие массивы никому не нужны.
            // В покое пропускаем записи по всей границе на каждом проходе CCD.
            for (vi in 0 until vertCount) { val v = verts[vi]; toi[v] = 1.0f; ccdParent[v] = v }
            hit = true
        }
        if (t < toi[a]) toi[a] = t
        if (t < toi[j]) toi[j] = t
        val ra = ccdFind(a); val rj = ccdFind(j)
        if (ra != rj) ccdParent[ra] = rj
        return hit
    }

    /**
     * ПОСЛЕ ОТКАТА CCD — СНОВА ОБНОВЛЕНИЕ СПИСКА ПАР (закон 01.12.2026, детерминизм островов). Список полон, пока каждая
     * подвижная вершина не дальше полузапаса от привязки, а откат двигает вершины уже после обновления: свою часть пути
     * назад и общий сдвиг острова опасных пар вперёд — больше полузапаса во много раз (паук gen-grow/a-10-pauk-2/stroke-p4,
     * тик 1295: вершина 954 ушла на 0.024 при полузапасе 0.0038). Касание с её соседом (0.0294 при упоре 0.0302) тогда
     * находилось или нет по истории привязок соседа — у острова она своя, режимы расходились. Обновление перепривязывает
     * ушедшие, и пробой со сборкой касаний идут по полному списку. Удар — редкость (3 подшага из 3200 на толпе 10.11).
     */
    /**
     * ПРОВЕРКА ПОЛНОТЫ СПИСКА: CT_BPCHECK=1. Полный перебор — ищем пары ближе суммы радиусов касания, которых в списке
     * кандидатов нет. Таких быть не должно ни одной: на этой полноте держатся касания, откат CCD и пробой (findPierceRange
     * ищет только по таким парам). С 01.12.2026 — по сумме радиусов, а не по расстоянию упора (оно не больше), и после
     * отката CCD тоже (refreshAfterCcd). Пара двух неподвижных в список не входит по устройству (updateCandidates).
     */
    private fun checkPairsComplete(px: FloatArray, py: FloatArray, invMass: FloatArray) {
        for (a in 0 until vertCount) {
            val i = verts[a]
            for (b in a + 1 until vertCount) {
                val j = verts[b]
                if (invMass[i] <= 0.0f && invMass[j] <= 0.0f) continue
                if (bonded(i, j)) continue
                val dx = px[i] - px[j]; val dy = py[i] - py[j]
                val rr = contactRadius[i] + contactRadius[j]
                if (dx * dx + dy * dy >= rr * rr) continue
                var found = false
                for (q in 0 until pairN) if ((pairA[q] == i && pairB[q] == j) || (pairA[q] == j && pairB[q] == i)) { found = true; break }
                if (!found) {
                    if (bpMissed == 0L) println("  CT_BPCHECK: ПРОПУЩЕНА ПАРА #%d-#%d, ближе суммы радиусов на %.4f".format(
                        i, j, 1.0f - sqrt(dx * dx + dy * dy) / rr))
                    bpMissed++
                }
            }
        }
    }

    private fun refreshAfterCcd(px: FloatArray, py: FloatArray, qx: FloatArray, qy: FloatArray, invMass: FloatArray) {
        val t0 = if (dbgTimeOn) System.nanoTime() else 0L
        updateCandidates(px, py, qx, qy, invMass)
        if (t0 != 0L) dbgBroadNs += System.nanoTime() - t0
    }

    private fun finishCcd(px: FloatArray, py: FloatArray, qx: FloatArray, qy: FloatArray,
                          invMass: FloatArray) {
        var clamps = 0
        // Кости, у которых хоть одна клетка попала под обрезку: каждая откатывается целиком, см. gatherCcdBones.
        val bo = boneOf
        val bonesHit = if (bo != null && boneIds.isNotEmpty()) gatherCcdBones(bo) else 0
        for (vi in 0 until vertCount) { val v = verts[vi];
            if (toi[v] >= 1.0f) continue
            val r = ccdFind(v)
            islM[r] = 0.0f; islX[r] = 0.0f; islY[r] = 0.0f
        }
        for (vi in 0 until vertCount) { val v = verts[vi];
            val tt = toi[v]
            if (tt >= 1.0f) continue
            if (bonesHit > 0 && bo!![v] >= 0) continue      // клетка кости — ниже, вместе со всей костью
            val ex = (px[v] - qx[v]) * (1.0f - tt)
            val ey = (py[v] - qy[v]) * (1.0f - tt)
            px[v] -= ex; py[v] -= ey
            clamps++
            if (invMass[v] <= 0.0f) continue
            val m = 1.0f / invMass[v]
            val r = ccdFind(v)
            islM[r] += m; islX[r] += m * ex; islY[r] += m * ey
        }
        for (k in 0 until bonesHit) {
            val b = ccdBoneHit[k]
            val cut = 1.0f - ccdBoneT[b]
            val r = ccdFind(ccdBoneRep[b])
            for (i in boneIds[b]) {
                if (bo!![i] != b) continue
                val ex = (px[i] - qx[i]) * cut
                val ey = (py[i] - qy[i]) * cut
                px[i] -= ex; py[i] -= ey
                clamps++
                if (invMass[i] <= 0.0f) continue
                val m = 1.0f / invMass[i]
                islM[r] += m; islX[r] += m * ex; islY[r] += m * ey
            }
        }
        if (clamps > 0) {
            for (vi in 0 until vertCount) { val v = verts[vi];
                if (toi[v] >= 1.0f || invMass[v] <= 0.0f) continue
                if (bonesHit > 0 && bo!![v] >= 0) continue
                val r = ccdFind(v)
                val mm = islM[r]
                if (mm <= 0.0f) continue
                px[v] += islX[r] / mm; py[v] += islY[r] / mm
            }
            for (k in 0 until bonesHit) {
                val b = ccdBoneHit[k]
                val r = ccdFind(ccdBoneRep[b])
                val mm = islM[r]
                if (mm <= 0.0f) continue
                val sx = islX[r] / mm; val sy = islY[r] / mm
                for (i in boneIds[b]) if (bo!![i] == b && invMass[i] > 0.0f) { px[i] += sx; py[i] += sy }
            }
        }
        lastToiClamps = clamps
        dbgCcdTotal += clamps
    }

    // Обрезка костей: время первого удара кости, её клетка-представитель в островах, список задетых костей.
    private var ccdBoneT = FloatArray(0)
    private var ccdBoneRep = IntArray(0)
    private var ccdBoneStamp = IntArray(0)
    private var ccdBoneHit = IntArray(0)
    private var ccdBonePass = 0

    /**
     * КОСТЬ ОБРЕЗАЕТСЯ ЦЕЛИКОМ, ПО ВРЕМЕНИ СВОЕГО ПЕРВОГО УДАРА (16.11.2026).
     *
     * Обрезка откатывала к моменту касания каждую клетку по отдельности — только те клетки контура,
     * что попали в опасную пару. У мягкой ткани это правильно: остальное тело сожмёт её само. У кости
     * нет: задетые клетки торца останавливались, а вся остальная кость (и внутренние клетки, которых в
     * контактах нет вовсе) проходила свой путь за подшаг целиком. Кость оказывалась смята на длину
     * обрезанного пути — до трети связи за подшаг при ударе 2 связи за тик, — проекция следующего
     * подшага возвращала форму, а разность положений становилась скоростью клеток друг относительно
     * друга. Стенды 15–16.11: free/hit/plates-plates — кость искажена до 22%, лёгкое касание даёт
     * энергии в 1.7 раза больше внесённой; press/bricks — костные тела входят друг в друга.
     *
     * Кость — твёрдое тело: она вся останавливается в момент первого удара любой своей клетки.
     * Поэтому все включённые клетки задетой кости получают одно время удара — наименьшее по кости —
     * и входят в один остров. Откат общего движения остров возвращает как раньше, поровну на массу.
     *
     * Возвращает число задетых костей; они в ccdBoneHit. Цена — только в подшаге с обрезкой: проход
     * по клеткам контура и по клеткам задетых костей.
     */
    private fun gatherCcdBones(bo: IntArray): Int {
        val count = boneIds.size
        if (ccdBoneT.size < count) {
            ccdBoneT = FloatArray(count); ccdBoneRep = IntArray(count); ccdBoneStamp = IntArray(count); ccdBoneHit = IntArray(count)
        }
        val pass = ++ccdBonePass
        var hits = 0
        for (vi in 0 until vertCount) { val v = verts[vi];
            val tt = toi[v]
            if (tt >= 1.0f) continue
            val b = bo[v]
            if (b < 0 || b >= count) continue
            if (ccdBoneStamp[b] != pass) {
                ccdBoneStamp[b] = pass; ccdBoneT[b] = tt; ccdBoneRep[b] = v; ccdBoneHit[hits++] = b
            } else {
                if (tt < ccdBoneT[b]) ccdBoneT[b] = tt
                val ra = ccdFind(v); val rb = ccdFind(ccdBoneRep[b])
                if (ra != rb) ccdParent[ra] = rb
            }
        }
        return hits
    }

    /**
     * Кости мира — до подготовки подшага: обрезке (finishCcd) нужен состав костей, а updateBones зовётся
     * после неё. Только ссылки, без счёта.
     */
    fun bindBones(boneOfArg: IntArray?, ids: Array<IntArray>) { boneOf = boneOfArg; boneIds = ids }

    private fun ccdFind(v: Int): Int {
        var r = v
        while (ccdParent[r] != r) r = ccdParent[r]
        var x = v
        while (ccdParent[x] != r) { val nx = ccdParent[x]; ccdParent[x] = r; x = nx }
        return r
    }

    private var passCache = ContactPassCache()

    private fun buildContacts(px: FloatArray, py: FloatArray, vx: FloatArray, vy: FloatArray, continuing: Boolean) {
        cN = 0
        val w = workers
        if (!continuing && w != null && w.count > 1 && nearN >= PARALLEL_PAIRS_MIN) {
            // Фильтр с сохранением порядка: сначала счёт по кускам, потом запись со
            // своего смещения. См. ParallelBuild.
            val pb = parallelBuild ?: ParallelBuild(this, w.count).also { parallelBuild = it }
            cN = pb.build(w, nearN, px, py, vx, vy)
            lastContacts = cN
            return
        }
        // Только ближние кандидаты: дальняя пара не перекрыта. См. nearA.
        for (p in 0 until nearN) {
            if (!contactTouches(p, px, py)) continue
            ensureContactCapacity(cN + 1)
            writeContact(p, cN, px, py, vx, vy)
            if (continuing) passCache.restore(cN, nearA[p], nearB[p], cLamTot, cLamInit, cVn)
            cN++
        }
        lastContacts = cN
    }

    /** Перекрыта ли ближняя пара [p] — условие попадания в контакты. */
    internal fun contactTouches(p: Int, px: FloatArray, py: FloatArray): Boolean {
        val i = nearA[p]; val j = nearB[p]
        val dx = px[i] - px[j]; val dy = py[i] - py[j]
        val d2 = dx * dx + dy * dy
        val rr0 = contactRadius[i] + contactRadius[j]
        if (d2 >= rr0 * rr0) return false
        val rr = pairContactDistance(p, rr0)
        return d2 < rr * rr
    }

    internal fun ensureContactCapacity(need: Int) {
        if (need <= cI.size) return
        var cap = cI.size * 2
        while (cap < need) cap *= 2
        cRR = cRR.copyOf(cap)
        cBone = cBone.copyOf(cap)
        cFixed = cFixed.copyOf(cap)
        cI = cI.copyOf(cap); cJ = cJ.copyOf(cap)
        cNx = cNx.copyOf(cap); cNy = cNy.copyOf(cap)
        cVn = cVn.copyOf(cap); cLam = cLam.copyOf(cap)
        cLamTot = cLamTot.copyOf(cap); cLamInit = cLamInit.copyOf(cap)
        cAx = cAx.copyOf(cap); cAy = cAy.copyOf(cap)
    }

    /** Контакт [c] из перекрытой ближней пары [p] (contactTouches). */
    internal fun writeContact(p: Int, c: Int, px: FloatArray, py: FloatArray, vx: FloatArray, vy: FloatArray) {
        val i = nearA[p]; val j = nearB[p]
        val dx = px[i] - px[j]; val dy = py[i] - py[j]
        val d2 = dx * dx + dy * dy
        val rr = pairContactDistance(p, contactRadius[i] + contactRadius[j])
        val d = sqrt(d2)
        val nx: Float; val ny: Float
        if (d > 1e-12f) { nx = dx / d; ny = dy / d } else { nx = 1.0f; ny = 0.0f }
        cI[c] = i; cJ[c] = j; cNx[c] = nx; cNy[c] = ny; cRR[c] = rr
        // Касание с клеткой кости: такие контакты пересчитываются перед решением, см. countBoneContacts.
        val bo = boneOf
        cBone[c] = bo != null && (bo[i] >= 0 || bo[j] >= 0)
        cFixed[c] = contactKind(i, j)
        // Скорость сближения снимается ДО позиционного решателя: именно она задаёт
        // отскок. Возьми её после — и энергия появится из воздуха.
        cVn[c] = (vx[i] - vx[j]) * nx + (vy[i] - vy[j]) * ny
        cLam[c] = 0.0f
        cLamTot[c] = if (optionXpbdWarmStart || optionAblegacy) lam.getOrDefault(pairKey(i, j), 0.0f) else 0.0f
        cLamInit[c] = -1.0f
    }

    /**
     * Подготовка подшага: сетка, CCD, список контактов. Вызывается ПОСЛЕ integrate
     * и ДО позиционных ограничений.
     */
    fun prepare(
        px: FloatArray, py: FloatArray,
        qx: FloatArray, qy: FloatArray,
        vx: FloatArray, vy: FloatArray,
        invMass: FloatArray,
        continuing: Boolean = false,
    ) {
        lastInvMass = invMass
        if (continuing) passCache.save(cN, cI, cJ, cLamTot, cLamInit, cVn)
        // Перенос множителя: таблица каждый подшаг собирается заново из контактов
        // прошлого подшага. Пара, выскочившая из радиуса, в неё просто не попадёт —
        // протухший множитель не доживёт до следующего касания.
        if (!optionAblegacy) lam.clear()
        if (optionXpbdWarmStart && !optionAblegacy) for (c in 0 until cN) if (cLamTot[c] > 0.0f) lam[pairKey(cI[c], cJ[c])] = cLamTot[c]
        bpCalls++
        dbgBeforePairs?.invoke()
        // СПИСОК ПАР ОБНОВЛЯЕТСЯ КАЖДЫЙ ПОДШАГ (закон 01.12.2026). Прежде — раз в два подшага, в расчёте, что за подшаг
        // вершина сдвигается намного меньше полузапаса; поправки связей растущего тела двигают её быстрее, и на нечётном
        // подшаге касание пропадало — смотря по истории привязок, а у острова она своя: острова и «весь мир» расходились
        // (каталог роста, 6 сцен из 983; vo-0/stroke-p4, тик 302 — пара 619–642 сблизилась на 0.018 за подшаг). Пропуск
        // решался ещё и по общей версии структуры мира — событие одного тела меняло расписание всем. Обновление без
        // уехавших вершин — один проход по подвижным (updateCandidates выходит сразу). Задетые событием (pending) —
        // в том же обновлении.
        // Разбор (01.12.2026): сколько из «подготовки касаний» — широкая фаза; только при таймерах стадий (dbgTimeOn).
        val t0 = if (dbgTimeOn) System.nanoTime() else 0L
        updateCandidates(px, py, qx, qy, invMass)
        if (t0 != 0L) dbgBroadNs += System.nanoTime() - t0
        if (optionBpCheck) checkPairsComplete(px, py, invMass)
        dbgBeforeCcd?.invoke()
        if (fusedPrepareAllowed(continuing)) { prepareFused(px, py, qx, qy, vx, vy, invMass); return }
        ccdClamp(px, py, qx, qy, invMass)
        if (lastToiClamps > 0) {
            refreshAfterCcd(px, py, qx, qy, invMass)
            if (optionBpCheck) checkPairsComplete(px, py, invMass)
        }
        // Обновление контактов не должно повторять разрушение контура. Для
        // дополнительных проверок пробоя у стенда есть отдельный RB_PIERCE_ITER.
        if (optionPierceTear && !continuing) findPierce(px, py, qx, qy)
        buildContacts(px, py, vx, vy, continuing)
    }

    private var parallelPrepare: ParallelPrepare? = null

    /** Условия всех трёх параллельных проходов сразу (ccdClamp, findPierce, buildContacts), и список пар у них один. */
    private fun fusedPrepareAllowed(continuing: Boolean): Boolean {
        val w = workers
        return !continuing && optionPierceTear && w != null && w.count > 1 && nearA === pairA && nearN == pairN &&
            pairN >= PARALLEL_PAIRS_MIN && pierceWatch < 0 && bndStart.size >= n + 1 && organismOf != null
    }

    /**
     * CCD, ПРОБОЙ И СБОРКА КОНТАКТОВ ОДНОЙ ЗАДАЧЕЙ ПО КУСКАМ ПАР (ParallelPrepare) — побитово то же, что ccdClamp,
     * findPierce и buildContacts подряд. Пока CCD не нашёл удара, позиции не меняются, и пробой с касаниями,
     * посчитанные до тела CCD, — ровно те, что после него; тело CCD (ccdPair) идёт здесь по найденным парам в
     * порядке пар, как в ccdClamp. Удар — 3 подшага из 3200 (замер 10.11, 34 червя): тогда CCD доделывается, а
     * пробой и сборка считаются заново прежним путём.
     */
    private fun prepareFused(px: FloatArray, py: FloatArray, qx: FloatArray, qy: FloatArray,
                             vx: FloatArray, vy: FloatArray, invMass: FloatArray) {
        lastToiClamps = 0
        startDeep.clear()
        val w = workers!!
        val pp = parallelPrepare ?: ParallelPrepare(this, w.count).also { parallelPrepare = it }
        pp.scan(w, px, py, qx, qy, vx, vy, invMass, organismOf!!)
        var hit = false
        for (k in 0 until pp.chunks) {
            val list = pp.ccdFound(k)
            for (x in 0 until pp.ccdCount(k)) hit = ccdPair(list[x], hit, px, py, qx, qy, invMass)
        }
        if (hit) {
            finishCcd(px, py, qx, qy, invMass)
            if (lastToiClamps > 0) {
                refreshAfterCcd(px, py, qx, qy, invMass)
                if (optionBpCheck) checkPairsComplete(px, py, invMass)
            }
            findPierce(px, py, qx, qy)
            buildContacts(px, py, vx, vy, false)
            return
        }
        for (k in 0 until pp.chunks) addPierces(pp.pierces(k))
        pwPairs = 0; pwEdges = 0; pwEndedIn = 0; pwWasIn = 0; pwOffEnd = 0; pwHits = 0
        cN = pp.writeContacts(w)
        lastContacts = cN
    }

    /**
     * Позиционное разрешение. Жёсткое (податливость ноль): проникать граница не должна.
     * Ставится ПОСЛЕ projectBone — иначе проекция кости затрёт результат, и кость
     * будет проходить сквозь тело.
     */
    /**
     * КОНТАКТ НА ЖЁСТКОЙ КОСТИ РЕШАЕТСЯ КАК КОНТАКТ ТВЁРДОГО ТЕЛА.
     *
     * Иначе контакт вдевятеро слабее нужного, и это арифметика, а не ощущение.
     * Поправка считается по invMass ОДНОЙ клетки, а projectBone на следующем
     * подшаге подгоняет весь кластер под жёсткую позу: от поправки в каждой клетке
     * остаётся примерно k/N, где k это число касающихся клеток, а N размер
     * кластера. При десяти касаниях на девяносто клеток теряется девять десятых.
     *
     * Наблюдалось это на телах ЦЕЛИКОМ ИЗ КОСТИ: одиночный таран проходил чисто,
     * а после четырёх подряд тела начинали проваливаться друг в друга — 2.38 связи
     * насквозь при проникновении 0.871. У мягкой ткани такого нет, потому что там
     * ответом служит разрыв, а кость порваться не может.
     *
     * Правильно — считать сопротивление ВСЕГО кластера. Сила в точке на расстоянии
     * r от центра тела ещё и крутит, поэтому эффективная обратная масса вдоль
     * нормали равна 1/M + (r x n)^2/I. Поправка после этого разносится по кластеру
     * жёстко: поступательная часть всем поровну, вращательная по радиусу. Поза при
     * этом не нарушается, и проекции нечего исправлять.
     *
     * Зовётся каждый подшаг перед решателем: центр и момент инерции меняются с
     * движением тела, а кластеров десятки, так что это дёшево.
     */
    fun updateBones(px: FloatArray, py: FloatArray, invMass: FloatArray,
                    boneOfArg: IntArray?, ids: Array<IntArray>) {
        boneOf = boneOfArg
        boneIds = ids
        if (boneOfArg == null || ids.isEmpty()) return
        if (boneM.size != ids.size) {
            boneM = FloatArray(ids.size); boneCx = FloatArray(ids.size)
            boneCy = FloatArray(ids.size); boneI = FloatArray(ids.size)
        }
        // Даже разошедшийся контакт может нести заявку из начала подшага.
        // При первой подготовке boneM ещё пуст: без неё кость ошибочно погибнет.
        if (cN == 0 && startDeep.count == 0) return
        // Копия острова (IslandRun.kt) считает только свои кости: чужие пишет их остров или мир, и касаний с ними нет.
        val own = islandBones
        if (own != null) { for (x in islandBoneFrom until islandBoneTo) updateBone(own[x], px, py, invMass); return }
        val w = workers
        if (w != null && w.count > 1 && ids.size >= 64) {
            // Кластеры независимы: у каждого свои масса, центр и момент. См. ParallelBones.
            (parallelBones ?: ParallelBones(this, w.count).also { parallelBones = it }).run(w, ids.size, px, py, invMass)
            return
        }
        for (b in ids.indices) updateBone(b, px, py, invMass)
    }

    /** Масса, центр и момент инерции кластера [b]. */
    internal fun updateBone(b: Int, px: FloatArray, py: FloatArray, invMass: FloatArray) {
        val ids = boneIds
        // Только включённые клетки кости: клетку, которую клиент ещё не сделал костью (boneOf -1),
        // кость не несёт. У стенда все клетки кости включены — те же биты.
        val bo = boneOf!!
        var m = 0.0f; var cx = 0.0f; var cy = 0.0f
        for (k in ids[b]) {
            if (invMass[k] <= 0.0f || bo[k] != b) continue
            val w = 1.0f / invMass[k]
            m += w; cx += w * px[k]; cy += w * py[k]
        }
        boneM[b] = m
        if (m <= 0.0f) { boneI[b] = 0.0f; return }
        cx /= m; cy /= m
        boneCx[b] = cx; boneCy[b] = cy
        var inert = 0.0f
        for (k in ids[b]) {
            if (invMass[k] <= 0.0f || bo[k] != b) continue
            val rx = px[k] - cx; val ry = py[k] - cy
            inert += (rx * rx + ry * ry) / invMass[k]
        }
        boneI[b] = inert
    }

    /** Эффективная обратная масса точки i вдоль нормали, с учётом жёсткой кости. */
    private fun effInvMass(i: Int, nx: Float, ny: Float, px: FloatArray, py: FloatArray,
                           invMass: FloatArray): Float {
        val bo = boneOf ?: return invMass[i]
        val b = bo[i]
        if (b < 0 || b >= boneM.size || boneM[b] <= 0.0f) return invMass[i]
        val rx = px[i] - boneCx[b]; val ry = py[i] - boneCy[b]
        val rn = rx * ny - ry * nx
        val rot = if (boneI[b] > boneM[b] * minBoneArm2) rn * rn / boneI[b] else 0.0f
        return 1.0f / boneM[b] + rot
    }

    /**
     * То же для ПОЗИЦИОННОГО прохода: масса кости поделена между её касаниями с ОДНИМ И ТЕМ ЖЕ СОСЕДОМ.
     *
     * Позиционный проход — Якоби: поправки всех контактов считаются по одним и тем же положениям и
     * потом складываются. Частице это почти не вредит, у неё с каждым соседом одно касание. А кость —
     * одно твёрдое тело на все свои клетки: когда две кости сходятся торцами в восемь клеток, каждое
     * из восьми касаний считает, что развести кости должно оно одно и целиком, и кости разлетаются в
     * восемь раз дальше нужного. updateVelocities делает из лишнего сдвига скорость.
     * Тест BoneContactAnalyticTest 16.11.2026: кости с торцом в 8 клеток, касание на 0.15 связи за тик —
     * энергия пары вырастала в 3.65 раза; стенд free/hit/plates-plates/tap — в 1.74; стенд
     * press/bricks (костные тела под поршнем) — в 30 тысяч раз.
     *
     * Лекарство — деление массы (mass splitting): у кости с z касаниями с этим соседом обратная масса
     * в каждом из них считается в z раз больше, то есть на касание приходится 1/z её массы. Сумма
     * поправок z одинаковых касаний тогда ровно равна поправке одного. Мягкой клетке, упёршейся в
     * кость, это не мешает: её собственная доля поправки от деления массы кости только растёт.
     *
     * ПОЧЕМУ ПО СОСЕДУ, А НЕ ПО ВСЕЙ КОСТИ. Первая версия делила массу кости на ВСЕ её касания. У кости,
     * зажатой в толпе, касаний дюжина с четырёх сторон, и каждое получало двенадцатую долю поправки:
     * касания разных сторон друг другу не помогают, и кости под поршнем вязли друг в друге (тот же
     * стенд press/bricks: клетки в чужой ткани 2215 тиков против 606). Сосед — другая кость, организм
     * мягкой клетки или неподвижные частицы разом (рельеф и стенка): его касания толкают кость в
     * одну сторону, их и надо делить.
     *
     * Отскок (solveRestitution) делит массу кости так же: иначе первое по списку касание брало на себя
     * весь удар, и кость закручивало в сторону, которую решал порядок клеток в памяти.
     *
     * [other] — вторая частица контакта.
     */
    private fun effInvMassSplit(i: Int, other: Int, nx: Float, ny: Float, px: FloatArray, py: FloatArray,
                                invMass: FloatArray): Float {
        val bo = boneOf ?: return invMass[i]
        val b = bo[i]
        if (b < 0 || b >= boneM.size || boneM[b] <= 0.0f) return invMass[i]
        val rx = px[i] - boneCx[b]; val ry = py[i] - boneCy[b]
        val rn = rx * ny - ry * nx
        val rot = if (boneI[b] > boneM[b] * minBoneArm2) rn * rn / boneI[b] else 0.0f
        val z = boneTouchCount(boneTouchKey(b, other, invMass))
        return if (z > 1) (1.0f / boneM[b] + rot) * z else 1.0f / boneM[b] + rot
    }

    /** Есть ли у контакта клетка кости (по составу костей на момент записи контакта). */
    internal var cBone = BooleanArray(4096)

    /**
     * КАСАНИЕ С НЕПОДВИЖНЫМ — ЖЁСТКОЕ, С ДЕЛЕНИЕМ МАССЫ И В НЕСКОЛЬКО ПРОХОДОВ (17.11.2026).
     *
     * Обычный контакт мягкий: снимает 0.8 перекрытия за подшаг (CONTACT_OMEGA_PAIR), один проход,
     * толчки всех касаний клетки складываются. О рельеф и стенку этого мало. Тело, налетевшее на
     * стену, вдавливает переднюю клетку в ряд её частиц: мягкое касание не успевает её остановить,
     * центр клетки заходит в чужой радиус, клетка гибнет (killDepth) или проходит ряд насквозь и
     * остаётся в рельефе. Сверка с эталонным решателем: простой решатель с жёстким касанием на том
     * же шаге проходит эти сцены без гибели.
     *
     * Закон для пары «клетка — неподвижная частица» (рельеф, стенка, закреплённая клетка):
     *  - перекрытие снимается почти целиком за проход (FIXED_CONTACT_OMEGA: 64/65);
     *  - масса клетки делится между её упорами: у клетки, упёршейся в z частиц рельефа, каждое
     *    касание берёт 1/z поправки, сумма не перелетает (без деления жёсткое касание толкает в z
     *    раз сильнее нужного — см. «отвергнуто» ниже);
     *  - проходов FIXED_CONTACT_SWEEPS: деление массы недобирает, повтор добирает;
     *  - рельеф не выстреливает (fixedRestitution): пара, которую упор в этом подшаге толкал,
     *    выходит из него со скоростью расхождения ровно положенной — доли отскока, а если она и
     *    так расходилась, то прежней. Иначе снятое разом перекрытие становится скоростью
     *    «перекрытие / подшаг» (в опыте энергия росла в 5 сценах вместо одной).
     * Растущая клетка (killImmune) упирается по-старому, мягко: её касание и так особое (плавный
     * старт, неуязвимость), а тело, растущее в стену, старый закон отталкивает от стены, жёсткий
     * же оставляет вплотную, и оно врастает в неё (клетко-тиков в рельефе вдвое больше).
     *
     * Упоры решаются отдельно, после остальных контактов, всегда в одном потоке
     * (solveFixedContacts): их мало, а расчёт остальных остаётся тем же при любом числе воркеров.
     * Первый проход упоров вместе с остальными контактами пробовался: на сцене роста в коридоре
     * (grow/corridor/disc5/slow) итог тот же до последнего знака, выигрыша нет.
     *
     * ЗАМЕР 17.11.2026, каталог стендов на ровной решётке, 7993 сцены (standsCheck -Pvary=base),
     * было → стало; подробно — docs/physics/reference.md, находка 13. Удары тел о рельеф и рамку
     * (1757 сцен): порвано связей 70.5 → 63.0 тысячи, погибло клеток 23.9 → 21.5 тысячи, клетко-тиков
     * в рельефе 718 → 168 тысяч. Оборотная сторона: клеток в своей ткани там же на 6% больше — стенка
     * перестала уступать, и ткань сминается в себя.
     *
     * ЦЕНА (standsPerf 17.11.2026, медиана тика в мс при 1 и при 8 воркерах, было → стало): пещера
     * со столбами 15.57 → 15.59 и 3.95 → 4.29; набитая полость 79.4 → 80.0 и 25.6 → 27.9; в сценах
     * без рельефа разницы нет. В один поток — в пределах шума; на восьми воркерах до 9% там, где
     * упоров много: их проходы идут в одном потоке.
     *
     * ОТВЕРГНУТО тем же замером (тараны и сетка ударов, 596 сцен; было: разрушение 65 сцен,
     * проникновение 68):
     *  - то же жёсткое касание между телами и внутри тела разом: разрушение 71, проникновение 83; на
     *    мышцах клетко-тиков в своей ткани +71% и дрожи больше (28 → 42 сцены). Мерилось до потолка
     *    тяги мышцы; внутри тела закон позже принят отдельно — см. ниже;
     *  - просто жёстче, без деления массы (CT_OMEGA_PAIR 4 и 8): разрушение 87 и 99;
     *  - выключить пробой ребра (CT_PIERCE=0): разрушение 40, но по всему каталогу клетко-тиков в
     *    чужой ткани в 8.8 раза больше (101 тысяча → 895);
     *  - вместо разрыва пробитого ребра выталкивать клетку наружу без скорости: разрушение 60,
     *    сцен с клетками в чужой ткани 116 вместо 17;
     *  - деление массы упоров «по направлениям» и вариант без деления: рост в стену не лечат, а
     *    без деления пропадает и выигрыш по разрушению.
     *
     * КАСАНИЕ КЛЕТОК ОДНОГО ОРГАНИЗМА НЕ ВЫСТРЕЛИВАЕТ (17.11.2026, вторая часть).
     *
     * Разбор причин гибели по всему каталогу (стенды, KillCauses; 7993 сцены): о клетку СВОЕГО тела
     * гибнет 71% погибших клеток, о чужое тело 19%, о неподвижное 10%. Смятая ударом или мышцей
     * ткань упирается сама в себя: две не связанные клетки одного тела перекрываются, касание
     * снимает 0.8 перекрытия за подшаг, и снятое целиком становится скоростью «перекрытие / подшаг».
     * Ткань разбрасывает, она разбалтывается, и следующий заход сминает её глубже — до гибели:
     * центр заходит в радиус соседки, обе гибнут. Дальше гибель идёт цепью: связь контура, сжатая
     * до LINK_CRUSH_RATIO, рвётся, и её клетки становятся парой касания уже на глубине гибели;
     * смерть клетки вскрывает внутренние клетки, к которым правило гибели до того не применялось
     * (касаются только граничные) — половина всех погибших клеток каталога гибнет «глубоко уже к
     * началу подшага». Смятая ткань сама не расправляется: гибель — единственное, что её убирает,
     * поэтому ослаблять правило гибели нельзя (см. «отвергнуто»); лечить надо то, что её сминает.
     *
     * Закон. Положения пары клеток одного организма (BodyState.organismOf) решаются прежним мягким
     * законом, в общем проходе. Но если касание в этом подшаге пару толкало, её скорость расхождения
     * приводится к положенной — доле отскока, если пара сближалась, и прежней, если расходилась
     * (solveRestitution): снятое перекрытие в скорость не превращается. Импульс пары сохраняется:
     * поправка скорости равна и противоположна у двух клеток. Растущая клетка — по-старому. Между
     * клетками РАЗНЫХ организмов закон прежний: там выстрел — известный закон «0.8 перекрытия за
     * подшаг» (docs/physics/reference.md, находка 10).
     *
     * ЗАМЕР, тот же каталог, было → стало: сцен прошло 6035 → 6076; с разрушением 948 → 845
     * (появилось в 35, ушло из 138); порвано связей 1.13 → 1.09 млн, погибло клеток 366 → 354 тысячи.
     * Мышечные семейства (759 сцен): разрушение 152 → 117; удары о рельеф (1663): 263 → 245; тараны
     * двух тел (1143): 118 → 101. Клетки в чужой ткани 139 → 135 сцен, проход сквозь ткань 177 → 168.
     * ОБОРОТНАЯ СТОРОНА: сцен с проникновением 1053 → 1079 (появилось в 119, из них в 58 раньше было
     * разрушение; ушло из 93): клетки в своей ткани 638 → 652, вывернутые треугольники 420 → 436,
     * вход в рельеф 248 → 254. Ткань, которая раньше гибла, теперь жива и видна правилам смятой.
     *
     * ЦЕНА (standsPerf 17.11.2026, замеры подряд «закон выключен — закон включён», медиана тика в мс):
     * сцены обычной игры — 22.92 → 22.84 в один поток и 6.21 → 6.35 на восьми воркерах (+2%); хуже
     * всего «большие и малые вместе» на восьми воркерах, 4.14 → 4.60 (+11%), и тела, разбитые в
     * обломки, 12.22 → 13.07 в один поток (+7%). Работа — в общем проходе отскока: у толкавшей пары
     * своего организма читаются два положения и считается корень, как у сближавшейся пары.
     *
     * КАК ПРИШЛИ К ЭТОМУ ВИДУ (все варианты — тот же каталог; цена — standsPerf, сцены обычной игры,
     * один поток и восемь воркеров):
     *  - пары своего организма как упоры — жёстко, отдельным проходом, с гашением выстрела:
     *    разрушение 868, проникновение 1084, цена +29% и +70%;
     *  - жёстко и с делением массы в общем проходе, без гашения выстрела: червь 20×4, шесть раз
     *    сжатый и растянутый, растягивается вдвое и теряет 18 клеток из 80 — хуже прежнего;
     *  - мягко, гашение выстрела отдельным проходом по четыре обхода: разрушение 870,
     *    проникновение 1072, цена +10% и +25%;
     *  - мягко, гашение выстрела в общем проходе отскока, один обход (стоит сейчас): разрушение
     *    845, проникновение 1079. Польза — в гашении выстрела, а не в жёсткости касания.
     *
     * ОТВЕРГНУТО замером 17.11.2026 (весь каталог; было: разрушение 948 сцен, проникновение 1053):
     *  - судить гибель «центр в чужом радиусе» после решения касаний, а не по положению до него:
     *    разрушение 743, проникновение 1414 (клетко-тиков в своей ткани +48%, в чужой вдвое);
     *  - то же только для пар своего организма при жёстком касании: разрушение 817, проникновение 1162;
     *  - судить пробой ребра после решения касаний: разрушение 939, проникновение 1078 — ничего;
     *  - отсрочка гибели клетки, только что ставшей граничной, на 5 тиков: разрушение 806,
     *    проникновение 1353, клетко-тиков в своей ткани вчетверо больше.
     *
     * Вид контакта (KIND_*): 0 — обычный; 1 — упор в неподвижное; 2 — упор, который в этом подшаге
     * толкал; 3 — пара клеток одного организма; 4 — такая пара, которую касание в этом подшаге
     * толкало. Байт на контакт, читается подряд по номеру контакта.
     */
    internal var cFixed = ByteArray(4096)
    /** Номера упоров этого подшага — по возрастанию номера контакта, и сколько их (до отскока; он список сжимает). */
    private var fixedList = IntArray(256)
    private var fixedN = 0
    /** Идёт проход по упорам (solveFixedContacts) и его номер: по ним solveContactPair выбирает закон. */
    private var solvingFixed = false
    private var fixedSweepNow = 0

    /**
     * Вид контакта пары (см. cFixed): упор — один из двух неподвижен; свой — обе клетки одного
     * организма; иначе обычный. Растущая клетка касается по-старому. Пишется при записи контакта.
     * Организм — связная компонента графа связей на момент последней пересборки
     * (BodyState.organismOf): куски порванного тела до пересборки — один организм.
     */
    private fun contactKind(i: Int, j: Int): Byte {
        val w = lastInvMass ?: return KIND_SOFT
        if (killImmune(i, j)) return KIND_SOFT
        if (w[i] <= 0.0f || w[j] <= 0.0f) return KIND_FIXED
        val org = organismOf ?: return KIND_SOFT
        return if (org[i] == org[j]) KIND_OWN else KIND_SOFT
    }

    // Счёт касаний по паре «кость — сосед»: открытая адресация, поколение вместо очистки. В таблице
    // только контакты с костью этого подшага — сотни записей, килобайты; в кэше целиком.
    private var btKeys = LongArray(256)
    private var btVals = IntArray(256)
    private var btStamp = IntArray(256)
    private var btGen = 0
    private var btUsed = 0

    /** Ключ пары: кость [b] и сосед частицы [other] — её кость, все неподвижные разом или её организм. */
    private fun boneTouchKey(b: Int, other: Int, invMass: FloatArray): Long {
        val ob = boneIdx(other)
        val partner = if (ob >= 0) ob else if (invMass[other] <= 0.0f) -2 else -3 - (organismOf?.get(other) ?: other)
        return (b.toLong() shl 32) or (partner.toLong() and 0xFFFFFFFFL)
    }

    private fun btSlot(key: Long): Int {
        val mask = btKeys.size - 1
        var h = ((key * -7046029254386353131L) ushr 40).toInt() and mask
        while (btStamp[h] == btGen && btKeys[h] != key) h = (h + 1) and mask
        return h
    }

    private fun boneTouchCount(key: Long): Int {
        val h = btSlot(key)
        return if (btStamp[h] == btGen) btVals[h] else 0
    }

    private fun bumpBoneTouch(key: Long) {
        if (btUsed * 2 >= btKeys.size) growBoneTouch()
        val h = btSlot(key)
        if (btStamp[h] != btGen) { btStamp[h] = btGen; btKeys[h] = key; btVals[h] = 0; btUsed++ }
        btVals[h]++
    }

    private fun growBoneTouch() {
        val keys = btKeys; val vals = btVals; val stamp = btStamp; val gen = btGen
        btKeys = LongArray(keys.size * 2); btVals = IntArray(keys.size * 2); btStamp = IntArray(keys.size * 2)
        btGen = 1; btUsed = 0
        for (s in keys.indices) if (stamp[s] == gen) {
            val h = btSlot(keys[s])
            btStamp[h] = btGen; btKeys[h] = keys[s]; btVals[h] = vals[s]; btUsed++
        }
    }

    /**
     * Счёт перекрытых касаний по парам «кость — сосед» — перед позиционным проходом, в одном потоке.
     * Проход идёт по байту на контакт; частицы читаются только у контактов с костью, а их единицы.
     * Цена на мир без костей в контактах — чтение массива пометок. Решение читает таблицу, не меняя
     * её, поэтому воркерам (ParallelContactSolve) она безопасна.
     */
    private fun countBoneContacts(px: FloatArray, py: FloatArray, invMass: FloatArray) {
        // Новое поколение — пустая таблица; раз в два миллиарда подшагов метки обнуляются явно.
        if (btGen == Int.MAX_VALUE) { java.util.Arrays.fill(btStamp, 0); btGen = 0 }
        btGen++; btUsed = 0
        if (boneOf == null || boneM.isEmpty()) return
        for (c in 0 until cN) {
            if (!cBone[c]) continue
            val i = cI[c]; val j = cJ[c]
            val dx = px[i] - px[j]; val dy = py[i] - py[j]
            val rr = cRR[c]
            if (dx * dx + dy * dy >= rr * rr) continue
            val bi = boneIdx(i); val bj = boneIdx(j)
            if (bi >= 0) bumpBoneTouch(boneTouchKey(bi, j, invMass))
            if (bj >= 0) bumpBoneTouch(boneTouchKey(bj, i, invMass))
        }
    }

    private var rigidBatch = RigidContactBatch(SPIN_MIN_ARM * meanLink)
    /** Квадрат наименьшего радиуса инерции кости, у которого есть поворот (SPIN_MIN_ARM). */
    internal val minBoneArm2 = (SPIN_MIN_ARM * meanLink) * (SPIN_MIN_ARM * meanLink)

    /**
     * КОНТАКТ КАК СИЛА: пружина, демпфер и трение. Один канал вместо трёх.
     *
     * ЗАЧЕМ ЭТО ЗАМЕНИЛО ЖЁСТКУЮ ПРОЕКЦИЮ. Раньше контакт состоял из трёх
     * несогласованных частей: жёсткая позиционная проекция, отдельный скоростной
     * отскок и отдельное разгребание проникновения. У такой связки нет функции
     * энергии, то есть нет величины, обязанной убывать, и потому нет и покоя.
     * В набитой ёмкости это давало вечное дрожание, и ни одна локальная поправка
     * его не снимала — перепробовано пять штук, все описаны в истории правок.
     *
     * У пружины с демпфером функция энергии есть: кинетическая плюс k*d*d/2.
     * Пружина её только перекладывает, демпфер и трение только отнимают, а
     * отсечение по нулю запрещает притяжение. Значит куча ОБЯЗАНА осесть.
     *
     * КАК ЗАДАНЫ КОЭФФИЦИЕНТЫ. Не в ньютонах на метр, а через собственную частоту
     * пары, потому что только она и определяет устойчивость явной схемы. Для
     * приведённой массы mu = 1/w жёсткость k = mu*omega^2, демпфер c = 2*z*mu*omega.
     * В коде хранится безразмерное произведение omega*h, и тогда изменение
     * ПЕРЕКРЫТИЯ за подшаг выходит без единиц вовсе:
     *
     *      w * dl = (omega*h)^2 * d  -  2*z*(omega*h) * h*vn
     *
     * Отсюда сразу читаются оба предела. Устойчивость явной схемы требует
     * omega*h < 2. Максимальное перекрытие на ударе со скоростью v равно v/omega,
     * то есть жёсткость выбирается не на глаз, а из допустимого продавливания.
     *
     * ОТСКОК ЗДЕСЬ НЕ ОТДЕЛЬНАЯ СТАДИЯ, а следствие затухания:
     *
     *      e = exp(-z*pi/sqrt(1 - z*z))
     *
     * При z = 0.59 это даёт e = 0.1, прежнее значение CONTACT_RESTITUTION.
     *
     * ПОЧЕМУ СИЛА ПРИКЛАДЫВАЕТСЯ К ПОЗИЦИЯМ, А НЕ К СКОРОСТЯМ. Решатель тела
     * позиционный, и updateVelocities всё равно пересчитает скорости из позиций
     * как (px - prevX)/h. Поэтому сдвиг w*F*h^2 — это ровно полушаговый Эйлер,
     * записанный в тех единицах, в которых работает остальной решатель, и
     * скорость из него получится сама. Так же здесь сделана и гравитация.
     */
    /**
     * [scale] — доля силы, прикладываемая за один заход общего цикла.
     *
     * Связи это ПРОЕКЦИИ: повторение их сближает к решению. Контакт это СИЛА: повторив
     * её K раз, получишь силу в K раз больше. Замер на решётке подтвердил прямо —
     * скорость росла 0.096, 0.25, 0.92, 6.25 при одном, двух, четырёх и восьми
     * заходах. Поэтому за заход прикладывается 1/K силы, и сумма за подшаг остаётся
     * прежней, но связи успевают ответить между заходами.
     */
    fun solveContacts(
        px: FloatArray, py: FloatArray, vx: FloatArray, vy: FloatArray,
        invMass: FloatArray, h: Float, scale: Float = 1.0f,
        /**
         * Прикладывать силу к СКОРОСТИ, а не к позициям.
         *
         * Это и есть лекарство от вечной дрожи нагруженного контакта. Сила, попавшая
         * в позиции ПОСЛЕ проекций, до конца подшага никем не исправляется и целиком
         * уходит в скорость: updateVelocities считает (px - prevX) / h. Замер на
         * решётке 10x10 в покое: 0.0956 клетки за тик и ровно столько же через
         * тысячу двести тиков, то есть предельный цикл, а не затухание.
         *
         * Приложенная к скорости ДО интегрирования, она ведёт себя как гравитация:
         * шаг сдвигает клетку, связи в том же подшаге возвращают её назад, и
         * восстановленная скорость выходит нулём. Равновесие становится настоящим.
         */
        toVelocity: Boolean = false,
    ) {
        this.toVelocity = toVelocity
        this.velH = h
        pass++
        frcN = 0
        damage.clear()
        // updateBones уже выполнен: кость сохраняется, её мягкий партнёр —
        // нет, как и при глубоком перекрытии в конечной позиции.
        if (killOnDeep) for (k in 0 until startDeep.count) {
            val v = startDeep.ids[k]
            if (boneIdx(v) < 0) addKill(v)
        }
        // СКОЛЬКО КОНТАКТОВ У КЛЕТКИ — считается отдельным проходом, до сил.
        // Зачем, см. деление в основном цикле ниже. Нужно только силовой ветке: при
        // XPBD делитель не читается, а пометки addForce сверяет уже со следующим pass.
        if (!XPBD) for (c in 0 until cN) {
            val i = cI[c]; val j = cJ[c]
            val dx = px[i] - px[j]; val dy = py[i] - py[j]
            val rr = cRR[c]
            if (dx * dx + dy * dy >= rr * rr) continue
            bumpZ(i); bumpZ(j)
        }
        pass++
        // НАПРАВЛЕНИЕ ОБХОДА КОНТАКТОВ ЧЕРЕДУЕТСЯ — по той же причине, что и у связей,
        // см. SWEEP_FLIP в DemoSession. Список решается Гауссом-Зейделем, поэтому первая
        // пара всегда получает нетронутую геометрию, а последняя — уже исправленную, и
        // перекос копится в одну сторону. У связей это крутило тело, здесь — трясёт кучу.
        if (optionCtSweepFlip) ctBackwards = !ctBackwards
        // Сколько касаний у каждой кости с каждым её соседом — до решения: по ним делится её масса. См. effInvMassSplit.
        countBoneContacts(px, py, invMass)
        val workersNow = workers
        // Разбор одной пары и старый контакт (ablegacy) пишут общие поля — только в одном потоке.
        if (XPBD && workersNow != null && workersNow.count > 1 && cN >= PARALLEL_SOLVE_MIN && dbgPair < 0 && !optionAblegacy) {
            (parallelSolve ?: ParallelContactSolve(this, workersNow.count).also { parallelSolve = it })
                .run(workersNow, px, py, vx, vy, invMass, h)
        } else {
            val step = if (ctBackwards) -1 else 1
            var cc0 = if (ctBackwards) cN - 1 else 0
            var left = cN
            val sink = parallelSolveSerial
            sink.reset()
            while (left > 0) {
                left--
                val c = cc0
                cc0 += step
                if (solveContactPair(c, px, py, vx, vy, invMass, h, scale, sink)) {
                    addForce(cI[c], cAx[c], cAy[c], sink.wi)
                    addForce(cJ[c], -cAx[c], -cAy[c], sink.wj)
                }
            }
            addSolved(sink)
            applyForces(px, py, invMass, vx, vy)
        }
        fixedN = 0
        if (XPBD && !toVelocity) solveFixedContacts(px, py, vx, vy, invMass, h, scale)
    }

    /**
     * Упоры в неподвижное — после остальных контактов, в одном потоке. Закон — у [cFixed].
     * Цена: проход по байтам вида контакта (подряд), а при упорах — до FIXED_CONTACT_SWEEPS
     * проходов только по ним.
     */
    private fun solveFixedContacts(px: FloatArray, py: FloatArray, vx: FloatArray, vy: FloatArray,
                                   invMass: FloatArray, h: Float, scale: Float) {
        var m = 0
        for (c in 0 until cN) {
            if (cFixed[c] != KIND_FIXED) continue
            if (m == fixedList.size) fixedList = fixedList.copyOf(m * 2)
            fixedList[m++] = c
        }
        fixedN = m
        if (m == 0) return
        val sink = parallelSolveSerial
        sink.reset()
        solvingFixed = true
        for (sweep in 0 until FIXED_CONTACT_SWEEPS) {
            fixedSweepNow = sweep
            // Сколько упоров у клетки сейчас — по ним делится её масса (zOf). Перекрытие считается той
            // же арифметикой, что в solveContactPair: zOf не сверяет метку, и пара, которую решение
            // сочтёт перекрытой, а счёт — нет (разница в последнем знаке), прочла бы число из
            // прошлого прохода.
            pass++
            for (k in 0 until m) {
                val c = fixedList[k]
                val i = cI[c]; val j = cJ[c]
                val dx = px[i] - px[j]; val dy = py[i] - py[j]
                val d = sqrt(dx * dx + dy * dy)
                val cc = if (d < 1e-12f) -cRR[c] else d - cRR[c]
                if (cc >= 0) continue
                bumpZ(i); bumpZ(j)
            }
            pass++
            frcN = 0
            var moved = false
            for (k in 0 until m) {
                val c = fixedList[k]
                if (solveContactPair(c, px, py, vx, vy, invMass, h, scale, sink)) {
                    addForce(cI[c], cAx[c], cAy[c], sink.wi)
                    addForce(cJ[c], -cAx[c], -cAy[c], sink.wj)
                    moved = true
                }
            }
            // Никого не сдвинули — сошлось.
            if (!moved) break
            applyForces(px, py, invMass, vx, vy, fixedList, m)
        }
        solvingFixed = false
        fixedSweepNow = 0
        addSolved(sink)
    }

    private var parallelSolve: ParallelContactSolve? = null
    /** Итог обхода в одном потоке; имя с parallel — черновик, в сверки снимка не входит (SnapshotCheck.skip). */
    private var parallelSolveSerial = ContactSolveSink()

    /** Заявки на смерть и счётчики куска — в общие, в порядке обхода. */
    internal fun addSolved(sink: ContactSolveSink) {
        for (k in 0 until sink.killN) addKill(sink.kills[k])
        attractN += sink.attract
        impulseAccum += sink.impulse
    }

    /** Потолок поправки контакта за подшаг в единицах мира. */
    internal val forceCapPerSubstep: Float get() = contactMaxStep * meanLink

    /** Сила в клетку жёсткой кости идёт в общий кластер (applyForces, четвёртый шаг). */
    internal val rigidForcesApply: Boolean get() = !toVelocity && boneOf != null

    /** [order] — (ранг первого касания << 32) | клетка, по возрастанию: порядок frcList в одном потоке. */
    internal fun applyRigidForces(order: LongArray, count: Int, px: FloatArray, py: FloatArray, invMass: FloatArray) {
        rigidBatch.begin(boneM.size)
        for (k in 0 until count) {
            val i = order[k].toInt()
            val ax = frcX[i]; val ay = frcY[i]
            if (ax == 0.0f && ay == 0.0f) continue
            val b = boneIdx(i)
            rigidBatch.add(b, px[i] - boneCx[b], py[i] - boneCy[b], ax, ay)
        }
        rigidBatch.apply(boneIds, boneM, boneI, boneCx, boneCy, px, py, invMass, px, py, positions = true)
    }

    /**
     * Контакт [c] от состояния на входе в подшаг: пишет только поля самого контакта и [sink], поэтому
     * контакты можно считать в любом порядке и на любых воркерах (ParallelContactSolve). true —
     * есть приращение: действующая сила в cAx/cAy, обратные массы концов в sink, складывает вызывающий.
     */
    internal fun solveContactPair(c: Int, px: FloatArray, py: FloatArray, vx: FloatArray, vy: FloatArray,
                                  invMass: FloatArray, h: Float, scale: Float, sink: ContactSolveSink): Boolean {
        val i = cI[c]; val j = cJ[c]
        val dx = px[i] - px[j]; val dy = py[i] - py[j]
        val d = sqrt(dx * dx + dy * dy)
        val rr = cRR[c]
        val nx: Float; val ny: Float; val cc: Float
        if (d < 1e-12f) { nx = cNx[c]; ny = cNy[c]; cc = -rr }
        else { nx = dx / d; ny = dy / d; cc = d - rr }
        cNx[c] = nx; cNy[c] = ny
        cLam[c] = 0.0f
        cAx[c] = 0.0f; cAy[c] = 0.0f
        // Пара разошлась — накопленный множитель обязан обнулиться, иначе при
        // следующем касании он отработает как разжатая пружина.
        if (cc >= 0) {
            if (XPBD) { cLamTot[c] = 0.0f; cLamInit[c] = 0.0f; if (optionAblegacy) lam.remove(pairKey(i, j)) }
            return false
        }
        // Упоры в неподвижное решает свой проход (solveFixedContacts), остальные контакты — общий.
        val kind = cFixed[c]
        val fixed = XPBD && (kind == KIND_FIXED || kind == KIND_PUSHED)
        if (fixed != solvingFixed) return false
        // Сопротивление считается по ТЕЛУ, а не по клетке: для клетки в жёсткой
        // кости это масса всего кластера плюс вклад вращения. См. updateBones.
        var wi = effInvMassSplit(i, j, nx, ny, px, py, invMass)
        var wj = effInvMassSplit(j, i, nx, ny, px, py, invMass)
        if (fixed) {
            // Масса мягкой клетки делится между её упорами; у кости деление своё (effInvMassSplit).
            if (boneIdx(i) < 0) wi *= zOf(i)
            if (boneIdx(j) < 0) wj *= zOf(j)
        }
        val w = wi + wj
        if (w <= 0) return false

        // ЦЕНТР ВНУТРИ ЧУЖОГО РАДИУСА — заявка на смерть. См. killList. У упора — только на первом
        // проходе: дальше та же пара, уже раздвигаемая.
        if (killOnDeep && fixedSweepNow == 0 && d < killDepth * maxOf(contactRadius[i], contactRadius[j])) {
            requestKill(i, j, d, sink)
        }

        val rvx = vx[i] - vx[j]
        val rvy = vy[i] - vy[j]
        val vn = rvx * nx + rvy * ny

        // Пружина плюс демпфер, сразу в единицах перекрытия за подшаг.
        if (XPBD) {
            // КОНТАКТ КАК ОГРАНИЧЕНИЕ С НАКОПЛЕНИЕМ МНОЖИТЕЛЯ.
            //
            // Сила в равновесии не обнуляется никогда: нагруженный контакт давит
            // каждый подшаг, и его вклад целиком уходит в скорость. Замер: остаток
            // строго пропорционален жёсткости (0.0956, 0.0374, 0.0183, 0.0057 при
            // omega*h 0.2, 0.1, 0.05, 0.02), то есть это и есть сама сила.
            //
            // У ограничения с накопленным множителем всё иначе. Множитель растёт,
            // пока нарушение не уравновешено податливостью, после чего ПРИРАЩЕНИЕ
            // становится нулём — а в скорость идёт именно приращение. Равновесие
            // получается настоящим: позиции стоят, скорость ноль.
            //
            // Множитель переносится между подшагами, но в пределах, в которых он ещё
            // сила, а не клей. См. optionXpbdWarmStart.
            // ПОДАТЛИВОСТЬ НА ПАРУ, А НЕ ОДНА НА ВСЕХ. См. optionContactOmegaPair.
            //
            // Глобальная податливость означает одну и ту же ЖЁСТКОСТЬ для любой пары,
            // а собственная частота пары есть sqrt(k/m) — значит тяжёлая клетка
            // получает мягкий контакт, лёгкая жёсткий, и одно значение никогда не
            // годится обоим телам сразу (замер 22.09: 1e-5 лечит медузу и ломает
            // body-export). Если же взять alpha = w / omega^2, то omega у всех пар
            // одна, а поправка перестаёт зависеть от массы вовсе.
            val alphaT = if (fixed) w / (FIXED_CONTACT_OMEGA * FIXED_CONTACT_OMEGA)
                         else if (optionContactOmegaPair > 0.0f) w / (optionContactOmegaPair * optionContactOmegaPair)
                         else optionContactCompliance / (h * h)
            var l = cLamTot[c]
            if (optionAblegacy) cLamInit[c] = 0.0f
            if (cLamInit[c] < 0.0f) {
                // ПОТОЛОК: перенесённое не больше, чем держит нынешнее перекрытие.
                val cap = -cc / alphaT
                if (l > cap) l = cap
                cLamInit[c] = l
            }
            var dLam = (-cc - alphaT * l) / (w + alphaT)
            if (dLam < 0.0f) sink.attract++
            // ПОЛ: забрать назад можно только толчок ЭТОГО подшага. Перенесённая
            // часть уже отработала в прошлых подшагах, забрать её — значит притянуть.
            val floor = cLamInit[c]
            if (l + dLam < floor) dLam = floor - l
            if (dbgPair >= 0 && pairKey(i, j) == dbgPair) {
                if (dLam < 0.0f) dbgPairPull += -dLam * w else dbgPairPush += dLam * w
                dbgPairLam = l + dLam
            }
            l += dLam
            cLamTot[c] = l
            if (optionAblegacy) lam.put(pairKey(i, j), l)
            cLam[c] = if (dLam > 0.0f) dLam else 0.0f
            sink.impulse += cLam[c]
            if (dLam == 0.0f) return false
            // Кто в этом подшаге толкал: упору и касанию со своим организмом скорость правится особо (cFixed).
            if (dLam > 0.0f) { if (fixed) cFixed[c] = KIND_PUSHED else if (kind == KIND_OWN) cFixed[c] = KIND_OWN_PUSHED }
            cAx[c] = dLam * nx; cAy[c] = dLam * ny
            sink.wi = wi; sink.wj = wj
            return true
        }

        val kSpring = optionContactOmegaH * optionContactOmegaH
        val cDamp = 2.0f * CONTACT_DAMPING * optionContactOmegaH * h
        val splitScale = (optionContactOmegaH / CONTACT_SPLIT_LIMIT) * (optionContactOmegaH / CONTACT_SPLIT_LIMIT)

        // ДЕЛЕНИЕ НА ЧИСЛО КОНТАКТОВ — ЭТО РАСЩЕПЛЕНИЕ МАССЫ, а не ослабление
        // ради красоты. Предел устойчивости явной схемы стоит НА КЛЕТКУ: у клетки
        // с z соседями суммарная жёсткость вырастает в z раз, собственная частота
        // в корень из z, а затухание в z. При шести соседях затухание вылетает за
        // предел вчетверо, и куча идёт вразнос — первый замер силового контакта
        // дал 6-8 клеток за тик, то есть упор в потолок скорости.
        //
        // Делитель ОДИН НА ПАРУ, наибольший из двух концов. Так вклад в i и в j
        // остаётся равным и противоположным, и импульс пары сохраняется точно.
        // Брать каждому свой делитель нельзя: это разъедет импульс и даст тягу.
        val zi = zOf(i); val zj = zOf(j)
        val zMax = if (zi > zj) zi else zj
        // Делитель НЕ равен числу контактов: это был бы запас в корень из z.
        // Собственная частота клетки с z контактами равна корень(z/делитель)
        // умножить на optionContactOmegaH, и держать её надо не на исходном
        // значении, а на пределе устойчивости CONTACT_SPLIT_LIMIT.
        var z = zMax * splitScale
        if (z < 1.0f) z = 1.0f
        // ГЛУБИНА В ПРУЖИНЕ НАСЫЩАЕТСЯ. Дальше порога сила перестаёт расти, и
        // запасённая энергия растёт с глубиной ЛИНЕЙНО, а не квадратично. Без
        // этого рывок мышью за кость вдавливает тело глубоко, пружина копит
        // энергию руки и выстреливает: замер дал 262 срабатывания потолка
        // скорости, а он импульс не сохраняет. Демпфер при этом работает в
        // полную силу и разряд гасит.
        var depth = -cc
        val dCap = CONTACT_DEPTH_CAP * meanLink
        if (depth > dCap) depth = dCap
        val pull = kSpring * depth - cDamp * vn
        if (pull <= 0.0f) return false     // растягивать контакт нельзя никогда
        val dl = scale * pull / (w * z)
        cLam[c] = dl
        sink.impulse += dl

        var ax = dl * nx; var ay = dl * ny

        // ТРЕНИЕ ТОЖЕ СИЛОЙ, В ТОМ ЖЕ ПРОХОДЕ. Оно только отнимает: больше, чем
        // нужно на обнуление касательной скорости пары, не берётся никогда, и
        // сверх того ограничено конусом Кулона по нормальной части.
        if (friction > 0.0f) {
            val tvx = rvx - vn * nx
            val tvy = rvy - vn * ny
            val tl = sqrt(tvx * tvx + tvy * tvy)
            if (tl > 1e-12f) {
                var dt = scale * tl * h / w    // ровно до остановки скольжения
                val coulomb = friction * dl
                if (dt > coulomb) dt = coulomb
                ax -= dt * tvx / tl; ay -= dt * tvy / tl
            }
        }

        cAx[c] = ax; cAy[c] = ay
        addForce(i, ax, ay, wi)
        addForce(j, -ax, -ay, wj)
        return false
    }

    /** Номер жёсткого кластера клетки, или -1. */
    internal fun boneIdx(i: Int): Int {
        val bo = boneOf ?: return -1
        val b = bo[i]
        if (b < 0 || b >= boneM.size || boneM[b] <= 0.0f) return -1
        return b
    }

    private fun bumpZ(i: Int) {
        val b = boneIdx(i)
        if (b < 0) {
            if (frcStamp[i] != pass) { frcStamp[i] = pass; frcZ[i] = 0 }
            frcZ[i]++
            return
        }
        if (boneZ.size < boneM.size) {
            boneZ = IntArray(boneM.size); boneZStamp = IntArray(boneM.size) { -1 }
        }
        if (boneZStamp[b] != pass) { boneZStamp[b] = pass; boneZ[b] = 0 }
        boneZ[b]++
    }

    private fun zOf(i: Int): Int {
        val b = boneIdx(i)
        val z = if (b < 0) frcZ[i] else boneZ[b]
        return if (z < 1) 1 else z
    }

    /**
     * СНЯТИЕ СКОРОСТИ СБЛИЖЕНИЯ у перекрытых пар. Зовётся ПОСЛЕ updateVelocities.
     *
     * Позиционное ограничение теперь податливое, и быстрый удар оно только сминает,
     * а не останавливает: проверки показали 369 связей насквозь. Останавливает удар
     * именно это — приведение скорости сближения к нулю.
     *
     * Отскока тут нет намеренно: цель ровно ноль, ни клеткой больше. Поэтому проход
     * только ОТНИМАЕТ и энергии добавить не может. В покое позиционная часть уже
     * сошлась, скорость сближения там нулевая, и проход не делает ничего — этим он и
     * отличается от прежнего скоростного отскока, который в покое качал сам себя.
     */
    fun solveVelocityNoApproach(vx: FloatArray, vy: FloatArray, invMass: FloatArray) {
        for (c in 0 until cN) {
            if (cLam[c] <= 0.0f) continue
            val i = cI[c]; val j = cJ[c]
            val nx = cNx[c]; val ny = cNy[c]
            val wi = invMass[i]; val wj = invMass[j]
            val w = wi + wj
            if (w <= 0.0f) continue
            val vn = (vx[i] - vx[j]) * nx + (vy[i] - vy[j]) * ny
            if (vn >= 0.0f) continue
            val p = -vn / w
            vx[i] += p * nx * wi; vy[i] += p * ny * wi
            vx[j] -= p * nx * wj; vy[j] -= p * ny * wj
        }
    }

    /**
     * Кого из пары записать в покойники.
     *
     * Умирает ОДНА клетка, как и задумано: две смерти на одно событие проделали бы в
     * ткани дыру вдвое шире нужного. Костную клетку не трогаем — кости здесь
     * бессмертны, и если внутрь зашла кость, умрёт мягкая. Если обе костные, не
     * умирает никто, иначе жёсткая поза кластера развалится на ровном месте.
     *
     * При прочих равных выбор идёт по номеру, чтобы прогон был повторяем.
     */
    /**
     * ОТСКОК: вернуть паре долю той скорости, с которой она РЕАЛЬНО сближалась.
     *
     * Зовётся ПОСЛЕ updateVelocities. Позиционная часть удар уже погасила целиком,
     * поэтому без этого прохода отскок выходит ровно нулевым — замер на паре клеток
     * в лоб давал 0.000 на всех скоростях от 0.1 до 4 клеток за тик, при заданных
     * 0.10. Выглядит это как слипание: пара останавливается друг об друга и остаётся
     * висеть, а трение держит её ещё и вбок.
     *
     * ТОЛЬКО ТАМ, ГДЕ БЫЛ УДАР. Цель считается из cVn, снятой ДО решателя, и проход
     * пропускает пары, которые не сближались. Раньше такой же проход брал целью ноль
     * для любой пары и в плотной куче работал храповиком, разгоняя её сам. Теперь
     * этого не может быть по двум причинам: покоящаяся пара сюда не попадает вовсе,
     * а у сошедшегося позиционного решателя её скорость расхождения и так нулевая.
     *
     * Энергии не добавляет: при доле не больше единицы возвращается меньше, чем было
     * принесено.
     */
    fun solveRestitution(px: FloatArray, py: FloatArray,
                         vx: FloatArray, vy: FloatArray, invMass: FloatArray) {
        if (restitution <= 0.0f) return
        rigidBatch.begin(boneM.size)
        // Гибель в этом подшаге: касания задетых организмов устарели и пропускаются (staleContact).
        val stale = staleOn
        for (c in 0 until cN) {
            // Отбор по СКОРОСТИ СБЛИЖЕНИЯ, а не по множителю. Множитель отражает
            // только последний заход решателя, а к последнему заходу позиционная часть
            // уже сошлась и приращение нулевое — удар при этом был, и отскок положен.
            // С отбором по множителю частица в кость отскакивала на 0.04 вместо 0.10
            // на медленном подлёте, то есть прилипала.
            //
            // ПОРОГА ПО СКОРОСТИ ТОЖЕ НЕТ, и он проверялся. Решётка без среды уезжала на
            // 13.2 связи, и выглядело это как раскачка покоящихся пар отскоком. Замер
            // импульса по стадиям показал другое: все стадии, включая этот проход, дают
            // ровно ноль, а весь импульс внёс CCD четырьмя обрезками на втором кадре.
            // После исправления CCD порог 0 и порог 0.2 клетки за тик дают одну и ту же
            // решётку до четвёртого знака. Отскок на дрожи покоя ничтожен сам: он равен
            // доле restitution от скорости сближения, а не добавляется к ней.
            val approach = cVn[c]
            val kind = cFixed[c]
            // Упор в неподвижное, который в этом подшаге толкал, — отдельным проходом, см. fixedRestitution.
            if (kind == KIND_PUSHED) continue
            // Касание со своим организмом, которое в этом подшаге толкало, не выстреливает (cFixed): его
            // скорость приводится к положенной и тогда, когда пара не сближалась.
            val own = kind == KIND_OWN_PUSHED
            if (approach >= 0.0f && !own) continue
            if (stale && staleContact(c)) continue
            val i = cI[c]; val j = cJ[c]
            // НОРМАЛЬ — ПО НЫНЕШНИМ ПОЛОЖЕНИЯМ, а не та, что запомнил позиционный проход. Толчок отскока
            // прикладывается к центрам частиц, какими они стали ПОСЛЕ поправки; если он идёт не вдоль
            // линии этих центров, пара получает момент (p_i − p_j) × J из ничего. У одинокой пары частиц
            // поправка идёт вдоль той же линии и нормаль не меняется, поэтому там ошибки не было. Но
            // частицу, которую держат несколько контактов, и кость, которую контакт двигает и
            // поворачивает целиком, поправка уводит вбок. Тест BoneContactAnalyticTest 16.11.2026:
            // частица в торец кости (три касания разом) — момент импульса пары уходил на 3.1e-3 P·связь
            // за подшаг касания и учётом импульса за тик не возвращался: отскок для него — внешняя стадия.
            // Цена — чтение двух позиций и корень только у сближавшихся пар.
            //
            // ТОЛЬКО ПОКА ЛИНИЯ ЦЕНТРОВ НЕ УШЛА ДАЛЕКО ОТ ЗАПОМНЕННОЙ НОРМАЛИ (в пределах 60°). В плотном
            // таране клетки перекрыты глубоко, поправка может пронести одну мимо другой, и линия центров
            // разворачивается вплоть до обратной: отскок по ней вталкивал бы клетку в чужую сторону
            // контакта. Замер 16.11 на сетке ударов (216 сцен, таран 4 связи за тик): без этой проверки
            // сцен с клеткой, застрявшей в своей ткани, стало 18 против 10.
            var nx = px[i] - px[j]; var ny = py[i] - py[j]
            val nl = sqrt(nx * nx + ny * ny)
            if (nl > 1e-12f && nx * cNx[c] + ny * cNy[c] > 0.5f * nl) { nx /= nl; ny /= nl } else { nx = cNx[c]; ny = cNy[c] }
            // МАССА КОСТИ — МАССА ВСЕГО КЛАСТЕРА. Замер на кирпиче: частица в кость
            // отскакивала на 0.00-0.04 вместо 0.10, то есть прилипала. Проход считал
            // кость одной клеткой, делил толчок пополам и половину отдавал клетке
            // кости, а её проекция на следующем подшаге эту половину стирала.
            //
            // КОСТЬ ОТВЕЧАЕТ ВСЕМ СВОИМ КАСАНИЯМ РАЗОМ, А НЕ ПО ОЧЕРЕДИ (16.11.2026). Раньше каждое
            // касание кости видело скорость, которую ей уже набрали предыдущие касания этого прохода:
            // первое по списку брало на себя весь удар, остальным не оставалось ничего. Удар двух
            // одинаковых костей торцами приходил в один угол и закручивал обе, а в какую сторону —
            // решал порядок клеток в памяти. Нашла проверка симметрии стендов: сцена
            // free/hit/brick-brick/bump с клетками в обратном порядке — закрутка в другую сторону,
            // 0.023 радиана за тик, скорость угла — пятая часть скорости удара; с выключенным отскоком
            // закрутки нет вовсе. Теперь скорость клетки кости берётся та, с которой кость вошла в
            // проход, а масса кости делится между её касаниями с этим соседом — как в позиционном
            // проходе (effInvMassSplit). Сумма толчков одинаковых касаний равна толчку одного, и от
            // порядка она не зависит. Мягкая частица по-прежнему отвечает сразу.
            val wi = effInvMassSplit(i, j, nx, ny, px, py, invMass)
            val wj = effInvMassSplit(j, i, nx, ny, px, py, invMass)
            val w = wi + wj
            if (w <= 0.0f) continue
            val vn = (vx[i] - vx[j]) * nx + (vy[i] - vy[j]) * ny
            // Положенная скорость расхождения: доля отскока, если пара сближалась, и прежняя, если расходилась.
            val dvn = (if (approach < 0.0f) -restitution * approach else approach) - vn
            // Обычному контакту скорость только добавляется; своему — ещё и снимается лишняя.
            if (if (own) dvn == 0.0f else dvn <= 0.0f) continue
            val p = dvn / w
            if (!applyRigidVel(i, p * nx, p * ny, px, py, vx, vy, invMass)) {
                vx[i] += p * nx * invMass[i]; vy[i] += p * ny * invMass[i]
            }
            if (!applyRigidVel(j, -p * nx, -p * ny, px, py, vx, vy, invMass)) {
                vx[j] -= p * nx * invMass[j]; vy[j] -= p * ny * invMass[j]
            }
        }
        if (boneOf != null) rigidBatch.apply(boneIds, boneM, boneI,
            boneCx, boneCy, px, py, invMass, vx, vy, positions = false)
        if (fixedN > 0) fixedRestitution(px, py, vx, vy, invMass)
    }

    /**
     * РЕЛЬЕФ НЕ ВЫСТРЕЛИВАЕТ: скорость после упора в неподвижное (см. cFixed).
     *
     * Упор, который в этом подшаге толкал, снимает перекрытие разом, и снятое стало бы скоростью
     * «перекрытие / подшаг». Такая пара выходит из подшага со скоростью расхождения ровно
     * положенной: доля отскока, если она сближалась, и прежняя, если и так расходилась.
     *
     * ВСЕМ УПОРАМ КЛЕТКИ РАЗОМ, А НЕ ПО ОЧЕРЕДИ. Клетка у стены касается сразу двух-трёх частиц
     * рельефа. Первая версия шла по упорам по очереди: второй упор правил скорость, уже поправленную
     * первым, и остаток доставался одной стороне. Тест FixedContactAnalyticTest 17.11.2026, частица
     * в покое между двумя неподвижными: сцена зеркальна, а частица уходила вбок на 0.24 связи за тик
     * и вставала на 1.01 и 1.17 расстояния касания от них. Теперь поправки всех упоров считаются от
     * одной и той же скорости, поправка клетки с z упорами делится на z (как её масса в позиционном
     * проходе), и так FIXED_CONTACT_SWEEPS раз: у двух упоров остаток после четырёх проходов — меньше
     * тысячной. Кость отвечает общим кластером; её масса между упорами уже поделена (effInvMassSplit).
     *
     * Цена — те же проходы только по упорам, которые толкали; fixedList к этому времени больше никому
     * не нужен и сжимается на месте.
     */
    private fun fixedRestitution(px: FloatArray, py: FloatArray, vx: FloatArray, vy: FloatArray,
                                 invMass: FloatArray) {
        var m = 0
        val stale = staleOn
        for (k in 0 until fixedN) {
            val c = fixedList[k]
            if (cFixed[c] == KIND_PUSHED && !(stale && staleContact(c))) fixedList[m++] = c
        }
        fixedN = 0
        if (m == 0) return
        for (sweep in 0 until FIXED_CONTACT_SWEEPS) {
            pass++
            for (k in 0 until m) { val c = fixedList[k]; bumpZ(cI[c]); bumpZ(cJ[c]) }
            pass++
            frcN = 0
            rigidBatch.begin(boneM.size)
            var changed = false
            for (k in 0 until m) {
                val c = fixedList[k]
                val i = cI[c]; val j = cJ[c]
                // Нормаль — по нынешним положениям, с той же оговоркой, что в общем проходе отскока.
                var nx = px[i] - px[j]; var ny = py[i] - py[j]
                val nl = sqrt(nx * nx + ny * ny)
                if (nl > 1e-12f && nx * cNx[c] + ny * cNy[c] > 0.5f * nl) { nx /= nl; ny /= nl } else { nx = cNx[c]; ny = cNy[c] }
                var wi = effInvMassSplit(i, j, nx, ny, px, py, invMass)
                var wj = effInvMassSplit(j, i, nx, ny, px, py, invMass)
                if (boneIdx(i) < 0) wi *= zOf(i)
                if (boneIdx(j) < 0) wj *= zOf(j)
                val w = wi + wj
                if (w <= 0.0f) continue
                val approach = cVn[c]
                val vn = (vx[i] - vx[j]) * nx + (vy[i] - vy[j]) * ny
                val dvn = (if (approach < 0.0f) -restitution * approach else approach) - vn
                if (dvn == 0.0f) continue
                changed = true
                val p = dvn / w
                if (!applyRigidVel(i, p * nx, p * ny, px, py, vx, vy, invMass)) addForce(i, p * nx * invMass[i], p * ny * invMass[i], 0.0f)
                if (!applyRigidVel(j, -p * nx, -p * ny, px, py, vx, vy, invMass)) addForce(j, -p * nx * invMass[j], -p * ny * invMass[j], 0.0f)
            }
            if (!changed) break
            for (q in 0 until frcN) { val i = frcList[q]; vx[i] += frcX[i]; vy[i] += frcY[i] }
            if (boneOf != null) rigidBatch.apply(boneIds, boneM, boneI,
                boneCx, boneCy, px, py, invMass, vx, vy, positions = false)
        }
    }

    /**
     * То же, что позиционный проход, но для СКОРОСТЕЙ: толчок в клетку кости раздаётся по
     * всему кластеру как жёсткое движение, поступательное плюс вращательное. Отдать
     * его одной клетке нельзя — проекция кости вернёт её на позу и толчок пропадёт.
     */
    private fun applyRigidVel(i: Int, jx: Float, jy: Float, px: FloatArray, py: FloatArray,
                              vx: FloatArray, vy: FloatArray, invMass: FloatArray): Boolean {
        val b = boneIdx(i)
        if (b < 0) return false
        rigidBatch.add(b, px[i] - boneCx[b], py[i] - boneCy[b], jx, jy)
        return true
    }

    /**
     * ЗАЯВКА НА СМЕРТЬ: центр одной клетки зашёл внутрь радиуса другой.
     *
     * УМИРАЮТ ОБЕ. Проникновение это не вина одной из двух: в сжатом «поезде» переднюю
     * клетку вдавливает в стену вся колонна за ней. Убить только переднюю значит
     * освободить место следующей — колонна пройдёт стену по клетке за раз, и смерть
     * из запрета на проникновение превратится в его смазку.
     *
     * Клетка кости не умирает (кость бессмертна), но её партнёр умирает: иначе удар
     * костью о кость был бы единственным способом пройти сквозь тело.
     */
    private fun requestKill(i: Int, j: Int, d: Float, sink: ContactSolveSink) {
        if (killImmune(i, j)) return
        dbgKillHook?.invoke(i, j, d, false)
        if (boneIdx(i) < 0) sink.addKill(i)
        if (boneIdx(j) < 0) sink.addKill(j)
    }

    private fun addKill(v: Int) {
        damage.add(v)
    }

    private fun addForce(k: Int, ax: Float, ay: Float, w: Float) {
        if (frcStamp[k] != pass) {
            frcStamp[k] = pass
            frcX[k] = 0.0f; frcY[k] = 0.0f; frcW[k] = 0.0f
            if (frcN >= frcList.size) frcList = frcList.copyOf(frcList.size * 2)
            frcList[frcN++] = k
        }
        frcX[k] += ax; frcY[k] += ay
        if (w > frcW[k]) frcW[k] = w
    }

    /**
     * ВТОРОЙ ПРОХОД: сложить силы на клетке ВЕКТОРОМ и сдвинуть её один раз.
     *
     * Для сил это не приближение, а единственная верная запись. Сила это вектор,
     * силы складываются, и все они считаются от ОДНОГО состояния — того, что было
     * на входе в подшаг. Обходить контакты по очереди, двигая клетку после каждого,
     * значит считать каждую следующую силу от уже искажённого состояния.
     *
     * ЭТИМ ЖЕ ДЕРЖИТСЯ УСТОЙЧИВОСТЬ. Предел явной схемы стоит на клетку, а не на
     * контакт: у клетки в набитой ёмкости шесть соседей, и складывая их силы по
     * очереди, она получает шестикратную жёсткость и шестикратное затухание. Первый
     * замер силового контакта именно так и вышел: 6-8 клеток за тик, то есть
     * упирается в потолок скорости. Сложенные вектором силы противоположных соседей
     * взаимно гасятся, и зажатая клетка просто стоит.
     */

    /**
     * ПОЗИЦИИ НАЧАЛА ТИКА. Знак «пришла снаружи» берётся по ним, а не по началу подшага.
     *
     * ЗАЧЕМ. По началу ПОДШАГА упор ломал таран двух тел: 4.93 связи за встречное тело
     * при пределе 1.0. На ударе внутри друг друга оказываются десятки клеток сразу, они
     * пересекают контур в каком-то из подшагов, и упор выталкивает их все разом — то есть
     * работает насосом, раздвигающим тела. По началу ТИКА клетка, уже сидевшая внутри на
     * входе в тик, не считается «пришедшей снаружи», и бульк тарана упор не трогает;
     * остаётся ровно то, ради чего он сделан — одиночное пересечение контура.
     */

    /** [list] — номера контактов этого прохода ([count] штук); null — все контакты подшага. */
    private fun applyForces(px: FloatArray, py: FloatArray, invMass: FloatArray,
                            pxOut: FloatArray, pyOut: FloatArray, list: IntArray? = null, count: Int = cN) {
        val cap = contactMaxStep * meanLink
        // ПОТОЛОК СЧИТАЕТСЯ ПО КЛЕТКЕ, А ПРИКЛАДЫВАЕТСЯ ПО КОНТАКТАМ, и это не
        // придирка к стилю, а сохранение импульса.
        //
        // Раньше я срезал суммарный вектор прямо на клетке. У пары это ломает
        // равенство действия и противодействия: одному концу срезали, другому нет,
        // и разница остаётся в теле как тяга. Замер на решётке 10x10 из чистой
        // мягкой ткани, брошенной в полном покое без единой внешней силы: за 20
        // секунд импульс 9.05 и снос 10.7 связи, причём все прочие стадии внесли
        // ровно 0.00000, а контакты 2862.66. Выключение контактов останавливало тело
        // намертво, выключение среды — нет.
        //
        // Теперь доля считается по клетке, как и раньше, но пара берёт МЕНЬШУЮ из
        // долей двух своих концов и урезается ею целиком. Потолок остаётся тем же
        // предохранителем, а импульс пары сходится точно.
        for (k in 0 until frcN) {
            val i = frcList[k]
            val w = frcW[i]
            var s = 1.0f
            if (w > 0.0f) {
                val d2 = (frcX[i] * frcX[i] + frcY[i] * frcY[i]) * w * w
                if (d2 > cap * cap) s = cap / sqrt(d2)
            }
            frcS[i] = s
            frcX[i] = 0.0f; frcY[i] = 0.0f
        }
        for (q in 0 until count) {
            val c = if (list == null) q else list[q]
            val ax = cAx[c]; val ay = cAy[c]
            if (ax == 0.0f && ay == 0.0f) continue
            val i = cI[c]; val j = cJ[c]
            val si = frcS[i]; val sj = frcS[j]
            val s = if (si < sj) si else sj
            // XPBD хранит приложенную поправку. Потолок урезает и действие пары,
            // и её множитель, иначе следующий проход считает невыполненную работу.
            if (XPBD && s < 1.0f) {
                cLamTot[c] -= (1.0f - s) * (ax * cNx[c] + ay * cNy[c])
                cLam[c] *= s
                if (optionAblegacy) lam[pairKey(i, j)] = cLamTot[c]
            }
            if (s <= 0.0f) continue
            frcX[i] += ax * s; frcY[i] += ay * s
            frcX[j] -= ax * s; frcY[j] -= ay * s
            val pr = pressure
            if (pr != null) {
                val push = sqrt(ax * ax + ay * ay) * s
                pr[i] += push * invMass[i]; pr[j] += push * invMass[j]
                // Сколько раз клетку толкнули за тик — вместе с суммой толчков это даёт
                // ДАВЛЕНИЕ НА ОДИН КОНТАКТ. Клетка в толпе получает много мелких толчков,
                // раздавленная в ткани — мало, но огромных, и различить их можно только
                // так. См. PRESSURE_BURST_LINKS.
                val pn = pressureN
                if (pn != null) { pn[i]++; pn[j]++ }
            }
        }
        rigidBatch.begin(boneM.size)
        for (k in 0 until frcN) {
            val i = frcList[k]
            val ax = frcX[i]; val ay = frcY[i]
            if (ax == 0.0f && ay == 0.0f) continue
            if (toVelocity) {
                // Кластер здесь не нужен: сила пойдёт в скорость, а жёсткую позу
                // восстановит projectBone уже после интегрирования.
                pxOut[i] += invMass[i] * ax / velH; pyOut[i] += invMass[i] * ay / velH
            } else {
                val b = boneIdx(i)
                if (b >= 0) rigidBatch.add(b, px[i] - boneCx[b], py[i] - boneCy[b], ax, ay)
                else { px[i] += invMass[i] * ax; py[i] += invMass[i] * ay }
            }
        }
        if (!toVelocity && boneOf != null) rigidBatch.apply(boneIds, boneM, boneI,
            boneCx, boneCy, px, py, invMass, px, py, positions = true)
    }

    companion object {
        private const val BIAS = 1 shl 20
        internal const val DDA_MAX = 4096
        /** Меньше перекладываемых вершин — поиск соседей в одном потоке: раздача дороже. */
        private const val PARALLEL_QUERY_MIN = 64
        /** Номер прохода поиска пар выше этого — пометки с нуля в начале тика ([renewQueryMarks]). */
        internal const val STAMP_RENEW_AT = Int.MAX_VALUE / 2
        /** Меньше пар — отбор и слияние в одном потоке. */
        private const val PARALLEL_PAIRS_MIN = 1024
        /** Меньше контактов — решатель в одном потоке: пять барьеров дороже десятка микросекунд работы. */
        private const val PARALLEL_SOLVE_MIN = 2048

        /**
         * Запас на сшивание мембраны. Окно у этого числа узкое с обеих сторон:
         * ниже единицы круги соседей по контуру перестают перекрываться и в
         * мембране появляется щель, выше 1.15 несвязанные граничные клетки
         * попадают в вечный ложный контакт и тело распирает само себя.
         * Замер на теле 947 клеток: длиннейшее граничное ребро 0.0364,
         * ближайшая несвязанная граничная пара 0.0418.
         */
        /**
         * СОБСТВЕННАЯ ЧАСТОТА КОНТАКТНОЙ ПАРЫ, умноженная на подшаг. Безразмерна.
         *
         * Единственное число, задающее жёсткость. Через него сразу видны оба предела:
         * устойчивость явной схемы требует значения меньше 2, а перекрытие на ударе
         * со скоростью v равно v/omega, то есть v*h/CONTACT_OMEGA_H.
         *
         * При 16 подшагах, ударе 6.4 связи за тик и этом значении расчётное
         * продавливание выходит около 0.4 средней связи. Демпфер срезает его ещё.
         */
        /** Переменная окружения CT_OMEGA — мягкость контакта на живом стенде. */
        val CONTACT_OMEGA_H = 1.0f

        /**
         * СТЕПЕНЬ ЗАТУХАНИЯ КОНТАКТА. Отскок отсюда и берётся, отдельной стадии нет:
         *
         *      e = exp(-z*pi/sqrt(1 - z*z))
         *
         * 0.59 даёт e = 0.1, то есть прежнее CONTACT_RESTITUTION. Единица это
         * критическое затухание, отскока нет вовсе.
         */
        private const val CONTACT_DAMPING = 0.59f

        /**
         * ГЛУБИНА НАСЫЩЕНИЯ ПРУЖИНЫ, в долях средней связи. Дальше неё сила не
         * растёт. Это предохранитель от катапульты: тело, оказавшееся внутри другого
         * разом, после разрушения или рывка мышью, иначе получило бы силу
         * пропорционально глубине в полтела.
         */
        private const val CONTACT_DEPTH_CAP = 0.35f

        /**
         * ПРЕДЕЛ СОБСТВЕННОЙ ЧАСТОТЫ КЛЕТКИ ПОСЛЕ РАСЩЕПЛЕНИЯ МАССЫ, тоже на подшаг.
         *
         * Явная схема живёт до 2, поэтому здесь запас. Чем ближе к 2, тем жёстче
         * контакт в тесноте и тем меньше продавливание, но тем ближе куча к разносу.
         */
        private const val CONTACT_SPLIT_LIMIT = 1.1f

        /** Контакт как ограничение с накоплением множителя вместо силы. */
        private const val XPBD = true

        /**
         * Жёсткость упора в неподвижное, как CONTACT_OMEGA_PAIR у обычного контакта: доля перекрытия,
         * снимаемая за проход, — ω²/(1 + ω²), при 8 это 64/65. См. cFixed.
         */
        /** Вид контакта, см. cFixed: обычный; упор в неподвижное; упор, который в этом подшаге толкал; пара своего организма. */
        internal const val KIND_SOFT: Byte = 0
        internal const val KIND_FIXED: Byte = 1
        internal const val KIND_PUSHED: Byte = 2
        internal const val KIND_OWN: Byte = 3
        internal const val KIND_OWN_PUSHED: Byte = 4
        internal const val FIXED_CONTACT_OMEGA = 8.0f

        /**
         * Сколько раз за подшаг решаются упоры. Замер 17.11.2026 (удары о рельеф и мышцы, 1998 сцен):
         * 4 прохода — клетко-тиков в рельефе 47 тысяч из 648, 2 прохода — 124 тысячи; разрушение
         * одинаково. См. cFixed.
         */
        internal const val FIXED_CONTACT_SWEEPS = 4

        /**
         * ПЕРЕНОСИТЬ ЛИ МНОЖИТЕЛЬ КОНТАКТА МЕЖДУ ПОДШАГАМИ. Нельзя — это клей.
         *
         * Внутри подшага отрицательное приращение множителя законно: итерация забирает
         * назад часть толчка, который сама же перестаралась дать. Но если множитель
         * пережил подшаг, забирать можно уже толчки ПРОШЛЫХ подшагов — и контакт тянет
         * пару к себе, пока запас не иссякнет. Контакт не умеет тянуть, это прилипание.
         *
         * Замер на журнале игрока (клетка #948 на одной связи у кости): при переносе
         * множитель копился до 0.48, контакт в покое ПРИТЯГИВАЛ на 0.016 связи за тик и
         * ни разу не толкал, а когда клетку тащили мышью, держал её полтора секунды,
         * притягивая до 0.63 связи за тик. Вдобавок множитель пары, выскочившей из
         * радиуса за один подшаг, оставался в таблице и при следующем касании клеил
         * её снова. Та же запись с выключенным переносом с тика 2845: клетка
         * отходит на следующем же тике, притяжение ноль, мышь уводит её свободно, при
         * новом касании множитель меньше 0.001.
         *
         * ПОЧЕМУ ПЕРЕНОС ВООБЩЕ БЫЛ: без него решётка в покое дрожала на 1.92
         * клетки/тик. Причина оказалась не в переносе, а в споре мембранного запаса с
         * тканью — см. CONTACT_REST_SPACING. После неё решётка стоит и без переноса.
         *
         * Вариант «перенос с потолком и полом» (true): перенесённое не больше, чем
         * держит перекрытие, а забрать назад можно только толчок своего подшага. Клея
         * нет, но и выигрыша нет. Замер стендом столкновений на медузе, наибольшее
         * проникновение (старый / без переноса / с потолком): лобовой 0.62 / 0.28 /
         * 0.61, вскользь 0.50 / 0.20 / 0.52, два толчка 0.73 / 0.33 / 0.56, куча плотнее
         * 0.52 / 0.23 / 0.54, куча в теле 0.58 / 0.37 / 0.36, бассейн 0.33 / 0.46 /
         * 0.04, ёмкость плотно 0.64 / 0.71 / 0.84, битком 0.57 / 0.78 / 0.84.
         *
         * Без переноса хуже только плотные ёмкости: давление толпы за 4 итерации на
         * подшаг не расходится. Это цена, и она записана здесь, а не спрятана.
         */
        /**
         * Запас стороны ячейки в долях наибольшего радиуса контакта. См. bpX.
         * 0 — прежнее поведение, перестройка каждый подшаг.
         */
        val BP_MARGIN = 0.5f
        /** Чередовать ли направление обхода контактов. Переменная окружения CT_SWEEP. */
        val CT_SWEEP_FLIP = true
        /**
         * СЧИТАТЬ ВРЕМЯ УДАРА ДЛЯ ВСЕХ ПАР СПИСКА. CT_CCD_ALWAYS=0 возвращает прежний
         * ранний выход. См. ccdClamp.
         */
        val CCD_ALWAYS = true

        /**
         * ПОРОГ ОБРЕЗКИ в долях упора: сближение медленнее него целиком отдаётся
         * контакту, быстрее — режется по времени удара. Переменная CT_CCD_GATE.
         */
        val CCD_GATE = 1.0f

        /**
         * РВАТЬ РЕБРО КОНТУРА, СКВОЗЬ КОТОРОЕ ПРОШЁЛ ЦЕНТР ЧУЖОЙ КЛЕТКИ. Переменная
         * CT_PIERCE. ПО УМОЛЧАНИЮ ВЫКЛЮЧЕНО, и вот почему.
         *
         * Сама мысль верна: посылка «контур непроницаем» неверна, потому что контакт —
         * сила, а силу можно пересилить; значит мембрана должна либо не пустить, либо
         * порваться. И стоит это почти ничего: проверка идёт по уже готовому списку пар,
         * у клетки контура не больше двух граничных рёбер, то есть до четырёх проверок
         * отрезков на пару — около тысячи за подшаг. Полный перебор (каждая вершина
         * против всех 436 рёбер) стоил бы 190 тысяч за подшаг, три миллиона за тик, вот
         * это было бы дорого. Время тика с включённым правилом не изменилось: 9.94 мс.
         *
         * НЕ РАБОТАЕТ ПРИЗНАК. «Центр пересёк отрезок ребра» стоит на уровне шума: шов
         * контакта специально держит круги соседей перекрытыми (CONTACT_SEAL), поэтому у
         * покоящегося стыка двух кусков клетка лежит почти НА линии чужого ребра и дрожит
         * около неё в последнем знаке. Проверка «тело не трогают, оно не должно ехать»
         * (порог 1.0):
         *   без ограничителей                       — 127.9, мембрана шинкует сама себя
         *   только чужой организм и заметный сдвиг  — 6.55
         *   плюс глубина захода 0.25 радиуса        — 1.37, и настоящий пробой уже НЕ ловится
         * То есть зазор между дрожанием и настоящим проникновением по этому признаку
         * слишком узок.
         *
         * ЧТО ДЕЛАТЬ ВМЕСТО. Признак должен быть не «пересёк ребро», а «центр ВНУТРИ
         * чужого контура» — он устойчив и уже реализован в scanTrapped (точка в
         * треугольнике по сетке треугольников). Правильный ход: оставить обнаружение
         * scanTrapped, но вместо того чтобы убивать клетку через десять тиков, РВАТЬ
         * мембрану в первый же тик, когда клетка найдена внутри. Тогда отлов перестаёт
         * быть костылём и становится причиной разрушения, а новой цены не появляется.
         */
        /**
         * ВКЛЮЧЕНО: ПРОБОЙ КОНТУРА РВЁТ РЕБРО. Выключить — CT_PIERCE=0.
         *
         * Правило старое, но до сих пор было непригодно, потому что считало пересечение
         * ПО СТАТИКЕ и не различало сторон. Что изменилось:
         *   - сторона берётся по внутренней вершине ребра (boundOpp), и пробоем считается
         *     только переход СНАРУЖИ ВНУТРЬ. Прежний порог по глубине больше не нужен: он
         *     и не спасал от самошинковки (1.37 при пороге 1), и терял настоящие пробои;
         *   - знак считается В СИСТЕМЕ САМОГО РЕБРА, отдельно на начало и на конец подшага.
         *     Прежний вариант брал нормаль по конечному положению и почти не срабатывал на
         *     таране, где не клетка влетает в ткань, а ТКАНЬ НАБЕГАЕТ НА КЛЕТКУ: 23
         *     срабатывания за 90 тиков против 78 после правки.
         * ЗАМЕР на таране клавишей O (медуза, осталось внутри из 1894): 651 → 473.
         * physicsCheck 30 из 30, кость 0.1015 при пределе 0.15. По времени тика
         * БЕСПЛАТНО: 10.873 против 10.898 мс без правила — проверка идёт по уже готовому
         * списку пар, у клетки контура не больше двух граничных рёбер.
         */
        val PIERCE_TEAR = true

        /** Насколько глубоко за ребро надо уйти, чтобы это считалось пробоем. */
        /**
         * ПОРОГ ПО ГЛУБИНЕ БОЛЬШЕ НЕ НУЖЕН: сторону различает направление перехода, см.
         * inward. Ноль — чистое пересечение. Оставлен знаком среды для проб.
         */
        val PIERCE_DEPTH = 0.0f
        /** Пересчитывать пары покоя целиком, а не по задетым. Для сверки. См. applyRestPairs. */
        val REST_FULL = false
        /** Полная проверка списка кандидатов перебором. Дорого, только для разбора. */
        val BP_CHECK = false
        /**
         * ПЕРЕНОС МНОЖИТЕЛЯ КОНТАКТА между подшагами. Переменная окружения CT_WARM.
         *
         * Лечит дребезг заклиненной кучи, но платит импульсом из ниоткуда. Замер на
         * стенде, body-export (дребезг / |P| / проникновение):
         *   ёмкость плотно  523 361 / 4.27 / 0.743  ->  3 014 / 198.02 / 0.810
         *   ёмкость битком  413 238 / 12.50 / 0.749 -> 49 487 / 30.38 / 0.802
         *   куча в теле        537 / 71.47 / 0.046  ->    393 / 71.14 / 0.045
         * Дребезг падает в сотни раз, но |P| в ЗАМКНУТОЙ ёмкости вырастает с 4 до 198 —
         * это движение из ничего, ради которого дребезг терпеть нельзя. Выключено.
         */
        val XPBD_WARM_START = false

        /**
         * БЫВШИЕ СОСЕДИ УПИРАЮТСЯ НА РАССТОЯНИИ ПОКОЯ, а не на сумме радиусов.
         *
         * Контактный радиус нарочно больше половины связи — это запас, без которого
         * мембрана не герметична (см. «seal margin»). Значит ЛЮБЫЕ две клетки на
         * расстоянии связи перекрыты на этот запас. Пока связь жива, пара из контактов
         * исключена. Когда связь умерла, пара сталкивается — так и надо, иначе ткань
         * проходит сама сквозь себя на изломе. Но упор на полной сумме радиусов
         * расталкивал её на запас мембраны КАЖДЫЙ подшаг, а остальная ткань возвращала
         * обратно: вечный спор двух жёстких ограничений.
         *
         * Замер на решётке, треть связей убита, 40 секунд покоя. Упор на сумме радиусов:
         * без переноса множителя скорость дрожи 1.92 клетки/тик — ровно перекрытие
         * 0.025, снятое за подшаг (0.025 * 480 = 12 ед/с); с переносом дрожь гасилась,
         * но только потому, что множитель превращал контакт в клей. Упор на расстоянии
         * покоя: скорость 0.0000, снос 0.000, проникновение 0.000 — ровно как без
         * контактов вовсе.
         *
         * Ближе расстояния покоя пара по-прежнему не подойдёт, то есть сквозь бывшего
         * соседа клетка не проваливается.
         */
        const val CONTACT_REST_SPACING = true

        /**
         * Сравнение на журнале игрока: контакт В ТОЧНОСТИ как до исправления прилипания
         * (перенос множителя без потолка и пола, упор на сумме радиусов). Общий на все
         * экземпляры: контакты пересобираются после разрыва посреди тика.
         */

        /** Податливость контакта. Ноль — жёсткий, больше — мягче. */
        /**
         * ПОДАТЛИВОСТЬ КОНТАКТА. Переменная окружения CT_SOFT.
         *
         * 1e-8 — это практически жёсткий упор: клетки ведут себя как стекло. Мягкая
         * клетка — это БОЛЬШАЯ податливость: упор поддаётся, перекрытие растёт, а
         * решателю не приходится каждый подшаг выталкивать пару из глубины, откуда и
         * берётся дребезг заклиненной кучи.
         */
        val CONTACT_COMPLIANCE = 1.0e-8f

        /**
         * СОБСТВЕННАЯ ЧАСТОТА КОНТАКТНОЙ ПАРЫ на подшаг, безразмерная. 0 — прежняя
         * глобальная податливость. Переменная окружения CT_OMEGA_PAIR.
         *
         * Через неё податливость становится свойством ПАРЫ: alpha = w / omega^2, где w —
         * сумма обратных эффективных масс. Тогда поправка не зависит от массы, и одно
         * число годится и медузе, и body-export. Больше — жёстче.
         *
         * СТОИТ 0.3 (решение игрока 02.10): мягкость должна быть ВИДНА. Стенд
         * `PERF_SQUASH` давит одной клеткой в другую рукой и меряет перекрытие НА ГРАНИЦЕ
         * ТИКА, то есть ровно то, что на экране (body-export):
         *   ω·h = 3   — 0.0012 упора, одна десятая процента, не разглядеть
         *   ω·h = 1   — 0.0103, процент
         *   ω·h = 0.3 — 0.1037, десять процентов, видно отчётливо
         * До этого значение по умолчанию было 0, то есть жёсткая глобальная податливость:
         * мягкость просто НЕ БЫЛА ВКЛЮЧЕНА, и жалоба «клетки как стекло» была буквальной.
         *
         * ПОЧЕМУ НЕ 0.3, КАК ХОТЕЛОСЬ. Мягкость платится проникновением, и плата растёт
         * обвально. Регрессионная проверка (27 пунктов) и глубина продавливания:
         *   ω·h = 0.3 — 10.4% продавливания, но 25/27: «тело не трогают, оно не должно
         *               ехать» даёт 176 против порога 1, перекрытие за 20 с 0.97 против 0.5
         *   ω·h = 0.5 — 4.0%, тоже 25/27
         *   ω·h = 1   — 1.0%, ВСЕ 27 проходят
         *   ω·h = 2   — 0.26%, 27 проходят
         *
         * И ВСЁ ЖЕ СТОИТ 2, А НЕ 1. При единице тело становится ПРОХОДИМЫМ: свободную
         * частицу мышью протаскивает сквозь медузу насквозь, не порвав ни одной связи
         * (стенд PERF_PUSH: внутри чужой ткани 237 кадров из 240). Рука просто сильнее
         * мягкого контакта. При 2 и выше — 0 кадров внутри. Непроницаемость важнее
         * заметной мягкости, поэтому 2.
         */
        val CONTACT_OMEGA_PAIR = 2.0f

        /**
         * ЗНАКОВЫЙ УПОР КОНТУРА: потолок поправки за подшаг, в долях средней связи.
         * Ноль — выключено. См. solveContourSide.
         */

        val CONTACT_SEAL = 1.05f

        /**
         * Строит CSR-смежность и список граничных вершин из рёбер границы и связей.
         *
         * Смежность берётся по ВСЕМ связям, а не только граничным: связанные клетки не
         * сталкиваются независимо от того, лежит связь на контуре или уходит внутрь.
         * Всё считает reconfigure — тем же путём идёт и пересборка после разрыва.
         */
        fun build(
            n: Int,
            conA: IntArray, conB: IntArray, conCount: Int,
            boundA: IntArray, boundB: IntArray, boundCount: Int, boundOpp: IntArray,
            radius: FloatArray,
            contactScale: Float, ccdCore: Float, restitution: Float, friction: Float,
            /** Позиции покоя — из них берутся длины граничных рёбер. */
            restX: FloatArray, restY: FloatArray,
            meanLink: Float, contactMaxStep: Float,
            /** Клетки без единой связи в ПОЛНОМ графе связей. */
            isolated: BooleanArray? = null,
            /** Пары, связанные на ЦЕЛОМ теле: считаются один раз и живут вечно. */
            everLinked: LinkedPairs? = null,
            /** Умершие клетки в контактах не участвуют вовсе. См. cellDead в демо. */
            dead: BooleanArray? = null,
            /** Запечённые кандидаты касания в покое, если тело рвётся. См. bakeRestPairs. */
            restPairs: RestPairs? = null,
            config: ContactConfig = ContactConfig(),
        ): BoundaryContacts {
            // ОСВОБОЖДАТЬ ОТ КОНТАКТА СОСЕДЕЙ ЧЕРЕЗ ОДНУ КЛЕТКУ ПРОБОВАЛИ — НЕЛЬЗЯ.
            //
            // Соблазн большой: у оторвавшегося куска из 29 клеток 19 из 31 ложной
            // перекрытой пары приходились именно на них, и с таким освобождением кусок
            // вставал намертво, 0.0000 клеток за тик вместо 1.63, обе проверки
            // оставались зелёными, самопроникновение падало с 0.306 до 0.169.
            //
            // И всё равно нельзя. Клетка, висящая на ОДНОЙ связи, окажется освобождена
            // от контакта со всеми соседями своего единственного соседа — то есть
            // провалится сквозь родную ткань. Дыра в мембране куплена за спокойствие
            // куска, и это плохая сделка.
            //
            // Причина ложных контактов не здесь, а в том, что ЛЮБАЯ позиционная
            // поправка превращается в скорость делением на крошечный подшаг.
            val bc = BoundaryContacts(
                n, IntArray(0), IntArray(n + 1), IntArray(0), radius, 1e-6f,
                contactScale, ccdCore, restitution, friction, meanLink, contactMaxStep,
                FloatArray(n), config,
            )
            bc.reconfigure(conA, conB, conCount, boundA, boundB, boundCount, boundOpp,
                restX, restY, isolated, dead, restPairs, everLinked)
            return bc
        }

        /** Пары концов связей, ключами как в pairKey. См. applyRestPairs. */
        fun linkedPairs(conA: IntArray, conB: IntArray, conCount: Int): LinkedPairs =
            LinkedPairs.from(conA, conB, conCount)

        private const val REST_NONE = 0
        internal const val REST_TOUCH = 1
        internal const val REST_SPACING = 2

        /**
         * Наибольший контактный радиус, какой клетка может получить при ЛЮБОМ контуре:
         * половина самой длинной её связи с запасом шва или собственный радиус пробника.
         * Та же формула, что в reconfigure, — сверху это оценка точная.
         */
        fun maxContactRadius(
            n: Int, linkA: IntArray, linkB: IntArray, linkCount: Int,
            radius: FloatArray, contactScale: Float, restX: FloatArray, restY: FloatArray,
            contactSeal: Float = CONTACT_SEAL,
        ): FloatArray {
            val r = FloatArray(n) { radius[it] * contactScale }
            for (k in 0 until linkCount) {
                val a = linkA[k]; val b = linkB[k]
                val dx = (restX[a] - restX[b]).toFloat()
                val dy = (restY[a] - restY[b]).toFloat()
                val half = 0.5f * kotlin.math.sqrt(dx * dx + dy * dy) * contactSeal
                if (half > r[a]) r[a] = half
                if (half > r[b]) r[b] = half
            }
            return r
        }

        /**
         * ЗАПЕЧЬ КАНДИДАТОВ КАСАНИЯ В ПОКОЕ: все пары, которые перекрываются в позе покоя
         * при наибольших возможных радиусах [maxR]. Один раз на тело; какие из них касаются
         * на нынешней топологии, решает applyRestPairs.
         */
        fun bakeRestPairs(n: Int, maxR: FloatArray, restX: FloatArray, restY: FloatArray,
                          everLinked: LinkedPairs): RestPairs {
            var gmax = 0.0f
            for (i in 0 until n) if (maxR[i] > gmax) gmax = maxR[i]
            if (gmax <= 0.0f) return RestPairs(IntArray(n + 1), IntArray(0), IntArray(0), FloatArray(0), FloatArray(0), BooleanArray(0))
            val cs = 2.0f * gmax
            fun ck(x: Int, y: Int): Long = (x.toLong() shl 32) xor (y.toLong() and 0xffffffffL)
            // ЯЧЕЙКИ — ТАБЛИЦА НА МАССИВАХ (01.12.2026): прежде HashMap<Long, IntArray> — ключ ячейки упаковывался в объект, а
            // список ячейки копировался на каждую частицу; на новом теле это был заметный кусок вызова (ПК 100k: четверть
            // выборок дописывания). Теперь открытая адресация по ключу и списки ячеек через [next]. Набор пар тот же (те же
            // девять ячеек вокруг и та же проверка расстояния), а порядок их обхода неважен: ниже пары сортируются.
            val cellX = IntArray(n); val cellY = IntArray(n)
            var active = 0
            for (i in 0 until n) if (maxR[i] > 0.0f) active++
            val mask = (Integer.highestOneBit(maxOf(4, 2 * active) - 1) shl 1) - 1
            val tKey = LongArray(mask + 1); val tHead = IntArray(mask + 1); val tUsed = BooleanArray(mask + 1)
            val next = IntArray(n)
            fun slot(key: Long): Int {
                var h = ((key * -7046029254386353131L) ushr 32).toInt() and mask
                while (tUsed[h] && tKey[h] != key) h = (h + 1) and mask
                return h
            }
            for (i in 0 until n) {
                if (maxR[i] <= 0.0f) continue
                cellX[i] = kotlin.math.floor(restX[i] / cs).toInt(); cellY[i] = kotlin.math.floor(restY[i] / cs).toInt()
                val s = slot(ck(cellX[i], cellY[i]))
                if (!tUsed[s]) { tUsed[s] = true; tKey[s] = ck(cellX[i], cellY[i]); tHead[s] = -1 }
                next[i] = tHead[s]; tHead[s] = i
            }
            var pa = IntArray(1024); var pb = IntArray(1024); var pn = 0
            for (i in 0 until n) {
                if (maxR[i] <= 0.0f) continue
                val first = pn
                for (ox in -1..1) for (oy in -1..1) {
                    val s = slot(ck(cellX[i] + ox, cellY[i] + oy))
                    if (!tUsed[s]) continue
                    var q = tHead[s]
                    while (q >= 0) {
                        val j = q
                        q = next[j]
                        if (j <= i) continue
                        val dx = (restX[i] - restX[j]).toFloat()
                        val dy = (restY[i] - restY[j]).toFloat()
                        // Запас на округление: лишний кандидат безвреден, настоящее
                        // условие проверяется при сборке.
                        val lim = (maxR[i] + maxR[j]) * (1.0f + 1e-9f)
                        if (dx * dx + dy * dy >= lim * lim) continue
                        if (pn == pa.size) { pa = pa.copyOf(pn * 2); pb = pb.copyOf(pn * 2) }
                        pa[pn] = i; pb[pn] = j; pn++
                    }
                }
                // ПОРЯДОК ПАР КАНОНИЧЕСКИЙ: по меньшему номеру, потом по большему. Иначе он
                // зависел бы от размера ячейки поиска, а тот — от наибольшего радиуса набора:
                // у тела, дописанного в мир (appendBody), и у того же тела в мире, загруженном
                // разом, строки пар покоя шли бы в разном порядке. Для физики порядок в строке
                // безразличен (поиск пары линейный, состояния выставляются по паре), но
                // оракул дописывания сравнивает состояние побитово.
                // Меньший номер — i, и он растёт с внешним циклом, а каждый j найден не больше одного раза (частица — в одной
                // ячейке): хватает упорядочить соседей самого i. Прежде все пары сортировались одним массивом ключей
                // (01.12.2026: ПК, тела ~950 клеток, «пары: запекание» 0.32 мс из 2.3 вызова) — порядок тот же.
                for (x in first + 1 until pn) {
                    val v = pb[x]; var y = x - 1
                    while (y >= first && pb[y] > v) { pb[y + 1] = pb[y]; y-- }
                    pb[y + 1] = v
                }
            }
            val start = IntArray(n + 1)
            for (p in 0 until pn) { start[pa[p] + 1]++; start[pb[p] + 1]++ }
            for (i in 0 until n) start[i + 1] += start[i]
            val fill = start.copyOf()
            val other = IntArray(2 * pn); val mirror = IntArray(2 * pn)
            val d2 = FloatArray(2 * pn); val dist = FloatArray(2 * pn); val ever = BooleanArray(2 * pn)
            // Связана ли пара — совместным проходом: пары идут по возрастанию (i, j), ключи связей i·1000003 + j — тоже по
            // возрастанию, пока номера меньше 1000003, так что ответ тот же, что двоичным поиском на каждую пару. Набор
            // крупнее (мир на миллион частиц целиком) — прежний поиск: там ключ уже не растёт вместе с парой.
            val walk = n < 1000003
            val linkedN = everLinked.keyCount
            var lk = 0
            for (p in 0 until pn) {
                val i = pa[p]; val j = pb[p]
                val dx = (restX[i] - restX[j]).toFloat()
                val dy = (restY[i] - restY[j]).toFloat()
                val q = dx * dx + dy * dy
                val pairKey = i.toLong() * 1000003L + j.toLong()
                val e = if (walk) {
                    while (lk < linkedN && everLinked.keyAt(lk) < pairKey) lk++
                    lk < linkedN && everLinked.keyAt(lk) == pairKey
                } else everLinked.contains(pairKey)
                val si = fill[i]++; val sj = fill[j]++
                other[si] = j; other[sj] = i
                mirror[si] = sj; mirror[sj] = si
                d2[si] = q; d2[sj] = q
                dist[si] = sqrt(q); dist[sj] = dist[si]
                ever[si] = e; ever[sj] = e
            }
            return RestPairs(start, other, mirror, d2, dist, ever)
        }
    }
}

/**
 * КАНДИДАТЫ КАСАНИЯ В ПОКОЕ, запечённые на тело: для каждой клетки — соседи, с которыми она
 * может перекрыться в позе покоя при каком-нибудь контуре. Записи парные: пара (i, j) лежит
 * и у i, и у j, mirror указывает на вторую половину.
 */
class RestPairs(
    val start: IntArray,
    val other: IntArray,
    val mirror: IntArray,
    /** Квадрат расстояния в позе покоя — как считала прежняя сетка, из разности float. */
    val d2: FloatArray,
    val dist: FloatArray,
    /** Пара связана на целом теле — после разрыва это бывшие соседи. */
    val ever: BooleanArray,
    /**
     * Живые длины (29.11.2026, «без пересборок мира»): частиц со строкой ([start] — по n + 1) и мест пар. Массивы могут
     * быть длиннее — запас ёмкости, который новое тело дописывает без копии всех пар мира (appendRestPairs).
     */
    val n: Int = start.size - 1,
    val total: Int = other.size,
) {
    companion object {
        val EMPTY = RestPairs(IntArray(1), IntArray(0), IntArray(0), FloatArray(0), FloatArray(0), BooleanArray(0))
    }
}



/**
 * Массив на [cap] мест с содержимым нового ([value]; у Float и Boolean — нули): тот же объект, если он этой длины, — заполнение
 * на месте вместо выделения (BoundaryContacts.resize при уплотнении, 30.11.2026).
 */
internal fun FloatArray.refilled(cap: Int): FloatArray = if (size == cap) also { java.util.Arrays.fill(it, 0.0f) } else FloatArray(cap)
internal fun BooleanArray.refilled(cap: Int): BooleanArray = if (size == cap) also { java.util.Arrays.fill(it, false) } else BooleanArray(cap)
internal fun IntArray.refilled(cap: Int, value: Int = 0): IntArray =
    if (size == cap) also { java.util.Arrays.fill(it, value) } else IntArray(cap).also { if (value != 0) java.util.Arrays.fill(it, value) }
