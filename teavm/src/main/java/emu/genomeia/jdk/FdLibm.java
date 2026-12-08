package emu.genomeia.jdk;

/**
 * fdlibm 5.3 на Java — побитово java.lang.StrictMath JDK (и Android), для веба.
 *
 * ЗАЧЕМ
 * -----
 * В браузере TeaVM отдаёт StrictMath в Math движка JavaScript (V8), а тот считает иначе, чем
 * fdlibm: сверка 28.11 на 200 000 аргументах — double расходится у sin в 3%, у acos в 8%, у pow в
 * 9%, у atan2 в 24% случаев. Мир игры берёт StrictMath ради одинаковых битов на всех платформах
 * (CLAUDE.md, «Детерминизм»), и повтор .bug с ПК в браузере разошёлся: розетка стенда мотонейрона
 * ставит клетки через (cy + 0.55·sin(4π/3)).toFloat(), а sin у V8 на последний бит другой.
 *
 * Здесь — перенос fdlibm 5.3 (Sun Microsystems, свободная лицензия ниже): sin, cos — из Rust-
 * переноса физики (physics-native/core/src/jmath.rs, сверен со StrictMath на миллионе аргументов),
 * acos — оттуда же, atan, atan2, log, pow — по исходникам fdlibm (s_atan.c, e_atan2.c, e_log.c,
 * e_pow.c). Только арифметика double и сдвиги: в WebAssembly она та же, что в JVM (IEEE 754, без
 * слияния умножения со сложением). Сверку со StrictMath держит FdLibmTest.
 *
 * Код намеренно повторяет fdlibm буква в букву (те же константы, a != a, x - x), чтобы сверять
 * перенос с оригиналом глазами.
 *
 * ====================================================
 * Copyright (C) 1993 by Sun Microsystems, Inc. All rights reserved.
 *
 * Developed at SunSoft, a Sun Microsystems, Inc. business.
 * Permission to use, copy, modify, and distribute this
 * software is freely granted, provided that this notice
 * is preserved.
 * ====================================================
 */
public final class FdLibm {
    private FdLibm() {
    }

    // ------------------------------------------------------------------ слова double

    private static int hi(double x) {
        return (int) (Double.doubleToRawLongBits(x) >>> 32);
    }

    private static int lo(double x) {
        return (int) Double.doubleToRawLongBits(x);
    }

    private static double withHi(double x, int h) {
        return Double.longBitsToDouble(((long) h << 32) | (Double.doubleToRawLongBits(x) & 0xffffffffL));
    }

    private static double withLo(double x, int l) {
        return Double.longBitsToDouble((Double.doubleToRawLongBits(x) & 0xffffffff00000000L) | (l & 0xffffffffL));
    }

    // ------------------------------------------------------------------ sin, cos

    private static double kernelSin(double x, double y, int iy) {
        final double half = 5.00000000000000000000e-01;
        final double s1 = -1.66666666666666324348e-01;
        final double s2 = 8.33333333332248946124e-03;
        final double s3 = -1.98412698298579493134e-04;
        final double s4 = 2.75573137070700676789e-06;
        final double s5 = -2.50507602534068634195e-08;
        final double s6 = 1.58969099521155010221e-10;
        int ix = hi(x) & 0x7fffffff;
        if (ix < 0x3e400000 && (int) x == 0) return x;
        double z = x * x;
        double v = z * x;
        double r = s2 + z * (s3 + z * (s4 + z * (s5 + z * s6)));
        if (iy == 0) return x + v * (s1 + z * r);
        return x - ((z * (half * y - v * r) - y) - v * s1);
    }

    private static double kernelCos(double x, double y) {
        final double one = 1.00000000000000000000e+00;
        final double c1 = 4.16666666666666019037e-02;
        final double c2 = -1.38888888888741095749e-03;
        final double c3 = 2.48015872894767294178e-05;
        final double c4 = -2.75573143513906633035e-07;
        final double c5 = 2.08757232129817482790e-09;
        final double c6 = -1.13596475577881948265e-11;
        int ix = hi(x) & 0x7fffffff;
        if (ix < 0x3e400000 && (int) x == 0) return one;
        double z = x * x;
        double r = z * (c1 + z * (c2 + z * (c3 + z * (c4 + z * (c5 + z * c6)))));
        if (ix < 0x3FD33333) return one - (0.5 * z - (z * r - x * y));
        double qx = ix > 0x3fe90000 ? 0.28125 : withLo(withHi(0.0, ix - 0x00200000), 0);
        double hz = 0.5 * z - qx;
        double a = one - qx;
        return a - (hz - (z * r - x * y));
    }

