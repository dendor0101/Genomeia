package emu.genomeia.physics;

import com.github.xpenatan.gdx.teavm.backends.web.gen.Emulate;

/**
 * ВЕБ: ЯДРА ФИЗИКИ НА RUST НЕТ.
 *
 * В браузере нет нативных библиотек, а в библиотеке TeaVM — System.load/loadLibrary: сборка
 * веба падала на одном их упоминании в RustPhysics.available и на нативных методах без тела,
 * хотя до Rust дело в вебе не доходит никогда (его включают только свойства JVM и лаунчер
 * Android, а без библиотеки available = false).
 *
 * Подмена механизмом gdx-teavm (@Emulate, updateCode = true): в собранный веб вместо тела
 * лямбды ленивого `available` идёт «библиотеки нет», и всё идёт по Kotlin, как на iOS и на ПК
 * без Rust; нативные методы, до которых TeaVM добирается через RustWorld, получают тело-ошибку.
 * Сам :physics не меняется: на ПК и телефоне работает прежний код.
 *
 * Имена и сигнатуры — из javap -p RustPhysics. Если они сменятся, подмена не найдёт метод, и
 * сборка веба снова упадёт на System.load или нативном методе — тихо сломаться не может.
 */
@Emulate(valueStr = "io.github.some_example_name.physics.rust.RustPhysics", updateCode = true)
public class RustPhysicsEmu {
    @Emulate
    private static boolean available_delegate$lambda$0() {
        return false;
    }

    @Emulate public static long worldCreate(double[] a, boolean b, float c, float d) { throw new UnsupportedOperationException("в вебе нет физики на Rust"); }

    @Emulate public static void worldDestroy(long w) { throw new UnsupportedOperationException("в вебе нет физики на Rust"); }

    @Emulate
    public static int worldAddBody(long w, int a, float[] b, float[] c, float[] d, boolean[] e, boolean[] f, int[] g,
                                   int[] h, int[] i, int[] j, int[] k, float[] l, int[] m, int[] n, int[] o, int[] p,
                                   float q, int[] r, int[] s, boolean[] t, boolean[] u) { throw new UnsupportedOperationException("в вебе нет физики на Rust"); }

    @Emulate public static byte[] worldSnapshotWrite(long w, String s) { throw new UnsupportedOperationException("в вебе нет физики на Rust"); }

    @Emulate public static void worldSnapshotRead(long w, byte[] b, String s) { throw new UnsupportedOperationException("в вебе нет физики на Rust"); }
    @Emulate public static int worldSnapshotReadSection(long w, byte[] b, int offset, String s) { throw new UnsupportedOperationException("в вебе нет физики на Rust"); }
    @Emulate public static byte[] worldSnapshotReadStream(long w, java.io.DataInputStream in, int size, String s) { throw new UnsupportedOperationException("в вебе нет физики на Rust"); }

    @Emulate
    public static int worldAddFree(long w, float a, float b, float c, float d, float e, float f, float g) { throw new UnsupportedOperationException("в вебе нет физики на Rust"); }

    @Emulate public static void worldSyncParams(long w, double[] a, float b, float c, int d) { throw new UnsupportedOperationException("в вебе нет физики на Rust"); }

    @Emulate public static void worldStep(long w, float dt) { throw new UnsupportedOperationException("в вебе нет физики на Rust"); }

    @Emulate public static byte[] worldDigest(long w) { throw new UnsupportedOperationException("в вебе нет физики на Rust"); }

    @Emulate public static void worldRead(long w, int what, float[] out, int n) { throw new UnsupportedOperationException("в вебе нет физики на Rust"); }

    @Emulate public static void worldReadBools(long w, int what, boolean[] out, int n) { throw new UnsupportedOperationException("в вебе нет физики на Rust"); }

    @Emulate public static void worldReadInts(long w, int what, int[] out, int n) { throw new UnsupportedOperationException("в вебе нет физики на Rust"); }

    @Emulate public static void worldReadCell(long w, int cell, float[] f, int[] i) { throw new UnsupportedOperationException("в вебе нет физики на Rust"); }

    @Emulate public static void worldAdopt(long w, int what, float[] values) { throw new UnsupportedOperationException("в вебе нет физики на Rust"); }

    @Emulate
    public static double worldCall(long w, int op, int a, int b, double c, double d, double e, double f) { throw new UnsupportedOperationException("в вебе нет физики на Rust"); }
}
