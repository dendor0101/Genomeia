package emu.genomeia.jdk;

import static org.junit.Assert.assertEquals;

import java.util.SplittableRandom;
import org.junit.Test;

/**
 * FdLibm (StrictMath веба) обязан давать ровно биты java.lang.StrictMath JDK: иначе мир в браузере
 * расходится с ПК (см. FdLibm). Аргументы — диапазоны, в которых их зовёт игра, плюс широкие
 * (вплоть до огромных углов, где работает kernelRemPio2) и особые значения.
 */
public class FdLibmTest {
    private static final int N = 2_000_000;

    private static void same(String what, double x, double expected, double actual) {
        assertEquals(what + "(" + x + ")", Double.doubleToRawLongBits(expected), Double.doubleToRawLongBits(actual));
    }

    private static void same2(String what, double x, double y, double expected, double actual) {
        assertEquals(what + "(" + x + ", " + y + ")", Double.doubleToRawLongBits(expected), Double.doubleToRawLongBits(actual));
    }

    /** Случайное double: то в рабочем диапазоне, то с любым показателем. */
    private static double arg(SplittableRandom r, double span) {
        switch (r.nextInt(4)) {
            case 0: return (r.nextDouble() - 0.5) * 2.0 * span;
            case 1: return (r.nextDouble() - 0.5) * 20.0;
            case 2: return Double.longBitsToDouble(r.nextLong());
            default: return (r.nextDouble() - 0.5) * 1e-6;
        }
    }

    private static final double[] SPECIAL = {
        0.0, -0.0, 1.0, -1.0, 0.5, -0.5, 2.0, -2.0, 3.0, 10.0, 1e-300, -1e-300, Double.MIN_VALUE, -Double.MIN_VALUE,
        Double.MIN_NORMAL, Double.MAX_VALUE, -Double.MAX_VALUE, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY,
        Double.NaN, Math.PI, -Math.PI, Math.PI / 2, Math.PI / 3, 4 * Math.PI / 3, 1e6, 1e22, -1e22, 1e300, 0.1, 1.5,
        2.4375, 0.4375, 1.1875, 7.0 / 16, 11.0 / 16, 19.0 / 16, 1e-20, 1 + 1e-15, 1 - 1e-16, 0.9999999, 1.0000001,
    };

    @Test
    public void sinCosAcosLikeStrictMath() {
        SplittableRandom r = new SplittableRandom(1);
        for (int i = 0; i < N; i++) {
            double x = arg(r, 1e4);
            same("sin", x, StrictMath.sin(x), FdLibm.sin(x));
            same("cos", x, StrictMath.cos(x), FdLibm.cos(x));
            double c = r.nextInt(8) == 0 ? arg(r, 2) : r.nextDouble() * 2.0 - 1.0;
            same("acos", c, StrictMath.acos(c), FdLibm.acos(c));
        }
        for (double x : SPECIAL) {
            same("sin", x, StrictMath.sin(x), FdLibm.sin(x));
            same("cos", x, StrictMath.cos(x), FdLibm.cos(x));
            same("acos", x, StrictMath.acos(x), FdLibm.acos(x));
        }
    }

    @Test
    public void atanAtan2LikeStrictMath() {
        SplittableRandom r = new SplittableRandom(2);
        for (int i = 0; i < N; i++) {
            double x = arg(r, 100);
            double y = arg(r, 100);
            same("atan", x, StrictMath.atan(x), FdLibm.atan(x));
            same2("atan2", y, x, StrictMath.atan2(y, x), FdLibm.atan2(y, x));
        }
        for (double a : SPECIAL) {
            same("atan", a, StrictMath.atan(a), FdLibm.atan(a));
            for (double b : SPECIAL) same2("atan2", a, b, StrictMath.atan2(a, b), FdLibm.atan2(a, b));
        }
    }

    @Test
    public void logPowLikeStrictMath() {
        SplittableRandom r = new SplittableRandom(3);
        for (int i = 0; i < N; i++) {
            double x = r.nextInt(4) == 0 ? arg(r, 1e3) : r.nextDouble() * 8.0;
            same("log", x, StrictMath.log(x), FdLibm.log(x));
            double b = r.nextInt(4) == 0 ? arg(r, 100) : r.nextDouble() * 4.0;
            double p = r.nextInt(4) == 0 ? arg(r, 50) : (r.nextDouble() - 0.5) * 6.0;
            same2("pow", b, p, StrictMath.pow(b, p), FdLibm.pow(b, p));
            // Целые степени и отрицательное основание — ветки yisint.
            double bi = (r.nextDouble() - 0.5) * 10.0;
            double pi = r.nextInt(41) - 20;
            same2("pow", bi, pi, StrictMath.pow(bi, pi), FdLibm.pow(bi, pi));
        }
        for (double a : SPECIAL) {
            same("log", a, StrictMath.log(a), FdLibm.log(a));
            for (double b : SPECIAL) same2("pow", a, b, StrictMath.pow(a, b), FdLibm.pow(a, b));
        }
    }

    @Test
    public void expLikeStrictMath() {
        SplittableRandom r = new SplittableRandom(4);
        for (int i = 0; i < N; i++) {
            double x = r.nextInt(4) == 0 ? arg(r, 800) : (r.nextDouble() - 0.5) * 40.0;
            same("exp", x, StrictMath.exp(x), FdLibm.exp(x));
        }
        for (double x : SPECIAL) same("exp", x, StrictMath.exp(x), FdLibm.exp(x));
        for (double x : new double[] {709.78, 709.79, -745.13, -745.14, -708.4, 0.3465, 0.3466, 1.0397, 1.0398}) {
            same("exp", x, StrictMath.exp(x), FdLibm.exp(x));
        }
    }

    @Test
    public void roundLikeJdk() {
        SplittableRandom r = new SplittableRandom(5);
        float[] specialF = {0.5f, -0.5f, 1.5f, -1.5f, 2.5f, -2.5f, 0.49999997f, -0.49999997f, 8388607.5f, -8388607.5f,
            8388608f, 1e10f, -1e10f, Float.NaN, Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY, 0f, -0f,
            Float.MIN_VALUE, Float.MAX_VALUE, -Float.MAX_VALUE, 2147483647f, -2147483648f};
        for (float f : specialF) assertEquals("round(" + f + ")", Math.round(f), MathEmu.round(f));
        double[] specialD = {0.5, -0.5, 2.5, -2.5, 0.49999999999999994, -0.49999999999999994, 4503599627370495.5,
            -4503599627370495.5, 1e19, -1e19, Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY, 0.0, -0.0};
        for (double d : specialD) assertEquals("round(" + d + ")", Math.round(d), MathEmu.round(d));
        for (int i = 0; i < N; i++) {
            float f = r.nextInt(3) == 0 ? Float.intBitsToFloat(r.nextInt()) : (r.nextInt(2001) - 1000) / 2f + (float) (r.nextDouble() - 0.5) * 1e-3f;
            assertEquals("round(" + f + ")", Math.round(f), MathEmu.round(f));
            double d = r.nextInt(3) == 0 ? Double.longBitsToDouble(r.nextLong()) : (r.nextInt(2001) - 1000) / 2.0;
            assertEquals("round(" + d + ")", Math.round(d), MathEmu.round(d));
        }
    }

    @Test
    public void degreesToRadiansLikeJdk() {
        for (int d = -720; d <= 720; d++) {
            same("toRadians", d, StrictMath.toRadians(d), d * 0.017453292519943295);
            same("toDegrees", d, StrictMath.toDegrees(d), d * 57.29577951308232);
        }
    }
}