    private static final int[] TWO_OVER_PI = {
        0xA2F983, 0x6E4E44, 0x1529FC, 0x2757D1, 0xF534DD, 0xC0DB62, 0x95993C, 0x439041, 0xFE5163, 0xABDEBB, 0xC561B7,
        0x246E3A, 0x424DD2, 0xE00649, 0x2EEA09, 0xD1921C, 0xFE1DEB, 0x1CB129, 0xA73EE8, 0x8235F5, 0x2EBB44, 0x84E99C,
        0x7026B4, 0x5F7E41, 0x3991D6, 0x398353, 0x39F49C, 0x845F8B, 0xBDF928, 0x3B1FF8, 0x97FFDE, 0x05980F, 0xEF2F11,
        0x8B5A0A, 0x6D1F6D, 0x367ECF, 0x27CB09, 0xB74F46, 0x3F669E, 0x5FEA2D, 0x7527BA, 0xC7EBE5, 0xF17B3D, 0x0739F7,
        0x8A5292, 0xEA6BFB, 0x5FB11F, 0x8D5D08, 0x560330, 0x46FC7B, 0x6BABF0, 0xCFBC20, 0x9AF436, 0x1DA9E3, 0x91615E,
        0xE61B08, 0x659985, 0x5F14A0, 0x68408D, 0xFFD880, 0x4D7327, 0x310606, 0x1556CA, 0x73A8C9, 0x60E27B, 0xC08C6B,
    };

    private static final int[] NPIO2_HW = {
        0x3FF921FB, 0x400921FB, 0x4012D97C, 0x401921FB, 0x401F6A7A, 0x4022D97C, 0x4025FDBB, 0x402921FB, 0x402C463A,
        0x402F6A7A, 0x4031475C, 0x4032D97C, 0x40346B9C, 0x4035FDBB, 0x40378FDB, 0x403921FB, 0x403AB41B, 0x403C463A,
        0x403DD85A, 0x403F6A7A, 0x40407E4C, 0x4041475C, 0x4042106C, 0x4042D97C, 0x4043A28C, 0x40446B9C, 0x404534AC,
        0x4045FDBB, 0x4046C6CB, 0x40478FDB, 0x404858EB, 0x404921FB,
    };

    /** fdlibm scalbn: x·2^n. */
    static double scalbn(double x, int n) {
        final double two54 = 1.80143985094819840000e+16;
        final double twom54 = 5.55111512312578270212e-17;
        final double huge = 1.0e+300;
        final double tiny = 1.0e-300;
        int hx = hi(x);
        int lx = lo(x);
        int k = (hx & 0x7ff00000) >> 20;
        if (k == 0) {
            if ((lx | (hx & 0x7fffffff)) == 0) return x;
            x *= two54;
            hx = hi(x);
            k = ((hx & 0x7ff00000) >> 20) - 54;
            if (n < -50000) return tiny * x;
        }
        if (k == 0x7ff) return x + x;
        k += n;
        if (k > 0x7fe) return huge * Math.copySign(huge, x);
        if (k > 0) return withHi(x, (hx & 0x800fffff) | (k << 20));
        if (k <= -54) {
            if (n > 50000) return huge * Math.copySign(huge, x);
            return tiny * Math.copySign(tiny, x);
        }
        k += 54;
        return withHi(x, (hx & 0x800fffff) | (k << 20)) * twom54;
    }

