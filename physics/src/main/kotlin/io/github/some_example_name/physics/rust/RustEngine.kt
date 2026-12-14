package io.github.some_example_name.physics

import io.github.some_example_name.physics.rust.RustPhysics
import io.github.some_example_name.physics.rust.RustWorld

/**
 * ФИЗИКА НА RUST В ИГРЕ (docs/RUST_PORT.md, «Rust в игре»): мир на Rust шагает вместо Kotlin, а [PhysicsWorld] остаётся
 * фасадом — те же методы, те же номера тел и частиц, те же биты (Rust = Kotlin побитово, поэтому `.bug` и снимки годятся
 * для обоих движков).
 *
 * Включает его лаунчер Android ([preferRust] = true до создания мира физики; Rust нужен только телефонам — автор 26.11)
 * или `-Dgenomeia.physics.engine=rust` (проверки на ПК: `bugReplayCheck`, тесты). Нет библиотеки или её договор другой —
 * мир молча идёт на Kotlin с теми же битами ([RustPhysics.loadError] скажет почему).
 */
object RustEngine {
    // В TeaVM нет UnsatisfiedLinkError. Весь вызов со старым JNI изолирован здесь,
    // чтобы RustEngineEmu мог убрать и обработчик из графа типов Wasm.
    @JvmName("tryReadSnapshot")
    internal fun tryReadSnapshot(world: RustWorld, input: java.io.DataInput, material: String): Boolean {
        try {
            when (input) {
                is StreamingSnapshotInput -> input.resumeWith(world.readStream(input, input.maxSize, material))
                is SnapshotInput -> input.consumeSection { data, offset -> world.readSection(data, offset, material) }
                else -> return false
            }
        } catch (_: UnsatisfiedLinkError) {
            return false
        }
        return true
    }

    @Volatile var preferRust: Boolean = System.getProperty("genomeia.physics.engine") == "rust"

    /**
     * Пул воркеров Rust для мира, который будет создан: проверок до сна у ждущего воркера (0 — как SpinPhysicsWorkers) и
     * приоритет его потоков (nice, 0 — не трогать). Игра ставит их от своего пула (PlatformTuning): на телефоне спин
     * короткий — иначе ядро греется и сбрасывает частоту, — а приоритет тот же, что у потока симуляции (он — воркер 0).
     * Исполнение: биты от них не зависят.
     */
    @Volatile var workerSpinLimit = 0
    @Volatile var workerNice = 0
    /** Потолок сна ждущего воркера Rust, мкс (0 — 2 мс): на телефоне как у пула игры, чтобы не просыпаться зря. */
    @Volatile var workerParkMaxMicros = 0

    /** Брать ли Rust новому миру: просили, и библиотека загрузилась. */
    val active: Boolean
        get() {
            if (!preferRust) return false
            val ok = RustPhysics.available
            if (!reported) {
                // Один раз за процесс: проверке и игроку нужно видеть, на чём шла физика, а отступ на Kotlin — тихий.
                reported = true
                if (ok) System.err.println("физика: движок Rust")
                else System.err.println("физика: Rust запрошен, но библиотека не загрузилась — Kotlin (${RustPhysics.loadError})")
            }
            return ok
        }

    @Volatile private var reported = false

    /**
     * Движок новых миров этого процесса — для отчёта `.bug` («rust» или «kotlin»), без строки в лог и без загрузки
     * библиотеки, если Rust не просили. Мир у обоих движков побитово один, повтор идёт на любом; поле — чтобы знать, на
     * чём случились падение или тормоза.
     */
    val name: String get() = if (preferRust && RustPhysics.available) "rust" else "kotlin"

    /**
     * Освободить мир Rust, когда сборщик заберёт его фасад [owner]: подстраховка к явному PhysicsWorld.close. Cleaner есть
     * на Android с API 33; раньше — только явный close (игра зовёт его при новой сессии, WorldPhysics.reset).
     */
    fun registerClose(owner: Any, world: RustWorld) {
        try { cleaner.register(owner, world::close) } catch (_: Throwable) { }
    }

    private val cleaner by lazy { java.lang.ref.Cleaner.create() }
}

/**
 * ЗЕРКАЛО МИРА RUST ДЛЯ ИГРЫ. С движком Rust состояние Kotlin ([BodyState]) не считается, но мост игры держит ссылки на
 * его массивы и читает их каждый тик (`WorldPhysics`: позиции и скорости — через [PhysicsWorld.x]…, гибель, рождение,
 * кости, множители и мягкость клеток, касания, хватка, радиус — прямо из `state`). Зеркало — эти массивы, заполненные из
 * мира Rust: целиком после шага и после редких правок (тела, пул, уплотнение, снимок), по одной частице — после правок
 * клетки. Остальное состояние Kotlin при движке Rust пусто; вопросы мира (события шага, контур, сон, топология, тела)
 * идут в мир Rust.
 *
 * Мост пишет в зеркало прямо одно — цели мышц клеток и два признака множителей (WorldPhysics.syncOrganismFast); перед
 * шагом они уходят в Rust ([pushInputs]).
 *
 * ЦЕНА: после шага — 13 копий по n чисел (на 20 тыс. частиц около 0.9 МБ), перед шагом — одна; правка клетки — один
 * вызов JNI; новое тело — копия только его частиц ([pullAppended]). Массивы — с запасом ёмкости, как у массивов частиц
 * Kotlin (Capacity.kt): живая длина — st.n, ссылки меняются, только когда запас кончился (мост берёт их заново после
 * шага и после подсадки — WorldPhysics.publish). Прежде — новые массивы точно по n при каждой смене числа частиц.
 */
