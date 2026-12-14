package io.github.some_example_name.teavm;

import io.github.some_example_name.old.core.PlatformTuning;
import io.github.some_example_name.render.microscope.MenuOpticalShaders;
import java.util.List;
import kotlin.Pair;
import org.teavm.jso.JSBody;

/** Меню сначала само рисует Debug. Работаем только в кадрах меню, без задержки запуска игры. */
final class WebShaderWarmup {
    private WebShaderWarmup() {}

    private static int frames;
    private static List<Pair<String, String>> sources;
    private static int next;
    private static boolean failed;
    private static boolean done;

    static boolean ready() {
        if (done || failed) return done;
        if (++frames < 10) return false;
        if (sources == null) {
            if (!PlatformTuning.INSTANCE.getMicroscopeSupported() || !available()) return stop();
            try {
                sources = MenuOpticalShaders.INSTANCE.sources();
            } catch (RuntimeException e) {
                System.err.println("Menu microscope: " + e);
                return stop();
            }
        }
        int status = poll();
        if (status < 0) return stop();
        if (status == 0) return false;
        if (next == sources.size()) {
            sources = null;
            done = true;
            return true;
        }
        Pair<String, String> program = sources.get(next++);
        if (!start(program.getFirst(), program.getSecond())) return stop();
        return false;
    }

    private static boolean stop() {
        failed = true;
        sources = null;
        return false;
    }

    @JSBody(script = "return !!window.genomeiaMenuWarmup && window.genomeiaMenuWarmup.available();")
    private static native boolean available();

    @JSBody(params = {"vs", "fs"}, script = "return window.genomeiaMenuWarmup.start(vs, fs);")
    private static native boolean start(String vs, String fs);

    @JSBody(script = "return window.genomeiaMenuWarmup.poll();")
    private static native int poll();
}
