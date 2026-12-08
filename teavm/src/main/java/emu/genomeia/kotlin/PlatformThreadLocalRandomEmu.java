package emu.genomeia.kotlin;

import com.github.xpenatan.gdx.teavm.backends.web.gen.Emulate;

/**
 * ВЕБ: kotlin.random.Random.Default БЕЗ ThreadLocalRandom.
 *
 * Kotlin на JVM берёт для Random.Default java.util.concurrent.ThreadLocalRandom, а в библиотеке
 * TeaVM 0.14 он падает при создании (конструктор Random зовёт setSeed, а ThreadLocalRandom его
 * запрещает) — кнопка «Начать симуляцию» падала на сиде нового мира ('0'..'9').random().
 *
 * Здесь — обычный java.util.Random ({@link WebRandom}). Random.Default в игре — только случайность
 * интерфейса до создания команды (сид нового мира, порядок музыки): мир берёт случайность лишь из
 * генераторов с сидом сессии (CLAUDE.md, «Детерминизм»), так что на повтор .bug это не влияет.
 */
@Emulate(valueStr = "kotlin.random.jdk8.PlatformThreadLocalRandom", updateCode = true)
public class PlatformThreadLocalRandomEmu {
    @Emulate
    public java.util.Random getImpl() {
        return WebRandom.INSTANCE;
    }

    @Emulate
    public int nextInt(int from, int until) {
        return WebRandom.nextInt(from, until);
    }

    @Emulate
    public long nextLong(long until) {
        return WebRandom.nextLong(0L, until);
    }

    @Emulate
    public long nextLong(long from, long until) {
        return WebRandom.nextLong(from, until);
    }

    @Emulate
    public double nextDouble(double until) {
        return WebRandom.INSTANCE.nextDouble() * until;
    }
}
