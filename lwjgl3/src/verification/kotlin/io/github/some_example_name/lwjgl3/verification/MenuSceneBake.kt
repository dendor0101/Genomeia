package io.github.some_example_name.lwjgl3.verification

import com.badlogic.gdx.ApplicationListener
import com.badlogic.gdx.Gdx
import com.badlogic.gdx.backends.lwjgl3.Lwjgl3Application
import com.badlogic.gdx.backends.lwjgl3.Lwjgl3ApplicationConfiguration
import io.github.some_example_name.lwjgl3.DesktopFileProvider
import io.github.some_example_name.old.core.SingleThreadWorld
import io.github.some_example_name.old.features.worldeditor.WorldGenerator
import io.github.some_example_name.old.features.worldeditor.WorldSpec
import io.github.some_example_name.old.features.worldeditor.WorldTerrainManager
import io.github.some_example_name.old.game.MyGame
import io.github.some_example_name.old.physics.bridge.PHYSICS_PER_GAME
import io.github.some_example_name.old.systems.genomics.OrganismSpawner
import io.github.some_example_name.old.systems.genomics.genome.decodeGenome
import io.github.some_example_name.old.systems.physics.CollisionManager
import java.io.File
import java.util.Locale
import kotlin.math.hypot
import kotlin.system.exitProcess

/**
 * ГОТОВАЯ СЦЕНА ФОНА МЕНЮ: мир, где организмы уже выросли (MenuScene, ассет menu/scene.map).
 *
 * Меню раньше сажало зиготы и растило их у игрока на глазах: первые минуты фон пуст, а тело,
 * выросшее без опоры, ложится как придётся (кости застывают в форме на момент мутации). Здесь
 * сцена растёт заранее, в отдельном мире на один поток (SingleThreadWorld — тот же, что у меню),
 * и каждая рождённая клетка держится пружиной на своём месте позы редактора, пока организм не
 * вырастет (приём записи роликов 02.12, VideoScenario.pinGrowing): кости и жгутики прямые.
 * Потом опоры сняты, сцена живёт [Scene.settle] тиков сама и пишется тем же форматом, что миры
 * игрока (MapSave.saveFile).
 *
 * Сразу после записи файл грузится в чистый мир и живёт [Scene.check] тиков так, как будет жить
 * в меню: печатается, сколько клеток у каждого организма и куда он уплыл (центр рамки) — по этому
 * видно, не уходит ли кто из кадра и не рвётся ли.
 *
 * Запуск: gradlew :lwjgl3:menuSceneBake [-Pscene=docs/menu-scene/scene.txt] [-Pout=assets/menu/scene.map]
 * Описание сцены — текст, см. docs/menu-scene/scene.txt. Пересобирать после смены формата сохранения
 * (MapSave.FORMAT_VERSION, поля сущностей, снимок физики): старый файл меню не прочитает и
 * откатится к посадке зигот (MenuScene.load).
 */
fun main(args: Array<String>) {
    Locale.setDefault(Locale.ROOT)
    val scene = Scene.parse(File(args.getOrElse(0) { "docs/menu-scene/scene.txt" }))
    val out = File(args.getOrElse(1) { "assets/menu/scene.map" })
    val config = Lwjgl3ApplicationConfiguration().apply {
        setPreferencesConfig(java.nio.file.Files.createTempDirectory("genomeia-verification-").toString(), com.badlogic.gdx.Files.FileType.Absolute)
        setTitle("Genomeia — сцена фона меню")
        setWindowedMode(480, 360)
        useVsync(false)
        setOpenGLEmulation(Lwjgl3ApplicationConfiguration.GLEmulation.GL30, 3, 3)
    }
    Lwjgl3Application(MenuSceneBake(MyGame(DesktopFileProvider()), scene, out), config)
    exitProcess(MenuSceneBake.exitCode)
}

