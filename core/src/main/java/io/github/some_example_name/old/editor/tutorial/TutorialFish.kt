package io.github.some_example_name.old.editor.tutorial

import com.badlogic.gdx.graphics.Color
import io.github.some_example_name.old.cells.ControllerData
import io.github.some_example_name.old.systems.genomics.genome.Action
import io.github.some_example_name.old.systems.genomics.genome.CellAction
import io.github.some_example_name.old.systems.genomics.genome.Genome
import io.github.some_example_name.old.systems.genomics.genome.GenomeStage
import io.github.some_example_name.old.systems.genomics.genome.LinkData

/**
 * ГОТОВАЯ РЫБКА ОБУЧЕНИЯ (просьба автора 06.12.2026): организм, который мог бы получиться у игрока в конце обучения, —
 * его показывают сразу после первого шага, на нём учат шкалу времени и испытание в мире.
 *
 * Только клетки обучения (TutorialSteps.CELL_TYPES). Тело симметрично по длинной оси:
 * - нос — хамелеон, он мигает от синуса;
 * - нейрон «y = t» (часы) и два нейрона «y = c * sin(ax + b)» в противофазе (b = 0 и b = π);
 * - четыре мышцы: две сверху от одного синуса, две снизу от другого — тело чуть извивается;
 * - контроллер (клавиша W) в теле и три хвоста сзади: по W рыбка плывёт вперёд;
 * - два жира по бокам головы, остальное — листья.
 *
 * Собирается кодом, а не лежит файлом: раскладка на шестиугольной сетке ([CELLS]), стадии роста считаются сами. Так
 * её проще менять, и в повтор .bug она приходит та же самая — сборка не зависит ни от чего, кроме этого кода.
 *
 * Стадии: на каждой рождаются клетки, которые не соседствуют друг с другом. Две соседки, рождённые на одной стадии,
 * остались бы без физической связи — связь объявляет новая клетка, и только с уже выросшими (см. GenomeTools: «plan
 * their birth at different stages»). Каждая клетка делится не больше раза за стадию — так устроен геном. Последняя
 * стадия — нейросвязи (мутации уже выросших клеток).
 */
object TutorialFish {

    /** Расстояние между соседями, как у деления в пустом геноме (getEmptyGenome). */
    const val SPACING = 0.6f

    /** Часы: y = t. */
    private const val CLOCK = "time"
    private const val SINE = "sin"

    /** Частота качания: период 2π/4 ≈ 1.6 с — видно глазом, мышцы успевают. */
    private const val SINE_A = 4f

    /** Размах: мышца сжимается и растягивается на четверть (Muscle: сигнал × 0.5) — рыбка извивается чуть-чуть. */
    private const val SINE_C = 0.5f

    /** Сдвиг фазы второго синуса: противофаза. */
    private const val ANTIPHASE = Math.PI.toFloat()

    /**
     * Мышцы ТОЛЬКО СЖИМАЮТСЯ: своя формула y = ax + b переводит качание синуса -0.5..0.5 в -0.5..0, команда мышцы —
     * 0.75..1 (Muscle: 1 + 0.5·y), а не 0.75..1.25. Подёргивание рыбки (автор, 06.12.2026, разбор 06.12): клетки оси
     * (зигота, Controller, лист за ним) касаются и верхних, и нижних мышц, и связь оси берёт команду той стороны, что
     * дальше от 1 (MuscleDriver.strongerScale/weakerScale). При 0.75 против 1.25 обе стороны одинаково далеко, а
     * победителя решает округление float в синусе — и он сменялся на пике сжатия: длина покоя связей оси прыгала на 25 %
     * за тик, дважды за период качания. Это тот же шов, что в TODO («Две мышцы вплотную в противофазе дрожат»). Когда обе
     * стороны только сжимаются, ничья бывает лишь при равных командах — шов непрерывен. Расслабления (смягчения)
     * противоположной стороны больше нет: изгиб держится на сжатии одной стороны. С 07.12 шов чинит и сам закон
     * (MuscleDriver.isSeam: на шве у клетки побеждает сжатие, связь держит 1) — для мышц, которые собирает игрок;
     * у рыбки команды не выше 1, шва нет, и её биты правка закона не меняет по построению.
     */
    private const val MUSCLE_A = 0.5f
    private const val MUSCLE_B = -0.25f

    /**
     * Клетка раскладки. Координаты на шестиугольной сетке: [r] — ряд (0 — ось тела, плюс — вверх), [x2] — удвоенная
     * координата вдоль тела (в соседних рядах клетки сдвинуты на полшага). [parent] — индекс в [CELLS], кто её рождает.
     */
    private class Spec(val x2: Int, val r: Int, val type: String, val parent: Int, val role: Role = Role.PLAIN)