    private static int kernelRemPio2(double[] x, double[] y, int e0, int nx) {
        final int[] initJk = {2, 3, 4, 6};
        final double[] pio2 = {
            1.57079625129699707031e+00, 7.54978941586159635335e-08, 5.39030252995776476554e-15,
            3.28200341580791294123e-22, 1.27065575308067607349e-29, 1.22933308981111328932e-36,
            2.73370053816464559624e-44, 2.16741683877804819444e-51,
        };
        final double zero = 0.0;
        final double one = 1.0;
        final double two24 = 1.67772160000000000000e+07;
        final double twon24 = 5.96046447753906250000e-08;
        final int prec = 2;

        int[] iq = new int[20];
        double[] f = new double[20];
        double[] fq = new double[20];
        double[] q = new double[20];

        int jk = initJk[prec];
        int jp = jk;
        int jx = nx - 1;
        int jv = (e0 - 3) / 24;
        if (jv < 0) jv = 0;
        int q0 = e0 - 24 * (jv + 1);

        int j = jv - jx;
        int m = jx + jk;
        for (int i = 0; i <= m; i++, j++) f[i] = j < 0 ? zero : (double) TWO_OVER_PI[j];
        for (int i = 0; i <= jk; i++) {
            double fw = 0.0;
            for (j = 0; j <= jx; j++) fw += x[j] * f[jx + i - j];
            q[i] = fw;
        }

        int jz = jk;
        double z;
        int n;
        int ih;
        while (true) {
            int i = 0;
            j = jz;
            z = q[jz];
            while (j > 0) {
                double fw = (double) (int) (twon24 * z);
                iq[i] = (int) (z - two24 * fw);
                z = q[j - 1] + fw;
                i++;
                j--;
            }
            z = scalbn(z, q0);
            z -= 8.0 * Math.floor(z * 0.125);
            n = (int) z;
            z -= (double) n;
            ih = 0;
            if (q0 > 0) {
                i = iq[jz - 1] >> (24 - q0);
                n += i;
                iq[jz - 1] -= i << (24 - q0);
                ih = iq[jz - 1] >> (23 - q0);
            } else if (q0 == 0) {
                ih = iq[jz - 1] >> 23;
            } else if (z >= 0.5) {
                ih = 2;
            }

            if (ih > 0) {
                n += 1;
                int carry = 0;
                for (i = 0; i < jz; i++) {
                    j = iq[i];
                    if (carry == 0) {
                        if (j != 0) {
                            carry = 1;
                            iq[i] = 0x1000000 - j;
                        }
                    } else {
                        iq[i] = 0xffffff - j;
                    }
                }
                if (q0 > 0) {
                    if (q0 == 1) iq[jz - 1] &= 0x7fffff;
                    else if (q0 == 2) iq[jz - 1] &= 0x3fffff;
                }
                if (ih == 2) {
                    z = one - z;
                    if (carry != 0) z -= scalbn(one, q0);
                }
            }

            if (z == zero) {
                j = 0;
                for (i = jz - 1; i >= jk; i--) j |= iq[i];
                if (j == 0) {
                    int k = 1;
                    while (iq[jk - k] == 0) k++;
                    for (i = jz + 1; i <= jz + k; i++) {
                        f[jx + i] = (double) TWO_OVER_PI[jv + i];
                        double fw = 0.0;
                        for (j = 0; j <= jx; j++) fw += x[j] * f[jx + i - j];
                        q[i] = fw;
                    }
                    jz += k;
                    continue;
                }
            }
            break;
        }

        if (z == 0.0) {
            jz -= 1;
            q0 -= 24;
            while (iq[jz] == 0) {
                jz--;
                q0 -= 24;
            }
        } else {
            z = scalbn(z, -q0);
            if (z >= two24) {
                double fw = (double) (int) (twon24 * z);
                iq[jz] = (int) (z - two24 * fw);
                jz++;
                q0 += 24;
                iq[jz] = (int) fw;
            } else {
                iq[jz] = (int) z;
            }
        }

        double fw = scalbn(one, q0);
        for (int i = jz; i >= 0; i--) {
            q[i] = fw * (double) iq[i];
            fw *= twon24;
        }

        for (int i = jz; i >= 0; i--) {
            fw = 0.0;
            for (int k = 0; k <= jp && k <= jz - i; k++) fw += pio2[k] * q[i + k];
            fq[jz - i] = fw;
        }

        // prec == 2 — единственный путь, которым зовёт remPio2.
        fw = 0.0;
        for (int i = jz; i >= 0; i--) fw += fq[i];
        y[0] = ih == 0 ? fw : -fw;
        fw = fq[0] - fw;
        for (int i = 1; i <= jz; i++) fw += fq[i];
        y[1] = ih == 0 ? fw : -fw;
        return n & 7;
    }

