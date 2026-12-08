package emu.genomeia.jdk;

import com.github.xpenatan.gdx.teavm.backends.web.gen.Emulate;

/**
 * ВЕБ: java.lang.StrictMath побитово как в JDK — через {@link FdLibm} вместо Math движка JS.
 *
 * Подменяются функции, которые зовёт мир игры (физика, стенды гайда, геометрия редактора генома,
 * посадка организмов уровня, математика Lua): sin, cos, acos, atan, atan2, exp, log, pow и toRadians.
 * У toRadians в TeaVM своя формула (x·π/180, два округления), в JDK — x·DEGREES_TO_RADIANS
 * (одно); на целых градусах они расходятся в последнем бите. Остальные функции StrictMath —
 * как в TeaVM: игра их в мире не зовёт. Новая функция StrictMath в симуляции — сюда же,
 * вместе с переносом в FdLibm и проверкой в FdLibmTest.
 */
@Emulate(value = StrictMath.class, updateCode = true)
public class StrictMathEmu {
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
}