    private enum class Role { PLAIN, CLOCK, SINE_UP, SINE_DOWN }

    /** Голова справа (+x), хвост слева. Пары «верх / низ» идут подряд: стадии растут симметрично. */
    private val CELLS: List<Spec> = run {
        val list = ArrayList<Spec>()
        fun add(x2: Int, r: Int, type: String, parentX2: Int, parentR: Int, role: Role = Role.PLAIN) {
            val parent = list.indexOfFirst { it.x2 == parentX2 && it.r == parentR }
            check(parent >= 0 || list.isEmpty()) { "нет родителя ($parentX2, $parentR)" }
            list += Spec(x2, r, type, parent, role)
        }
        add(0, 0, TutorialSteps.ZYGOTE, 0, 0)
        // Ось тела.
        add(2, 0, TutorialSteps.NEURON, 0, 0, Role.CLOCK)
        add(-2, 0, TutorialSteps.CONTROLLER, 0, 0)
        add(4, 0, TutorialSteps.LEAF, 2, 0)
        add(-4, 0, TutorialSteps.LEAF, -2, 0)
        add(6, 0, TutorialSteps.CHAMELEON, 4, 0)
        add(-6, 0, TutorialSteps.LEAF, -4, 0)
        add(-8, 0, TutorialSteps.TAIL, -6, 0)
        // Бока: сверху (r = 1) и снизу (r = -1).
        for (r in intArrayOf(1, -1)) {
            add(1, r, TutorialSteps.FAT, 0, 0)
            add(-1, r, TutorialSteps.MUSCLE, 0, 0)
        }
        for (r in intArrayOf(1, -1)) {
            add(3, r, TutorialSteps.NEURON, 1, r, if (r > 0) Role.SINE_UP else Role.SINE_DOWN)
            add(-3, r, TutorialSteps.MUSCLE, -1, r)
        }
        for (r in intArrayOf(1, -1)) {
            add(5, r, TutorialSteps.LEAF, 3, r)
            add(-5, r, TutorialSteps.LEAF, -3, r)
        }
        for (r in intArrayOf(1, -1)) add(-7, r, TutorialSteps.TAIL, -5, r)
        // Плавники: второй ряд от оси.
        for (r in intArrayOf(2, -2)) {
            add(0, r, TutorialSteps.LEAF, 1, r / 2)
            add(2, r, TutorialSteps.LEAF, 1, r / 2)
            add(-2, r, TutorialSteps.LEAF, -1, r / 2)
        }
        list
    }

    /** Направление от [a] к соседу [b]: номер k, угол k·60°; -1 — не соседи. */
    private fun direction(a: Spec, b: Spec): Int {
        val dx = b.x2 - a.x2
        val dr = b.r - a.r
        return when {
            dr == 0 && dx == 2 -> 0
            dr == 1 && dx == 1 -> 1
            dr == 1 && dx == -1 -> 2
            dr == 0 && dx == -2 -> 3
            dr == -1 && dx == -1 -> 4
            dr == -1 && dx == 1 -> 5
            else -> -1
        }
    }

    /**
     * Геном рыбки с именем [name]. [colorOf] — цвет клетки по типу (у редактора — цвет типа по умолчанию); null —
     * белый, как у деления без цвета.
     */
    fun genome(name: String, colorOf: (String) -> Color?): Genome {
        val n = CELLS.size
        /** Стадия рождения клетки; у зиготы -1. */
        val bornAt = IntArray(n) { -1 }
        /** Абсолютное направление клетки (от родителя), k·60°. У зиготы 0 — её собственный поворот. */
        val heading = IntArray(n)
        val stages = ArrayList<GenomeStage>()
        val grown = BooleanArray(n).also { it[0] = true }

        var left = n - 1
        while (left > 0) {
            val stage = stages.size
            val actions = HashMap<Int, CellAction>()
            val bornNow = ArrayList<Int>()
            for (i in 1 until n) {
                if (grown[i]) continue
                val spec = CELLS[i]
                if (!grown[spec.parent] || actions.containsKey(spec.parent)) continue
                if (bornNow.any { direction(CELLS[it], spec) >= 0 }) continue
                bornNow += i
                heading[i] = direction(CELLS[spec.parent], spec)
                actions[spec.parent] = CellAction(divide = divide(i, spec, grown, heading, colorOf))
            }
            check(bornNow.isNotEmpty()) { "рыбка не растёт дальше: стадия $stage" }
            for (i in bornNow) { grown[i] = true; bornAt[i] = stage }
            left -= bornNow.size
            stages += GenomeStage(actions)
        }
        stages += GenomeStage(neuralLinks())

        return Genome(version = 24, name = name, stageInstruction = stages, subGenomes = hashMapOf())
    }

