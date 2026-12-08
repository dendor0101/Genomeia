package io.github.some_example_name.teavm;

import org.teavm.jso.JSBody;

/**
 * Расширения WebGL2, без которых не собирается рендер «микроскопа» (render/microscope):
 * он рисует в текстуры RGBA16F и RGBA32F. В OpenGL ES 3.0 на телефонах это обычно есть само, а
 * в WebGL2 рисовать во float-текстуру можно только после явного getExtension — иначе кадровый
 * буфер неполный (0x8CD6), и меню падало на первом же кадре.
 *
 * Включать до первого рисования: getExtension на том же контексте, что создал gdx-teavm (холст
 * "canvas" отдаёт один и тот же контекст на повторный getContext).
 */
final class WebGlExtensions {
    private WebGlExtensions() {
    }

    /** Включает нужные расширения; возвращает через запятую те, что браузер дал. */
    @JSBody(params = {"canvasId"}, script =
        "var c = document.getElementById(canvasId);" +
        "var gl = c && c.getContext('webgl2');" +
        "if (!gl) return '';" +
        "var got = [];" +
        "['EXT_color_buffer_float', 'EXT_color_buffer_half_float', 'OES_texture_float_linear', 'EXT_float_blend']" +
        "  .forEach(function(n) { if (gl.getExtension(n)) got.push(n); });" +
        "return got.join(',');")
    static native String enable(String canvasId);
}
