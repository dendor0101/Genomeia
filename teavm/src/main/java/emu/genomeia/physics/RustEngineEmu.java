package emu.genomeia.physics;

import com.github.xpenatan.gdx.teavm.backends.web.gen.Emulate;
import io.github.some_example_name.physics.rust.RustWorld;

/**
 * ВЕБ: ФИЗИКИ НА RUST В ИГРЕ НЕТ (см. {@link RustPhysicsEmu}). Освобождение мира Rust через
 * java.lang.ref.Cleaner, которого нет в браузере, — пустое: миров Rust в вебе не бывает.
 */
@Emulate(valueStr = "io.github.some_example_name.physics.RustEngine", updateCode = true)
public class RustEngineEmu {
    @Emulate
    public void registerClose(Object owner, RustWorld world) {
    }

    @Emulate
    private java.lang.ref.Cleaner getCleaner() {
        return null;
    }

    @Emulate
    private static java.lang.ref.Cleaner cleaner_delegate$lambda$0() {
        return null;
    }
}