/** Сцена из текстового файла: по строке на настройку, `#` — комментарий. */
private class Scene(
    val size: Int,
    val seed: Long,
    val dayNight: Int,
    val interpolate: Int,
    /** Капля: центр x, y, радиус чистой воды и радиус, за которым сплошной камень; null — без берега. */
    val pool: FloatArray?,
    /** Круги, где террейн убран: x, y, радиус в клетках мира. */
    val clears: List<FloatArray>,
    /** Круги, где террейн добавлен (камни): x, y, радиус. */
    val rocks: List<FloatArray>,
    val organisms: List<Placement>,
    val maxGrow: Int,
    val settle: Int,
    val check: Int,
    /** Куда выгрузить карту камня текстом (`#` камень, `.` вода, строка 0 — низ мира) — для подбора расстановки. */
    val dumpMap: File?
) {
    class Placement(val genome: File, val x: Float, val y: Float)

    companion object {
        fun parse(file: File): Scene {
            var size = 48; var seed = 12L; var dayNight = WorldGenerator.DEFAULT_DAY_NIGHT
            var interpolate = WorldGenerator.DEFAULT_INTERPOLATE
            var maxGrow = 6000; var settle = 300; var check = 9000
            val clears = ArrayList<FloatArray>(); val rocks = ArrayList<FloatArray>()
            var pool: FloatArray? = null
            var dumpMap: File? = null
            val organisms = ArrayList<Placement>()
            for (raw in file.readLines()) {
                val line = raw.substringBefore('#').trim()
                if (line.isEmpty()) continue
                // Имя генома может содержать пробелы: путь — всё между словом и двумя числами в конце.
                val w = line.split(Regex("\\s+"))
                when (w[0]) {
                    "size" -> size = w[1].toInt()
                    "terrain" -> { seed = w[1].toLong(); dayNight = w[2].toInt(); interpolate = w[3].toInt() }
                    "pool" -> pool = floatArrayOf(w[1].toFloat(), w[2].toFloat(), w[3].toFloat(), w[4].toFloat())
                    "clear" -> clears += floatArrayOf(w[1].toFloat(), w[2].toFloat(), w[3].toFloat())
                    "rock" -> rocks += floatArrayOf(w[1].toFloat(), w[2].toFloat(), w[3].toFloat())
                    "organism" -> organisms += Placement(
                        File(w.subList(1, w.size - 2).joinToString(" ")), w[w.size - 2].toFloat(), w[w.size - 1].toFloat())
                    "maxGrow" -> maxGrow = w[1].toInt()
                    "settle" -> settle = w[1].toInt()
                    "check" -> check = w[1].toInt()
                    "dumpMap" -> dumpMap = File(w.subList(1, w.size).joinToString(" "))
                    else -> error("${file.name}: непонятная строка «$raw»")
                }
            }
            return Scene(size, seed, dayNight, interpolate, pool, clears, rocks, organisms, maxGrow, settle, check, dumpMap)
        }
    }
}

