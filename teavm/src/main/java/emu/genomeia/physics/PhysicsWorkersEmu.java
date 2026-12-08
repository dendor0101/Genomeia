package emu.genomeia.physics;

import com.github.xpenatan.gdx.teavm.backends.web.gen.Emulate;
import io.github.some_example_name.physics.PhysicsWorkers;

/**
 * ВЕБ: СВОЕГО ПУЛА У БИБЛИОТЕКИ ФИЗИКИ НЕТ.
 *
 * PhysicsWorkers.shared — пул стендов на потоках (SpinPhysicsWorkers: AtomicIntegerArray,
 * LockSupport). Игра им не пользуется — у неё обёртка над своим пулом (GamePhysicsWorkers), но
 * TeaVM видит его из значений по умолчанию BodyState и PhysicsWorld. В браузере потоков нет,
 * поэтому здесь «пул» на один поток ({@link SerialPhysicsWorkers}). Результат тот же — стадии
 * пишут только в свой кусок (договор PhysicsWorkers).
 */
@Emulate(valueStr = "io.github.some_example_name.physics.PhysicsWorkers$Companion", updateCode = true)
public class PhysicsWorkersEmu {
    @Emulate
    public synchronized PhysicsWorkers shared(int count) {
        return SerialPhysicsWorkers.INSTANCE;
    }
}
