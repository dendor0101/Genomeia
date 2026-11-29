package io.github.some_example_name.physics.cuda

import io.github.some_example_name.physics.DT
import io.github.some_example_name.physics.PhysicsWorkers
import io.github.some_example_name.physics.SUBSTEPS
import io.github.some_example_name.physics.exportJoints
import io.github.some_example_name.physics.exportTickInput
import io.github.some_example_name.physics.lab.stands.GenomeBodies
import io.github.some_example_name.physics.velocityFastNow
import java.util.Locale
import kotlin.system.exitProcess

/**
 * РАЗБОР ТИКА КАРТЫ ПОСЛЕ НОВОГО ТЕЛА (29.11, CUDA_PORT.md): на миллионе частиц тик карты сразу после нового тела стоил
 * 0.7–1 с против ~55–90 мс обычного (на 20 тыс. — +19.5 мс). Мир тел геномов (как у стенда событий), тик цепочкой на карте
 * (CudaTick) с заливкой целиком — так устройство заливает мир, когда Kotlin дописал тело полной сборкой блоков. Цена ядер
 * (kernelProfile: событиями CUDA, с ожиданием каждого запуска) первого тика после заливки — до нового тела (широкая фаза у
 * Kotlin годна: обновление по месту) и после (новое число частиц: широкая фаза полной перестройкой), и следующего тика.
 *
 * Запуск: CudaNewBodyProfile [клеток=1000000] [наибольшее тело=1000] [воркеров=8]; миллион — под сторожем памяти (-Xmx24g).
 */
fun main(args: Array<String>) {
    Locale.setDefault(Locale.ROOT)
    val cells = args.getOrNull(0)?.toIntOrNull() ?: 1_000_000
    val maxBody = args.getOrNull(1)?.toIntOrNull() ?: 1000
    val workers = args.getOrNull(2)?.toIntOrNull() ?: 8
    val pool = if (workers > 1) PhysicsWorkers.shared(workers) else null
    val (sw, bodies) = genomeWorld(cells, maxBody, pool)
    val world = sw.world; val st = world.state
    println("NEWBODY мир: частиц ${st.n}, тел ${bodies.size}")
    // Тики Kotlin до замера: касания и широкая фаза у Kotlin живые (как у мира игры к моменту нового тела).
    repeat(2) { world.step() }
    val ptx = CudaDriver::class.java.getResource("/cuda/substep.ptx")?.readText() ?: error("нет substep.ptx")
    val h = DT / SUBSTEPS
    CudaDriver.open().use { cu ->
        cu.usePrimaryContext(cu.device(0))
        CudaSubstep(cu, ptx).use { gpu ->
            val chain = CudaTick(gpu, h)
            fun profiled(label: String, upload: Boolean) {
                if (upload) chain.start(st)
                sw.stepInputs()
                val input = st.exportTickInput(); val joints = st.exportJoints(); val fast = st.velocityFastNow(0)
                gpu.driver.synchronize()
                val prof = HashMap<String, DoubleArray>()
                gpu.driver.kernelProfile = prof
                // Время — только для замера.
                val t = System.nanoTime()
                try { chain.tick(input, joints, fast); gpu.driver.synchronize() } finally { gpu.driver.kernelProfile = null }
                val ms = (System.nanoTime() - t) / 1e6
                val total = prof.values.sumOf { it[0] }
                println("NEWBODY $label: тик %.1f мс, по ядрам %.1f мс (флаги карты ${gpu.errors()}, нехватка места ${chain.overflow()})"
                    .format(ms, total))
                for ((name, v) in prof.entries.sortedByDescending { it.value[0] }.take(14))
                    println("  %-26s %9.2f мс, запусков %5.0f, %8.1f мкс на запуск".format(name, v[0], v[1], 1000 * v[0] / v[1]))
            }
            profiled("первый тик после заливки, до нового тела", upload = true)
            profiled("второй тик, до нового тела", upload = false)
            val box = sw.contentBox()
            val shape = GenomeBodies.shape(GenomeBodies.entries.filter { it.cells in 100..300 }.minBy { it.slug }.slug)
            sw.body(shape, box[2] + 40.0, box[1] - 40.0)
            println("NEWBODY новое тело: частиц стало ${st.n}")
            profiled("первый тик после заливки, после нового тела", upload = true)
            profiled("второй тик, после нового тела", upload = false)
            chain.close()
        }
    }
    exitProcess(0) // общий пул воркеров живёт до конца процесса
}
