package emu.genomeia.jdk;

import com.github.xpenatan.gdx.teavm.backends.web.gen.Emulate;

/**
 * ВЕБ: java.lang.Math (и kotlin.math, который в него ведёт) — через {@link FdLibm}, а не через Math
 * движка JavaScript.
 *
 * ЗАЧЕМ
 * -----
 * Ядро зовёт kotlin.math.atan2 в командах редактора генома (DivideCellCommand, MoveCellCommand,
 * ToEditorDataMapper) и в росте тела (Morphogenesis), sin/cos/exp/pow — в формулах нейронов и
 * клеток. В JDK Math.atan2/acos/atan — это ровно StrictMath (fdlibm); в браузере TeaVM отдаёт их
 * движку JS, и тот считает иначе (см. FdLibm). Хуже того, движки разных браузеров считают по-разному
 * и между собой: игрок в Chrome и игрок в Firefox получили бы разные миры.
 *
 * С подменой atan2/acos/atan совпадают с ПК побитово. sin/cos/exp/log/pow на ПК HotSpot считает
 * своими встроенными функциями (не fdlibm), и они могут расходиться с fdlibm на последний бит
 * double — тот же открытый риск, что ПК ↔ Android (CLAUDE.md, «Детерминизм»); в мир это попадает
 * только после округления до float, где расхождений на замере 28.11 не нашлось. Здесь они — fdlibm,
 * как на Android, и одинаковые во всех браузерах.
 */
@Emulate(value = Math.class, updateCode = true)
public class MathEmu {
    @Emulate
    public static double sin(double a) {
        return FdLibm.sin(a);
    }

    @Emulate
    public static double cos(double a) {
        return FdLibm.cos(a);
    }

    @Emulate
    public static double acos(double a) {
        return FdLibm.acos(a);
    }

    @Emulate
    public static double atan(double a) {
        return FdLibm.atan(a);
    }

    @Emulate
    public static double atan2(double y, double x) {
        return FdLibm.atan2(y, x);
    }

    @Emulate
    public static double exp(double a) {
        return FdLibm.exp(a);
    }

    @Emulate
    public static double log(double a) {
        return FdLibm.log(a);
    }

    @Emulate
    public static double pow(double a, double b) {
        return FdLibm.pow(a, b);
    }

    @Emulate
    public static double toRadians(double angdeg) {
        return angdeg * 0.017453292519943295;
    }

    @Emulate
    public static double toDegrees(double angrad) {
        return angrad * 57.29577951308232;
    }

    /**
     * Как Math.round(float) в JDK: ближайшее целое, половина — вверх (к +∞). В TeaVM —
     * (int)(x + signum(x)·0.5): round(-2.5f) там -3, а в JDK -2.
     */
    @Emulate
    public static int round(float a) {
        // По определению: floor и сравнение остатка с половиной. a - floor(a) точно (числа
        // в пределах единицы друг от друга), NaN → 0 и насыщение — от приведения (int), как в JDK.
        float f = (float) Math.floor(a);
        return (int) (a - f >= 0.5f ? f + 1f : f);
    }

    /** Как Math.round(double) в JDK (см. {@link #round(float)}). */
    @Emulate
    public static long round(double a) {
        double f = Math.floor(a);
        return (long) (a - f >= 0.5 ? f + 1.0 : f);
    }
}
