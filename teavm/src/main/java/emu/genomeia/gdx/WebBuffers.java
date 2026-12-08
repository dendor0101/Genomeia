package emu.genomeia.gdx;

import org.teavm.jso.JSBody;
import org.teavm.jso.typedarrays.ArrayBufferView;

/**
 * Обрезка TypedArray для заливок в GL (тело {@link WebGL20Emu}: отдельным классом — в подменяемый
 * класс копируются только методы с @Emulate). Копии нет: subarray и new Uint8Array — окна на тот же
 * ArrayBuffer.
 */
final class WebBuffers {
    private WebBuffers() {
    }

    /** Первые [n] элементов [v]; не больше, чем есть. */
    @JSBody(params = {"v", "n"}, script = "return n >= v.length ? v : v.subarray(0, Math.max(0, n));")
    static native ArrayBufferView prefix(ArrayBufferView v, int n);

    /** Первые [n] байт [v]; не больше, чем есть. */
    @JSBody(params = {"v", "n"}, script = "return n >= v.byteLength ? v : new Uint8Array(v.buffer, v.byteOffset, Math.max(0, n));")
    static native ArrayBufferView bytePrefix(ArrayBufferView v, int n);
}