private class MenuSceneBake(
    private val game: MyGame,
    private val scene: Scene,
    private val out: File
) : ApplicationListener by game {

    private var frames = 0

    override fun render() {
        game.render()
        // Пара кадров меню — DIGameGlobalContainer и ассеты уже готовы; дальше всё в одном кадре.
        if (++frames != 5) return
        try {
            bake()
            verify()
        } catch (e: Throwable) {
            e.printStackTrace()
            exitCode = 1
        }
        Gdx.app.exit()
    }

    private fun bake() {
        val world = SingleThreadWorld(scene.size, interactive = false)
        val map = buildTerrain(world)
        val spawner = OrganismSpawner(world.organEntity, world.cellEntity, world.genomeManager, world.zygote)
        val genomeIndex = HashMap<String, Int>()
        val names = ArrayList<String>()
        for (p in scene.organisms) {
            val gi = genomeIndex.getOrPut(p.genome.path) { world.genomeManager.addSavedGenome(decodeGenome(p.genome.readBytes())) }
            val cell = spawner.spawn(gi, p.x, p.y, world.zygote.defaultColor.toIntBits(), CollisionManager.PARTICLE_MAX_RADIUS, 1f, 0f)
            check(world.cellEntity.organIndex[cell] == names.size) { "номера организмов идут не по порядку посадки" }
            names += p.genome.nameWithoutExtension
        }
        val pins = Pins(world)
        // Первый тик заводит тела в мосту физики всей раскладкой позы редактора — по ней видно,
        // где тело будет, когда вырастет. Удержанные опорой тела, выросшие друг в друге, давят
        // друг друга и рвутся (первая сцена 03.12: Inchworm 153 → 86 клеток) — это ошибка расстановки.
        world.simulationSystem.updateTick()
        var tick = 1
        pins.update(tick)
        checkLayout(world, names, map)
        while (tick < scene.maxGrow && !pins.allReleased()) {
            world.simulationSystem.updateTick()
            tick++
            pins.update(tick)
        }
        println("рост: $tick тиков" + if (!pins.allReleased()) " — НЕ ВСЕ ВЫРОСЛИ за maxGrow" else "")
        repeat(scene.settle) { world.simulationSystem.updateTick() }
        println("после роста и ${scene.settle} тиков сами:")
        report(world, names)
        out.parentFile?.mkdirs()
        world.mapSave.saveFile(Gdx.files.absolute(out.absolutePath))
        println("записано ${out.path}: ${out.length() / 1024} КБ")
        world.dispose()
    }

    /** Сцена из файла живёт так, как будет жить в меню. */
    private fun verify() {
        if (scene.check <= 0) return
        val world = SingleThreadWorld(scene.size, interactive = false)
        world.mapSave.loadFile(Gdx.files.absolute(out.absolutePath))
        val names = scene.organisms.map { it.genome.nameWithoutExtension }
        val step = maxOf(1, scene.check / 4)
        for (t in 1..scene.check) {
            world.simulationSystem.updateTick()
            if (t % step == 0) {
                println("загружено + $t тиков (${t / MENU_UPS / 60} мин ${t / MENU_UPS % 60} с в меню):")
                report(world, names)
            }
        }
        world.dispose()
    }

    private fun buildTerrain(world: SingleThreadWorld): Array<BooleanArray> {
        val scale = WorldSpec.MAP_CELLS_PER_WORLD_CELL
        val side = (scene.size * scale).toInt()
        val dayNight = WorldGenerator.GENERATOR_DAY_NIGHT
        val interpolate = WorldGenerator.GENERATOR_INTERPOLATE
        val map = try {
            WorldGenerator.GENERATOR_DAY_NIGHT = scene.dayNight
            WorldGenerator.GENERATOR_INTERPOLATE = scene.interpolate
            WorldGenerator().generateWorld(side, side, scene.seed)
        } finally {
            WorldGenerator.GENERATOR_DAY_NIGHT = dayNight
            WorldGenerator.GENERATOR_INTERPOLATE = interpolate
        }
        for (y in 0 until side) for (x in 0 until side) {
            val wx = x / scale; val wy = y / scale
            // Берег капли: внутри inner — вода, снаружи outer — камень, между ними решает генератор —
            // кромка неровная, как у настоящего края препарата, а не циркульный круг.
            scene.pool?.let { (cx, cy, inner, outer) ->
                val d = hypot(wx - cx, wy - cy)
                if (d < inner) map[y][x] = false else if (d > outer) map[y][x] = true
            }
            if (scene.clears.any { hypot(wx - it[0], wy - it[1]) < it[2] }) map[y][x] = false
            if (scene.rocks.any { hypot(wx - it[0], wy - it[1]) < it[2] }) map[y][x] = true
        }
        scene.dumpMap?.let { f ->
            f.parentFile?.mkdirs()
            f.writeText("клеток карты на клетку мира: $scale\n" +
                map.joinToString("\n") { row -> row.joinToString("") { if (it) "#" else "." } } + "\n")
            println("карта камня: ${f.path}")
        }
        // Посадка на террейн — тело внутри камня: сразу ошибка, а не странный фон.
        for (p in scene.organisms) check(!map[(p.y * scale).toInt()][(p.x * scale).toInt()]) {
            "${p.genome.name} посажен на террейн (${p.x}, ${p.y})"
        }
        WorldTerrainManager(world.particleEntity, world.substancesEntity).apply {
            this.map = map
            initWorld(gridWidth = scene.size, gridHeight = scene.size)
        }
        return map
    }

    /** Рамка тела в позе редактора (все частицы, и нерождённые) в единицах игры: minX, minY, maxX, maxY. */
    private fun bodyBox(world: SingleThreadWorld, organ: Int): FloatArray {
        val bridge = world.worldPhysics.bridge
        val n = checkNotNull(world.organEntity.arenaLayout[organ]).cellsInLayout
        val box = floatArrayOf(Float.MAX_VALUE, Float.MAX_VALUE, -Float.MAX_VALUE, -Float.MAX_VALUE)
        for (s in 0 until n) {
            val p = bridge.particleOf(organ, s)
            val x = bridge.world.x[p] / PHYSICS_PER_GAME + bridge.originX
            val y = bridge.world.y[p] / PHYSICS_PER_GAME + bridge.originY
            box[0] = minOf(box[0], x); box[1] = minOf(box[1], y); box[2] = maxOf(box[2], x); box[3] = maxOf(box[3], y)
        }
        return box
    }

    /** Тела будущей сцены не пересекаются друг с другом (с запасом [GAP]) и с камнем. */
    private fun checkLayout(world: SingleThreadWorld, names: List<String>, map: Array<BooleanArray>) {
        val boxes = names.indices.map { bodyBox(world, it) }
        val problems = ArrayList<String>()
        for ((i, b) in boxes.withIndex()) {
            println("  рамка %-14s (%5.1f, %5.1f)–(%5.1f, %5.1f)".format(names[i], b[0], b[1], b[2], b[3]))
            for (j in 0 until i) {
                val c = boxes[j]
                if (b[0] - GAP < c[2] && c[0] - GAP < b[2] && b[1] - GAP < c[3] && c[1] - GAP < b[3]) {
                    problems += "${names[i]} и ${names[j]} пересекаются"
                }
            }
            val scale = WorldSpec.MAP_CELLS_PER_WORLD_CELL
            val side = map.size
            var rock = false
            for (y in ((b[1] - 1) * scale).toInt()..((b[3] + 1) * scale).toInt())
                for (x in ((b[0] - 1) * scale).toInt()..((b[2] + 1) * scale).toInt())
                    if (y !in 0 until side || x !in 0 until side || map[y][x]) rock = true
            if (rock) problems += "${names[i]} залезает на камень"
        }
        check(problems.isEmpty()) { "расстановка сцены: ${problems.joinToString("; ")}" }
    }

    private fun report(world: SingleThreadWorld, names: List<String>) {
        val organs = world.organEntity
        val cells = world.cellEntity
        val bridge = world.worldPhysics.bridge
        for (o in names.indices) {
            val layout = organs.arenaLayout[o]
            if (!organs.isAlive[o] || layout == null || !bridge.hasBody(o)) {
                println("  %2d %-14s погиб".format(o, names[o]))
                continue
            }
            var alive = 0
            var minX = Float.MAX_VALUE; var minY = Float.MAX_VALUE; var maxX = -Float.MAX_VALUE; var maxY = -Float.MAX_VALUE
            val base = organs.cellArenaBase[o]
            for (s in 0 until layout.cellsInLayout) {
                if (!cells.isAlive[base + s]) continue
                alive++
                val p = bridge.particleOf(o, s)
                val x = bridge.world.x[p] / PHYSICS_PER_GAME + bridge.originX
                val y = bridge.world.y[p] / PHYSICS_PER_GAME + bridge.originY
                minX = minOf(minX, x); maxX = maxOf(maxX, x); minY = minOf(minY, y); maxY = maxOf(maxY, y)
            }
            println("  %2d %-14s клеток %4d/%-4d центр (%5.1f, %5.1f) размер %4.1f×%-4.1f%s".format(
                o, names[o], alive, layout.cellsInLayout, (minX + maxX) / 2, (minY + maxY) / 2, maxX - minX, maxY - minY,
                if (organs.alreadyGrownUp[o]) "" else " растёт"))
        }
    }

    /**
     * Опора растущего тела — копия VideoScenario.pinGrowing (ветка ouroboros-video, 02.12): при
     * подсадке мост заводит всё тело раскладкой позы покоя вокруг зиготы, нерождённые частицы стоят
     * на своих местах — их и берём в первый тик. Рождённая клетка держится на месте через
     * [AFTER_BIRTH_TICKS] (связи дорастают, сразу на место — короткая связь рвётся); через
     * [RELEASE_TICKS] после взросления опоры сняты.
     */
    private class Pins(private val world: SingleThreadWorld) {
        private val organs = world.organEntity
        private val count = organs.aliveList.size
        private val homeX = arrayOfNulls<FloatArray>(count)
        private val homeY = arrayOfNulls<FloatArray>(count)
        private val bornTick = arrayOfNulls<IntArray>(count)
        private val held = arrayOfNulls<BooleanArray>(count)
        private val grownTick = IntArray(count) { -1 }
        private val released = BooleanArray(count)

        fun allReleased() = released.all { it }

        fun update(tick: Int) {
            val cells = world.cellEntity
            val bridge = world.worldPhysics.bridge
            val physics = bridge.world
            for (o in 0 until count) {
                if (released[o]) continue
                if (!organs.isAlive[o] || !bridge.hasBody(o)) { released[o] = true; continue }
                val layout = organs.arenaLayout[o] ?: continue
                val n = layout.cellsInLayout
                if (homeX[o] == null) {
                    homeX[o] = FloatArray(n) { physics.x[bridge.particleOf(o, it)] }
                    homeY[o] = FloatArray(n) { physics.y[bridge.particleOf(o, it)] }
                    bornTick[o] = IntArray(n) { -1 }
                    held[o] = BooleanArray(n)
                }
                val h = held[o]!!
                if (grownTick[o] < 0 && organs.alreadyGrownUp[o]) grownTick[o] = tick
                if (grownTick[o] >= 0 && tick - grownTick[o] >= RELEASE_TICKS) {
                    for (s in 0 until n) if (h[s]) physics.setHome(bridge.particleOf(o, s), 0f, 0f, 0f)
                    released[o] = true
                    continue
                }
                val base = organs.cellArenaBase[o]
                val born = bornTick[o]!!
                for (s in 0 until n) {
                    if (h[s] || !cells.isAlive[base + s]) continue
                    if (born[s] < 0) born[s] = tick
                    if (tick - born[s] < AFTER_BIRTH_TICKS) continue
                    physics.setHome(bridge.particleOf(o, s), homeX[o]!![s], homeY[o]!![s], COMPLIANCE)
                    h[s] = true
                }
            }
        }
    }

    companion object {
        var exitCode = 0
        /** Темп фона меню (MenuViewModel.SCENE_MAX_UPS) — только для подписи времени в отчёте. */
        const val MENU_UPS = 15
        const val COMPLIANCE = 1e-12f
        const val RELEASE_TICKS = 20
        const val AFTER_BIRTH_TICKS = 16
        /** Запас между рамками тел, клеток мира: ткань по краю рамки ещё толщиной в радиус клетки. */
        const val GAP = 1.5f
    }
}