    private static int remPio2(double x, double[] y) {
        final double zero = 0.00000000000000000000e+00;
        final double half = 5.00000000000000000000e-01;
        final double two24 = 1.67772160000000000000e+07;
        final double invpio2 = 6.36619772367581382433e-01;
        final double pio2_1 = 1.57079632673412561417e+00;
        final double pio2_1t = 6.07710050650619224932e-11;
        final double pio2_2 = 6.07710050630396597660e-11;
        final double pio2_2t = 2.02226624879595063154e-21;
        final double pio2_3 = 2.02226624871116645580e-21;
        final double pio2_3t = 8.47842766036889956997e-32;

        int hx = hi(x);
        int ix = hx & 0x7fffffff;
        if (ix <= 0x3fe921fb) {
            y[0] = x;
            y[1] = 0.0;
            return 0;
        }
        if (ix < 0x4002d97c) {
            if (hx > 0) {
                double z = x - pio2_1;
                if (ix != 0x3ff921fb) {
                    y[0] = z - pio2_1t;
                    y[1] = (z - y[0]) - pio2_1t;
                } else {
                    z -= pio2_2;
                    y[0] = z - pio2_2t;
                    y[1] = (z - y[0]) - pio2_2t;
                }
                return 1;
            } else {
                double z = x + pio2_1;
                if (ix != 0x3ff921fb) {
                    y[0] = z + pio2_1t;
                    y[1] = (z - y[0]) + pio2_1t;
                } else {
                    z += pio2_2;
                    y[0] = z + pio2_2t;
                    y[1] = (z - y[0]) + pio2_2t;
                }
                return -1;
            }
        }
        if (ix <= 0x413921fb) {
            double t = Math.abs(x);
            int n = (int) (t * invpio2 + half);
            double fn = (double) n;
            double r = t - fn * pio2_1;
            double w = fn * pio2_1t;
            if (n < 32 && ix != NPIO2_HW[n - 1]) {
                y[0] = r - w;
            } else {
                int j = ix >> 20;
                y[0] = r - w;
                int i = j - ((hi(y[0]) >> 20) & 0x7ff);
                if (i > 16) {
                    t = r;
                    w = fn * pio2_2;
                    r = t - w;
                    w = fn * pio2_2t - ((t - r) - w);
                    y[0] = r - w;
                    i = j - ((hi(y[0]) >> 20) & 0x7ff);
                    if (i > 49) {
                        t = r;
                        w = fn * pio2_3;
                        r = t - w;
                        w = fn * pio2_3t - ((t - r) - w);
                        y[0] = r - w;
                    }
                }
            }
            y[1] = (r - y[0]) - w;
            if (hx < 0) {
                y[0] = -y[0];
                y[1] = -y[1];
                return -n;
            }
            return n;
        }
        if (ix >= 0x7ff00000) {
            y[0] = x - x;
            y[1] = y[0];
            return 0;
        }
        double z = withLo(0.0, lo(x));
        int e0 = (ix >> 20) - 1046;
        z = withHi(z, ix - (e0 << 20));
        double[] tx = new double[3];
        for (int i = 0; i < 2; i++) {
            tx[i] = (double) (int) z;
            z = (z - tx[i]) * two24;
        }
        tx[2] = z;
        int nx = 3;
        while (tx[nx - 1] == zero) nx--;
        int n = kernelRemPio2(tx, y, e0, nx);
        if (hx < 0) {
            y[0] = -y[0];
            y[1] = -y[1];
            return -n;
        }
        return n;
    }

    /** StrictMath.sin. */
    public static double sin(double x) {
        int ix = hi(x) & 0x7fffffff;
        if (ix <= 0x3fe921fb) return kernelSin(x, 0.0, 0);
        if (ix >= 0x7ff00000) return x - x;
        double[] y = new double[2];
        int n = remPio2(x, y);
        switch (n & 3) {
            case 0: return kernelSin(y[0], y[1], 1);
            case 1: return kernelCos(y[0], y[1]);
            case 2: return -kernelSin(y[0], y[1], 1);
            default: return -kernelCos(y[0], y[1]);
        }
    }

    /** StrictMath.cos. */
    public static double cos(double x) {
        int ix = hi(x) & 0x7fffffff;
        if (ix <= 0x3fe921fb) return kernelCos(x, 0.0);
        if (ix >= 0x7ff00000) return x - x;
        double[] y = new double[2];
        int n = remPio2(x, y);
        switch (n & 3) {
            case 0: return kernelCos(y[0], y[1]);
            case 1: return -kernelSin(y[0], y[1], 1);
            case 2: return -kernelCos(y[0], y[1]);
            default: return kernelSin(y[0], y[1], 1);
        }
    }

    // ------------------------------------------------------------------ acos

    /** StrictMath.acos. */
    public static double acos(double x) {
        final double one = 1.00000000000000000000e+00;
        final double pi = 3.14159265358979311600e+00;
        final double pio2_hi = 1.57079632679489655800e+00;
        final double pio2_lo = 6.12323399573676603587e-17;
        final double ps0 = 1.66666666666666657415e-01;
        final double ps1 = -3.25565818622400915405e-01;
        final double ps2 = 2.01212532134862925881e-01;
        final double ps3 = -4.00555345006794114027e-02;
        final double ps4 = 7.91534994289814532176e-04;
        final double ps5 = 3.47933107596021167570e-05;
        final double qs1 = -2.40339491173441421878e+00;
        final double qs2 = 2.02094576023350569471e+00;
        final double qs3 = -6.88283971605453293030e-01;
        final double qs4 = 7.70381505559019352791e-02;

        int hx = hi(x);
        int ix = hx & 0x7fffffff;
        if (ix >= 0x3ff00000) {
            if (((ix - 0x3ff00000) | lo(x)) == 0) {
                if (hx > 0) return 0.0;
                return pi + 2.0 * pio2_lo;
            }
            return (x - x) / (x - x);
        }
        if (ix < 0x3fe00000) {
            if (ix <= 0x3c600000) return pio2_hi + pio2_lo;
            double z = x * x;
            double p = z * (ps0 + z * (ps1 + z * (ps2 + z * (ps3 + z * (ps4 + z * ps5)))));
            double q = one + z * (qs1 + z * (qs2 + z * (qs3 + z * qs4)));
            double r = p / q;
            return pio2_hi - (x - (pio2_lo - x * r));
        } else if (hx < 0) {
            double z = (one + x) * 0.5;
            double p = z * (ps0 + z * (ps1 + z * (ps2 + z * (ps3 + z * (ps4 + z * ps5)))));
            double q = one + z * (qs1 + z * (qs2 + z * (qs3 + z * qs4)));
            double s = Math.sqrt(z);
            double r = p / q;
            double w = r * s - pio2_lo;
            return pi - 2.0 * (s + w);
        } else {
            double z = (one - x) * 0.5;
            double s = Math.sqrt(z);
            double df = withLo(s, 0);
            double c = (z - df * df) / (s + df);
            double p = z * (ps0 + z * (ps1 + z * (ps2 + z * (ps3 + z * (ps4 + z * ps5)))));
            double q = one + z * (qs1 + z * (qs2 + z * (qs3 + z * qs4)));
            double r = p / q;
            double w = r * s + c;
            return 2.0 * (df + w);
        }
    }