internal class RustMirror(private val st: BodyState, private val rust: RustWorld) {
    /** Длина массивов зеркала (не меньше числа частиц), −1 — ещё не заведены. */
    private var capacity = -1

    /** «Организм частицы спит» (PhysicsWorld.isAsleep): игра спрашивает из потока рисования — только зеркало. */
    var asleep = BooleanArray(0)
        private set

    private val cellF = FloatArray(9)
    private val cellI = IntArray(6)

    /** Всё зеркало из мира Rust: после шага и после правок, которые меняют многие частицы. */
    fun pullAll() {
        val n = rust.particleCount
        ensureCapacity(n, keep = false)
        st.n = n
        pullFrom(0)
    }

    /**
     * После нового тела (и подсадки пула частиц): прежние частицы мира новое тело не трогает — оно пишет только свои, а
     * перенумерация упаковки меняет списки связей, не частицы, — поэтому из мира читается только его место [n0, n).
     * Прежде — pullAll: новые массивы по n и копия всего мира на каждое тело (A21s 100k — ~7.5 мс вызова, 01.12.2026).
     */
    fun pullAppended(n0: Int) {
        val n = rust.particleCount
        if (n0 != st.n || n0 > n) { pullAll(); return }
        ensureCapacity(n, keep = true)
        st.n = n
        pullFrom(n0)
    }

    private fun pullFrom(from: Int) {
        rust.read(0, st.px, from); rust.read(1, st.py, from); rust.read(2, st.vx, from); rust.read(3, st.vy, from)
        rust.read(4, st.cellScale, from); rust.read(5, st.cellScaleTarget, from); rust.read(6, st.cellSoftness, from)
        rust.read(7, st.cellGrip, from); rust.read(8, st.radius, from)
        rust.readBools(0, st.cellDead, from); rust.readBools(1, st.cellUnborn, from); rust.readBools(2, st.cellNoContact, from)
        rust.readBools(3, asleep, from)
        rust.readInts(0, st.boneOf, from)
        st.cellScalesOn = rust.cellScalesOn; st.cellScalesMoving = rust.cellScalesMoving
    }

    /** Одна частица [i] после правки клетки между тиками (рождение, гибель, толчок, множитель, мягкость…). */
    fun pullCell(i: Int) {
        rust.readCell(i, cellF, cellI)
        st.px[i] = cellF[0]; st.py[i] = cellF[1]; st.vx[i] = cellF[2]; st.vy[i] = cellF[3]
        st.cellScale[i] = cellF[4]; st.cellScaleTarget[i] = cellF[5]; st.cellSoftness[i] = cellF[6]
        st.cellGrip[i] = cellF[7]; st.radius[i] = cellF[8]
        st.cellDead[i] = cellI[0] != 0; st.cellUnborn[i] = cellI[1] != 0; st.cellNoContact[i] = cellI[2] != 0
        st.boneOf[i] = cellI[3]
        st.cellScalesOn = cellI[4] != 0; st.cellScalesMoving = cellI[5] != 0
    }

    /** Только при ручной тяге за кость. В зеркале есть номера костей, но нет rigidBones.
     * Один проход по номерам без выделений, через JNI читаем только участников кости. */
    fun pullBonePeers(i: Int) {
        val bone = st.boneOf[i]
        for (k in 0 until st.n) {
            if (k != i && st.boneOf[k] == bone) {
                rust.readCell(k, cellF, cellI)
                st.vx[k] = cellF[2]
                st.vy[k] = cellF[3]
            }
        }
    }

    /** Перед шагом: то, что мост пишет прямо в зеркало, — в мир Rust. */
    fun pushInputs() {
        if (st.n == 0) return
        rust.adoptCellScaleTargets(st.cellScaleTarget)
        rust.setCellScaleFlags(st.cellScalesOn, st.cellScalesMoving)
    }

    /** Массивы на [n] частиц: те же, если запаса хватает; иначе — с запасом ([keep] — с прежними значениями). */
    private fun ensureCapacity(n: Int, keep: Boolean) {
        if (capacity >= n) return
        val cap = particleCapacity(maxOf(capacity, 0), n)
        if (keep) {
            st.px = st.px.copyOf(cap); st.py = st.py.copyOf(cap); st.vx = st.vx.copyOf(cap); st.vy = st.vy.copyOf(cap)
            st.cellScale = st.cellScale.copyOf(cap); st.cellScaleTarget = st.cellScaleTarget.copyOf(cap)
            st.cellSoftness = st.cellSoftness.copyOf(cap); st.cellGrip = st.cellGrip.copyOf(cap); st.radius = st.radius.copyOf(cap)
            st.cellDead = st.cellDead.copyOf(cap); st.cellUnborn = st.cellUnborn.copyOf(cap)
            st.cellNoContact = st.cellNoContact.copyOf(cap)
            st.boneOf = st.boneOf.copyOf(cap)
            asleep = asleep.copyOf(cap)
        } else {
            st.px = FloatArray(cap); st.py = FloatArray(cap); st.vx = FloatArray(cap); st.vy = FloatArray(cap)
            st.cellScale = FloatArray(cap); st.cellScaleTarget = FloatArray(cap); st.cellSoftness = FloatArray(cap)
            st.cellGrip = FloatArray(cap); st.radius = FloatArray(cap)
            st.cellDead = BooleanArray(cap); st.cellUnborn = BooleanArray(cap); st.cellNoContact = BooleanArray(cap)
            st.boneOf = IntArray(cap)
            asleep = BooleanArray(cap)
        }
        capacity = cap
    }
}
