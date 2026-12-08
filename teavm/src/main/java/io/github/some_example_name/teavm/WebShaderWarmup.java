package io.github.some_example_name.teavm;

import io.github.some_example_name.render.components.DebugRenderer;
import java.util.List;
import kotlin.Pair;
import org.teavm.jso.JSBody;

/**
 * ШЕЙДЕРЫ КЛЕТОК — СОБРАТЬ ЗАРАНЕЕ, В ФОНЕ.
 *
 * ЗАЧЕМ. Первое открытие вкладки встроенных геномов останавливало игру на ~1.4 с даже на быстром
 * ПК (08.12, жалоба автора «долго открывает раздел с геномами первый раз»): профиль — 2.4 с из
 * них браузер ждал сборки шейдеров DebugRenderer (getProgramParameter после linkProgram: общий
 * файл клеток 44 КБ) и ещё 0.8 с — checkFramebufferStatus. В WebGL сборка идёт в процессе GPU, а
 * JS ждёт её на первом же вопросе о результате.
 *
 * КАК. Через ~1.5 с после старта, пока игрок смотрит меню, те же тексты программ
 * (DebugRenderer.programSources — побайтно то, что потом соберёт игра) отдаются браузеру с
 * KHR_parallel_shader_compile: сборка идёт в его фоновых потоках, о результате никто не
 * спрашивает до её конца. Браузер кэширует собранные программы по тексту, и когда игра потом
 * собирает те же шейдеры, ответ уже готов. Без расширения ничего не делаем: тогда сборка заняла бы
 * процесс GPU и подвесила бы меню. Готовые пробные программы удаляются (poll раз в кадр).
 *
 * ЗАМЕР 08.12 (Chrome, Windows, RTX 5070, чистый профиль, пары подряд): первое открытие
 * «Встроенных» — пауза 2.2 / 2.5 / 2.7 / 5.0 с без заготовки → 0.84 / 0.83 / 0.84 с с ней (одна
 * пара 2.0 с). Остаток — checkFramebufferStatus ~0.9 с: на Windows ANGLE собирает варианты
 * шейдеров под DirectX при первом рисовании, простой сборкой их заранее не получить.
 */
final class WebShaderWarmup {
    private WebShaderWarmup() {
    }

    private static final int START_FRAME = 90;
    private static int frame;

    /** Раз в кадр из WebGame.render. */
    static void onFrame() {
        frame++;
        if (frame == START_FRAME) start();
        else if (frame > START_FRAME) poll();
    }

    private static void start() {
        List<Pair<String, String>> sources;
        try {
            sources = DebugRenderer.Companion.programSources();
        } catch (RuntimeException e) {
            System.err.println("WebShaderWarmup: нет текстов шейдеров: " + e);
            return;
        }
        int started = 0;
        for (Pair<String, String> program : sources) {
            if (warm(program.getFirst(), program.getSecond())) started++;
        }
        System.out.println("WebShaderWarmup: в фоне собирается программ: " + started + " из " + sources.size());
    }

    @JSBody(params = {"vs", "fs"}, script = ""
        + "var c = document.getElementById('canvas'); var gl = c && c.getContext('webgl2'); if (!gl) return false;"
        + "var ext = gl.getExtension('KHR_parallel_shader_compile'); if (!ext) return false;"
        + "function sh(type, src) { var s = gl.createShader(type); gl.shaderSource(s, src); gl.compileShader(s); return s; }"
        + "var v = sh(gl.VERTEX_SHADER, vs), f = sh(gl.FRAGMENT_SHADER, fs), p = gl.createProgram();"
        + "gl.attachShader(p, v); gl.attachShader(p, f); gl.linkProgram(p);"
        + "(window.__genomeiaWarm = window.__genomeiaWarm || []).push({gl: gl, ext: ext, p: p, v: v, f: f});"
        + "return true;")
    private static native boolean warm(String vertex, String fragment);

    @JSBody(script = ""
        + "var list = window.__genomeiaWarm; if (!list || !list.length) return;"
        + "window.__genomeiaWarm = list.filter(function (w) {"
        + "  if (!w.gl.getProgramParameter(w.p, w.ext.COMPLETION_STATUS_KHR)) return true;"
        + "  w.gl.deleteProgram(w.p); w.gl.deleteShader(w.v); w.gl.deleteShader(w.f); return false;"
        + "});")
    private static native void poll();
}