    // ------------------------------------------------------------------ atan, atan2

    private static final double[] ATANHI = {
        4.63647609000806093515e-01, 7.85398163397448278999e-01, 9.82793723247329054082e-01, 1.57079632679489655800e+00,
    };
    private static final double[] ATANLO = {
        2.26987774529616870924e-17, 3.06161699786838301793e-17, 1.39033110312309984516e-17, 6.12323399573676603587e-17,
    };
    private static final double[] AT = {
        3.33333333333329318027e-01, -1.99999999998764832476e-01, 1.42857142725034663711e-01,
        -1.11111104054623557880e-01, 9.09088713343650656196e-02, -7.69187620504482999495e-02,
        6.66107313738753120669e-02, -5.83357013379057348645e-02, 4.97687799461593236017e-02,
        -3.65315727442169155270e-02, 1.62858201153657823623e-02,
    };

    /** StrictMath.atan. */
    public static double atan(double x) {
        final double one = 1.0;
        final double huge = 1.0e300;
        int hx = hi(x);
        int ix = hx & 0x7fffffff;
        int id;
        if (ix >= 0x44100000) {
            if (ix > 0x7ff00000 || (ix == 0x7ff00000 && lo(x) != 0)) return x + x;
            if (hx > 0) return ATANHI[3] + ATANLO[3];
            return -ATANHI[3] - ATANLO[3];
        }
        if (ix < 0x3fdc0000) {
            if (ix < 0x3e200000) {
                if (huge + x > one) return x;
            }
            id = -1;
        } else {
            x = Math.abs(x);
            if (ix < 0x3ff30000) {
                if (ix < 0x3fe60000) {
                    id = 0;
                    x = (2.0 * x - one) / (2.0 + x);
                } else {
                    id = 1;
                    x = (x - one) / (x + one);
                }
            } else {
                if (ix < 0x40038000) {
                    id = 2;
                    x = (x - 1.5) / (one + 1.5 * x);
                } else {
                    id = 3;
                    x = -1.0 / x;
                }
            }
        }
        double z = x * x;
        double w = z * z;
        double s1 = z * (AT[0] + w * (AT[2] + w * (AT[4] + w * (AT[6] + w * (AT[8] + w * AT[10])))));
        double s2 = w * (AT[1] + w * (AT[3] + w * (AT[5] + w * (AT[7] + w * AT[9]))));
        if (id < 0) return x - x * (s1 + s2);
        z = ATANHI[id] - ((x * (s1 + s2) - ATANLO[id]) - x);
        return hx < 0 ? -z : z;
    }

    /** StrictMath.atan2. */
    public static double atan2(double y, double x) {
        final double tiny = 1.0e-300;
        final double zero = 0.0;
        final double pi_o_4 = 7.8539816339744827900E-01;
        final double pi_o_2 = 1.5707963267948965580E+00;
        final double pi = 3.1415926535897931160E+00;
        final double pi_lo = 1.2246467991473531772E-16;

        int hx = hi(x);
        int ix = hx & 0x7fffffff;
        int lx = lo(x);
        int hy = hi(y);
        int iy = hy & 0x7fffffff;
        int ly = lo(y);
        if ((ix | ((lx | -lx) >>> 31)) > 0x7ff00000 || (iy | ((ly | -ly) >>> 31)) > 0x7ff00000) return x + y;
        if (((hx - 0x3ff00000) | lx) == 0) return atan(y);
        int m = ((hy >> 31) & 1) | ((hx >> 30) & 2);

        if ((iy | ly) == 0) {
            switch (m) {
                case 0:
                case 1: return y;
                case 2: return pi + tiny;
                default: return -pi - tiny;
            }
        }
        if ((ix | lx) == 0) return hy < 0 ? -pi_o_2 - tiny : pi_o_2 + tiny;

        if (ix == 0x7ff00000) {
            if (iy == 0x7ff00000) {
                switch (m) {
                    case 0: return pi_o_4 + tiny;
                    case 1: return -pi_o_4 - tiny;
                    case 2: return 3.0 * pi_o_4 + tiny;
                    default: return -3.0 * pi_o_4 - tiny;
                }
            } else {
                switch (m) {
                    case 0: return zero;
                    case 1: return -zero;
                    case 2: return pi + tiny;
                    default: return -pi - tiny;
                }
            }
        }
        if (iy == 0x7ff00000) return hy < 0 ? -pi_o_2 - tiny : pi_o_2 + tiny;

        double z;
        int k = (iy - ix) >> 20;
        if (k > 60) z = pi_o_2 + 0.5 * pi_lo;
        else if (hx < 0 && k < -60) z = 0.0;
        else z = atan(Math.abs(y / x));
        switch (m) {
            case 0: return z;
            case 1: return withHi(z, hi(z) ^ 0x80000000);
            case 2: return pi - (z - pi_lo);
            default: return (z - pi_lo) - pi;
        }
    }

