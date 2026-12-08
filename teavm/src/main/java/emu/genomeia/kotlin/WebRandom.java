package emu.genomeia.kotlin;

import java.util.Random;

/** Генератор для Random.Default в вебе (см. {@link PlatformThreadLocalRandomEmu}). Только веб. */
public final class WebRandom {
    public static final Random INSTANCE = new Random();

    private WebRandom() {
    }

    /** Число из [from, until), как у kotlin.random.Random.nextInt(from, until). */
    public static int nextInt(int from, int until) {
        if (until <= from) throw new IllegalArgumentException("пустой диапазон [" + from + ", " + until + ")");
        int n = until - from;
        if (n > 0) return from + INSTANCE.nextInt(n);
        while (true) {
            int r = INSTANCE.nextInt();
            if (r >= from && r < until) return r;
        }
    }

    /** Число из [from, until), как у kotlin.random.Random.nextLong(from, until). */
    public static long nextLong(long from, long until) {
        if (until <= from) throw new IllegalArgumentException("пустой диапазон [" + from + ", " + until + ")");
        long n = until - from;
        if (n > 0) return from + Math.floorMod(INSTANCE.nextLong(), n);
        while (true) {
            long r = INSTANCE.nextLong();
            if (r >= from && r < until) return r;
        }
    }
}
