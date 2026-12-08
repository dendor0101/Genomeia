package emu.genomeia.physics;

import io.github.some_example_name.physics.PhysicsJob;
import io.github.some_example_name.physics.PhysicsWorkers;

/** Все куски стадии физики — по порядку в вызывающем потоке; воркер всегда 0. Только веб. */
public final class SerialPhysicsWorkers implements PhysicsWorkers {
    public static final SerialPhysicsWorkers INSTANCE = new SerialPhysicsWorkers();

    private SerialPhysicsWorkers() {
    }

    @Override
    public int getCount() {
        return 1;
    }

    @Override
    public void run(int chunks, PhysicsJob job) {
        for (int k = 0; k < chunks; k++) job.run(k, 0);
    }

    @Override
    public void shutdown() {
    }
}