    // ------------------------------------------------------------------ log

    /** StrictMath.log. */
    public static double log(double x) {
        final double ln2_hi = 6.93147180369123816490e-01;
        final double ln2_lo = 1.90821492927058770002e-10;
        final double two54 = 1.80143985094819840000e+16;
        final double lg1 = 6.666666666666735130e-01;
        final double lg2 = 3.999999999940941908e-01;
        final double lg3 = 2.857142874366239149e-01;
        final double lg4 = 2.222219843214978396e-01;
        final double lg5 = 1.818357216161805012e-01;
        final double lg6 = 1.531383769920937332e-01;
        final double lg7 = 1.479819860511658591e-01;
        final double zero = 0.0;

        int hx = hi(x);
        int lx = lo(x);
        int k = 0;
        if (hx < 0x00100000) {
            if (((hx & 0x7fffffff) | lx) == 0) return -two54 / zero;
            if (hx < 0) return (x - x) / zero;
            k -= 54;
            x *= two54;
            hx = hi(x);
        }
        if (hx >= 0x7ff00000) return x + x;
        k += (hx >> 20) - 1023;
        hx &= 0x000fffff;
        int i = (hx + 0x95f64) & 0x100000;
        x = withHi(x, hx | (i ^ 0x3ff00000));
        k += i >> 20;
        double f = x - 1.0;
        double dk;
        if ((0x000fffff & (2 + hx)) < 3) {
            if (f == zero) {
                if (k == 0) return zero;
                dk = (double) k;
                return dk * ln2_hi + dk * ln2_lo;
            }
            double r = f * f * (0.5 - 0.33333333333333333 * f);
            if (k == 0) return f - r;
            dk = (double) k;
            return dk * ln2_hi - ((r - dk * ln2_lo) - f);
        }
        double s = f / (2.0 + f);
        dk = (double) k;
        double z = s * s;
        i = hx - 0x6147a;
        double w = z * z;
        int j = 0x6b851 - hx;
        double t1 = w * (lg2 + w * (lg4 + w * lg6));
        double t2 = z * (lg1 + w * (lg3 + w * (lg5 + w * lg7)));
        i |= j;
        double r = t2 + t1;
        if (i > 0) {
            double hfsq = 0.5 * f * f;
            if (k == 0) return f - (hfsq - s * (hfsq + r));
            return dk * ln2_hi - ((hfsq - (s * (hfsq + r) + dk * ln2_lo)) - f);
        }
        if (k == 0) return f - s * (f - r);
        return dk * ln2_hi - ((s * (f - r) - dk * ln2_lo) - f);
    }

    // ------------------------------------------------------------------ exp

