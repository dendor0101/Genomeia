package emu.genomeia.gdx;

import com.badlogic.gdx.graphics.GL20;
import com.github.xpenatan.gdx.teavm.backends.web.dom.typedarray.TypedArrays;
import com.github.xpenatan.gdx.teavm.backends.web.gen.Emulate;
import com.github.xpenatan.gdx.teavm.backends.web.gl.WebGLRenderingContextExt;
import java.nio.Buffer;
import org.teavm.jso.typedarrays.ArrayBufferView;
import org.teavm.jso.typedarrays.Int32Array;
import org.teavm.jso.typedarrays.Uint32Array;

/**
 * ВЕБ: glTexSubImage2D с type = GL_UNSIGNED_INT.
 *
 * WebGL2 требует, чтобы TypedArray точно совпадал с type: для UNSIGNED_INT — Uint32Array. gdx-teavm
 * отдаёт IntBuffer как Int32Array, и браузер отвергал загрузку («type UNSIGNED_INT but
 * ArrayBufferView not Uint32Array»): целочисленные текстуры микроскопа (GpuOpticalInput) и
 * феромонов (PheromoneLayer) оставались пустыми. Здесь та же функция gdx-teavm 1.5.6 с одной
 * добавленной веткой: те же байты под видом Uint32Array (копии нет — тот же ArrayBuffer).
 *
 * ВЕБ: glBufferData и glBufferSubData заливают только данные, а не всю ёмкость буфера.
 *
 * gdx-teavm отдаёт в WebGL весь массив буфера (TypedArrays.getTypedArray — от 0 до capacity) и не
 * смотрит на размер. Каждый сброс SpriteBatch и мешей интерфейса заливал всю ёмкость (у пачки
 * на 1000 спрайтов — 80 КБ, даже если в ней два спрайта): bufferData — первая функция профиля
 * кадра (29.11, ~16% работы кадра в меню). А glBufferSubData с массивом длиннее буфера на GPU WebGL
 * отвергает целиком («bufferSubData: buffer overflow») — заливка не происходила вовсе.
 * Размер glBufferData у gdx-teavm — в элементах (VertexBufferObject передаёт buffer.limit()),
 * а у libGDX и у нас — в байтах, поэтому здесь берётся сам buffer.limit() — элементы того же
 * массива, единицы всегда верные. Размер glBufferSubData все передают в байтах (gdx-teavm его не
 * вызывает) — он и берётся. Начало, как и раньше, с нуля (позицию TypedArrays не видит; хвосты
 * со смещением идут через GlTail).
 *
 * Замер 29.11 (меню, профиль Chrome, по 2 прогона): заливка буферов 2.85–2.97% времени страницы →
 * 0.34%, занятое время кадра −8…10%. Перезапись на месте вместо перевыделения (bufferSubData,
 * когда данные помещаются) пробовали: сверх этого 0.32–0.34%, разницы нет — откачено (на
 * телефонах она могла бы ждать GPU).
 */
@Emulate(valueStr = "com.github.xpenatan.gdx.teavm.backends.web.WebGL20", updateCode = true)
public class WebGL20Emu {
    /** Поле самого WebGL20: в подменённом методе обращение к нему идёт к полю оригинала. */
    protected WebGLRenderingContextExt gl;

    @Emulate
    public void glTexSubImage2D(int target, int level, int xoffset, int yoffset, int width, int height, int format,
                                int type, Buffer pixels) {
        ArrayBufferView view;
        if (type == GL20.GL_UNSIGNED_BYTE) {
            view = TypedArrays.getUint8Array(pixels);
        } else if (type == GL20.GL_UNSIGNED_SHORT || type == GL20.GL_UNSIGNED_SHORT_5_6_5
            || type == GL20.GL_UNSIGNED_SHORT_4_4_4_4) {
            view = TypedArrays.getUint16Array(pixels);
        } else if (type == GL20.GL_FLOAT) {
            view = TypedArrays.getFloat32Array(pixels);
        } else if (type == GL20.GL_UNSIGNED_INT) {
            Int32Array ints = TypedArrays.getInt32Array(pixels);
            view = new Uint32Array(ints.getBuffer(), ints.getByteOffset(), ints.getLength());
        } else {
            view = TypedArrays.getTypedArray(pixels);
        }
        gl.texSubImage2D(target, level, xoffset, yoffset, width, height, format, type, view);
    }

    @Emulate
    public void glBufferData(int target, int size, Buffer data, int usage) {
        if (data == null) {
            gl.bufferData(target, size, usage);
            return;
        }
        gl.bufferData(target, WebBuffers.prefix(TypedArrays.getTypedArray(data), data.limit()), usage);
    }

    @Emulate
    public void glBufferSubData(int target, int offset, int size, Buffer data) {
        gl.bufferSubData(target, offset, WebBuffers.bytePrefix(TypedArrays.getTypedArray(data), size));
    }
}
