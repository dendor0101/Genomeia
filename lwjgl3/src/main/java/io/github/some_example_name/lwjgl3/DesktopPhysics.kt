package io.github.some_example_name.lwjgl3

import io.github.some_example_name.old.core.PhysicsDevice
import io.github.some_example_name.physics.cuda.CudaTickDevice

/**
 * Физика мира на видеокарте для ПК (этап 5 опыта с CUDA, docs/CUDA_PORT.md): если есть карта NVIDIA с драйвером и ядра в
 * сборке — PhysicsDevice.factory, и в настройках появляется выключатель. Проверка карты (загрузка драйвера и cuInit,
 * сотни миллисекунд) — в фоне, чтобы не задерживать запуск: до её конца выключателя просто нет.
 */
object DesktopPhysics {
    @JvmStatic fun install() {
        val probe = Thread({
            if (CudaTickDevice.available()) PhysicsDevice.factory = { CudaTickDevice() }
        }, "cuda-probe")
        probe.isDaemon = true
        probe.start()
    }

    /** Сразу, в этом потоке (проверки: повтор .bug на карте). true — карта есть. */
    @JvmStatic fun installNow(): Boolean {
        if (!CudaTickDevice.available()) return false
        PhysicsDevice.factory = { CudaTickDevice() }
        return true
    }
}