    /** StrictMath.exp. */
    public static double exp(double x) {
        final double one = 1.0;
        final double[] halF = {0.5, -0.5};
        final double huge = 1.0e+300;
        final double twom1000 = 9.33263618503218878990e-302;
        final double o_threshold = 7.09782712893383973096e+02;
        final double u_threshold = -7.45133219101941108420e+02;
        final double[] ln2HI = {6.93147180369123816490e-01, -6.93147180369123816490e-01};
        final double[] ln2LO = {1.90821492927058770002e-10, -1.90821492927058770002e-10};
        final double invln2 = 1.44269504088896338700e+00;
        final double p1 = 1.66666666666666019037e-01;
        final double p2 = -2.77777777770155933842e-03;
        final double p3 = 6.61375632143793436117e-05;
        final double p4 = -1.65339022054652515390e-06;
        final double p5 = 4.13813679705723846039e-08;

        double hi = 0.0;
        double lo = 0.0;
        int k = 0;
        int hx = hi(x);
        int xsb = (hx >> 31) & 1;
        hx &= 0x7fffffff;

        if (hx >= 0x40862E42) {
            if (hx >= 0x7ff00000) {
                if (((hx & 0xfffff) | lo(x)) != 0) return x + x;
                return xsb == 0 ? x : 0.0;
            }
            if (x > o_threshold) return huge * huge;
            if (x < u_threshold) return twom1000 * twom1000;
        }

        if (hx > 0x3fd62e42) {
            if (hx < 0x3FF0A2B2) {
                hi = x - ln2HI[xsb];
                lo = ln2LO[xsb];
                k = 1 - xsb - xsb;
            } else {
                k = (int) (invln2 * x + halF[xsb]);
                double t = k;
                hi = x - t * ln2HI[0];
                lo = t * ln2LO[0];
            }
            x = hi - lo;
        } else if (hx < 0x3e300000) {
            if (huge + x > one) return one + x;
        } else {
            k = 0;
        }

        double t = x * x;
        double c = x - t * (p1 + t * (p2 + t * (p3 + t * (p4 + t * p5))));
        if (k == 0) return one - ((x * c) / (c - 2.0) - x);
        double y = one - ((lo - (x * c) / (2.0 - c)) - hi);
        if (k >= -1021) return withHi(y, hi(y) + (k << 20));
        y = withHi(y, hi(y) + ((k + 1000) << 20));
        return y * twom1000;
    }

    // ------------------------------------------------------------------ pow

    private static final double[] BP = {1.0, 1.5};
    private static final double[] DP_H = {0.0, 5.84962487220764160156e-01};
    private static final double[] DP_L = {0.0, 1.35003920212974897128e-08};