    private fun divide(i: Int, spec: Spec, grown: BooleanArray, heading: IntArray, colorOf: (String) -> Color?): Action {
        val parent = spec.parent
        // Угол деления — от направления родителя (DivideManager), в шагах по 60°, от -120° до 180°.
        var turn = Math.floorMod(heading[i] - heading[parent], 6)
        if (turn > 3) turn -= 6
        val links = HashMap<Int, LinkData?>()
        for (j in CELLS.indices) if (grown[j] && direction(CELLS[j], spec) >= 0) links[j] = LinkData(length = SPACING)
        val neuron = spec.type == TutorialSteps.NEURON
        val muscle = spec.type == TutorialSteps.MUSCLE
        val sine = spec.role == Role.SINE_UP || spec.role == Role.SINE_DOWN
        return Action(
            id = i,
            angle = (Math.PI / 3 * turn).toFloat(),
            cellType = spec.type,
            physicalLink = links,
            color = colorOf(spec.type),
            funActivation = when {
                spec.role == Role.CLOCK -> CLOCK
                sine -> SINE
                muscle -> TutorialSteps.LINEAR
                else -> null
            },
            a = when {
                sine -> SINE_A
                muscle -> MUSCLE_A
                neuron -> 1f
                else -> null
            },
            b = when {
                spec.role == Role.SINE_DOWN -> ANTIPHASE
                muscle -> MUSCLE_B
                neuron -> 0f
                else -> null
            },
            c = when {
                sine -> SINE_C
                neuron || muscle -> 0f
                else -> null
            },
            isSum = if (neuron || muscle) true else null,
            special = if (spec.type == TutorialSteps.CONTROLLER) ControllerData("W") else null,
        )
    }

    /** Проводка: часы → синусы, синус сверху → мышцы сверху и нос, синус снизу → мышцы снизу, контроллер → хвосты. */
    private fun wiring(): Map<Int, List<Int>> {
        fun cell(type: String, r: Int? = null) = CELLS.indices.filter { CELLS[it].type == type && (r == null || CELLS[it].r == r) }
        fun role(role: Role) = CELLS.indices.single { CELLS[it].role == role }
        val clock = role(Role.CLOCK)
        val up = role(Role.SINE_UP)
        val down = role(Role.SINE_DOWN)
        return linkedMapOf(
            clock to listOf(up, down),
            up to cell(TutorialSteps.MUSCLE, 1) + cell(TutorialSteps.CHAMELEON),
            down to cell(TutorialSteps.MUSCLE, -1),
            cell(TutorialSteps.CONTROLLER).single() to cell(TutorialSteps.TAIL),
        )
    }

    /**
     * Взрослая рыбка для задания со звёздочкой (TutorialLikeness): клетки на местах шестиугольной сетки (соседи — на
     * [SPACING]) и проводка.
     */
    fun likenessBody(): LikenessBody {
        val n = CELLS.size
        val rowHeight = SPACING * kotlin.math.sqrt(3f) / 2f
        val from = ArrayList<Int>()
        val to = ArrayList<Int>()
        for ((source, targets) in wiring()) for (t in targets) { from += source; to += t }
        return LikenessBody(
            types = Array(n) { CELLS[it].type },
            roles = Array(n) {
                val spec = CELLS[it]
                TutorialLikeness.role(spec.type, when (spec.role) {
                    Role.CLOCK -> CLOCK
                    Role.SINE_UP, Role.SINE_DOWN -> SINE
                    Role.PLAIN -> null
                })
            },
            x = FloatArray(n) { CELLS[it].x2 * SPACING / 2f },
            y = FloatArray(n) { CELLS[it].r * rowHeight },
            linkFrom = from.toIntArray(),
            linkTo = to.toIntArray(),
        )
    }

    /** Нейросвязи — мутации последней стадии по проводке [wiring]. */
    private fun neuralLinks(): Map<Int, CellAction> {
        // Цвет нейросвязи по умолчанию, как у редактора при запуске: не тот, что игрок выбрал себе (рыбка одна у всех).
        val color = Color.CYAN
        return wiring().mapValues { (_, targets) ->
            CellAction(mutate = Action(physicalLink = targets.associateWith {
                LinkData(isNeuronal = true, directedNeuronLink = it, color = color)
            }))
        }
    }

    /** Сколько клеток каждого типа — для проверки (TutorialFishTest). */
    val cellTypes: List<String> get() = CELLS.map { it.type }
}
