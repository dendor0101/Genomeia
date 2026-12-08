package emu.genomeia.physics;

import com.github.xpenatan.gdx.teavm.backends.web.gen.Emulate;
import io.github.some_example_name.physics.BodyState;
import io.github.some_example_name.physics.WorldScale;
import io.github.some_example_name.physics.rust.RustWorld;

/**
 * ВЕБ: ТЕНИ RUST НЕТ (см. {@link RustPhysicsEmu}).
 *
 * Тень включается только свойством JVM -Dgenomeia.physics.rust=shadow, но её код TeaVM видит
 * из конструктора PhysicsWorld, а в нём Runtime.addShutdownHook, java.lang.ref.Cleaner и
 * StackWalker, которых в браузере нет. Здесь они заменены на «тени нет».
 */
@Emulate(valueStr = "io.github.some_example_name.physics.RustShadow", updateCode = true)
public class RustShadowEmu {
    @Emulate
    public RustWorld create(Object owner, BodyState state, WorldScale scale) {
        throw new IllegalStateException("в вебе нет физики на Rust: тень не заводится");
    }

    @Emulate
    private void registerClose(Object owner, RustWorld world) {
    }

    @Emulate
    private java.lang.ref.Cleaner getCleaner() {
        return null;
    }

    @Emulate
    private static java.lang.ref.Cleaner cleaner_delegate$lambda$0() {
        return null;
    }

    @Emulate
    public void checkOp(BodyState k, RustWorld r, long tick) {
    }
}