    /** StrictMath.pow. */
    public static double pow(double x, double y) {
        final double zero = 0.0;
        final double one = 1.0;
        final double two = 2.0;
        final double two53 = 9007199254740992.0;
        final double huge = 1.0e300;
        final double tiny = 1.0e-300;
        final double l1 = 5.99999999999994648725e-01;
        final double l2 = 4.28571428578550184252e-01;
        final double l3 = 3.33333329818377432918e-01;
        final double l4 = 2.72728123808534006489e-01;
        final double l5 = 2.30660745775561754067e-01;
        final double l6 = 2.06975017800338417784e-01;
        final double p1 = 1.66666666666666019037e-01;
        final double p2 = -2.77777777770155933842e-03;
        final double p3 = 6.61375632143793436117e-05;
        final double p4 = -1.65339022054652515390e-06;
        final double p5 = 4.13813679705723846039e-08;
        final double lg2 = 6.93147180559945286227e-01;
        final double lg2_h = 6.93147182464599609375e-01;
        final double lg2_l = -1.90465429995776804525e-09;
        final double ovt = 8.0085662595372944372e-17;
        final double cp = 9.61796693925975554329e-01;
        final double cp_h = 9.61796700954437255859e-01;
        final double cp_l = -7.02846165095275826516e-09;
        final double ivln2 = 1.44269504088896338700e+00;
        final double ivln2_h = 1.44269502162933349609e+00;
        final double ivln2_l = 1.92596299112661746887e-08;

        int hx = hi(x);
        int lx = lo(x);
        int hy = hi(y);
        int ly = lo(y);
        int ix = hx & 0x7fffffff;
        int iy = hy & 0x7fffffff;

        if ((iy | ly) == 0) return one;

        if (ix > 0x7ff00000 || (ix == 0x7ff00000 && lx != 0) || iy > 0x7ff00000 || (iy == 0x7ff00000 && ly != 0)) {
            return x + y;
        }

        int yisint = 0;
        if (hx < 0) {
            if (iy >= 0x43400000) {
                yisint = 2;
            } else if (iy >= 0x3ff00000) {
                int k = (iy >> 20) - 0x3ff;
                if (k > 20) {
                    int j = ly >>> (52 - k);
                    if ((j << (52 - k)) == ly) yisint = 2 - (j & 1);
                } else if (ly == 0) {
                    int j = iy >> (20 - k);
                    if ((j << (20 - k)) == iy) yisint = 2 - (j & 1);
                }
            }
        }

        if (ly == 0) {
            if (iy == 0x7ff00000) {
                if (((ix - 0x3ff00000) | lx) == 0) return y - y;
                if (ix >= 0x3ff00000) return hy >= 0 ? y : zero;
                return hy < 0 ? -y : zero;
            }
            if (iy == 0x3ff00000) {
                if (hy < 0) return one / x;
                return x;
            }
            if (hy == 0x40000000) return x * x;
            if (hy == 0x3fe00000) {
                if (hx >= 0) return Math.sqrt(x);
            }
        }

        double ax = Math.abs(x);
        if (lx == 0) {
            if (ix == 0x7ff00000 || ix == 0 || ix == 0x3ff00000) {
                double z = ax;
                if (hy < 0) z = one / z;
                if (hx < 0) {
                    if (((ix - 0x3ff00000) | yisint) == 0) {
                        z = (z - z) / (z - z);
                    } else if (yisint == 1) {
                        z = -z;
                    }
                }
                return z;
            }
        }

        int n = (hx >> 31) + 1;
        if ((n | yisint) == 0) return (x - x) / (x - x);

        double s = one;
        if ((n | (yisint - 1)) == 0) s = -one;

        double t1;
        double t2;
        if (iy > 0x41e00000) {
            if (iy > 0x43f00000) {
                if (ix <= 0x3fefffff) return hy < 0 ? huge * huge : tiny * tiny;
                if (ix >= 0x3ff00000) return hy > 0 ? huge * huge : tiny * tiny;
            }
            if (ix < 0x3fefffff) return hy < 0 ? s * huge * huge : s * tiny * tiny;
            if (ix > 0x3ff00000) return hy > 0 ? s * huge * huge : s * tiny * tiny;
            double t = ax - one;
            double w = (t * t) * (0.5 - t * (0.3333333333333333333333 - t * 0.25));
            double u = ivln2_h * t;
            double v = t * ivln2_l - w * ivln2;
            t1 = u + v;
            t1 = withLo(t1, 0);
            t2 = v - (t1 - u);
        } else {
            n = 0;
            if (ix < 0x00100000) {
                ax *= two53;
                n -= 53;
                ix = hi(ax);
            }
            n += (ix >> 20) - 0x3ff;
            int j = ix & 0x000fffff;
            int k;
            ix = j | 0x3ff00000;
            if (j <= 0x3988E) {
                k = 0;
            } else if (j < 0xBB67A) {
                k = 1;
            } else {
                k = 0;
                n += 1;
                ix -= 0x00100000;
            }
            ax = withHi(ax, ix);

            double u = ax - BP[k];
            double v = one / (ax + BP[k]);
            double ss = u * v;
            double s_h = withLo(ss, 0);
            double t_h = withHi(zero, ((ix >> 1) | 0x20000000) + 0x00080000 + (k << 18));
            double t_l = ax - (t_h - BP[k]);
            double s_l = v * ((u - s_h * t_h) - s_h * t_l);
            double s2 = ss * ss;
            double r = s2 * s2 * (l1 + s2 * (l2 + s2 * (l3 + s2 * (l4 + s2 * (l5 + s2 * l6)))));
            r += s_l * (s_h + ss);
            s2 = s_h * s_h;
            t_h = withLo(3.0 + s2 + r, 0);
            t_l = r - ((t_h - 3.0) - s2);
            u = s_h * t_h;
            v = s_l * t_h + t_l * ss;
            double p_h = withLo(u + v, 0);
            double p_l = v - (p_h - u);
            double z_h = cp_h * p_h;
            double z_l = cp_l * p_h + p_l * cp + DP_L[k];
            double t = (double) n;
            t1 = withLo(((z_h + z_l) + DP_H[k]) + t, 0);
            t2 = z_l - (((t1 - t) - DP_H[k]) - z_h);
        }

        double y1 = withLo(y, 0);
        double p_l = (y - y1) * t1 + y * t2;
        double p_h = y1 * t1;
        double z = p_l + p_h;
        int j = hi(z);
        int i = lo(z);
        if (j >= 0x40900000) {
            if (((j - 0x40900000) | i) != 0) return s * huge * huge;
            if (p_l + ovt > z - p_h) return s * huge * huge;
        } else if ((j & 0x7fffffff) >= 0x4090cc00) {
            if (((j - 0xc090cc00) | i) != 0) return s * tiny * tiny;
            if (p_l <= z - p_h) return s * tiny * tiny;
        }

        i = j & 0x7fffffff;
        int k = (i >> 20) - 0x3ff;
        n = 0;
        if (i > 0x3fe00000) {
            n = j + (0x00100000 >> (k + 1));
            k = ((n & 0x7fffffff) >> 20) - 0x3ff;
            double t = withHi(zero, n & ~(0x000fffff >> k));
            n = ((n & 0x000fffff) | 0x00100000) >> (20 - k);
            if (j < 0) n = -n;
            p_h -= t;
        }
        double t = withLo(p_l + p_h, 0);
        double u = t * lg2_h;
        double v = (p_l - (t - p_h)) * lg2 + t * lg2_l;
        z = u + v;
        double w = v - (z - u);
        t = z * z;
        t1 = z - t * (p1 + t * (p2 + t * (p3 + t * (p4 + t * p5))));
        double r = (z * t1) / (t1 - two) - (w + z * w);
        z = one - (r - z);
        j = hi(z);
        j += n << 20;
        if ((j >> 20) <= 0) z = scalbn(z, n);
        else z = withHi(z, hi(z) + (n << 20));
        return s * z;
    }
}
