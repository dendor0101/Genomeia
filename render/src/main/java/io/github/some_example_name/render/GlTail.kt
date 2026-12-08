package io.github.some_example_name.render

import com.badlogic.gdx.utils.BufferUtils
import java.nio.Buffer
import java.nio.ByteBuffer
import java.nio.IntBuffer

/**
 * Часть буфера для загрузки в GL — отдельным буфером, который начинается с нуля.
 *
 * ЗАЧЕМ
 * -----
 * Хвост текстуры (неполную последнюю строку) грузили вторым glTexSubImage2D, сдвинув position
 * исходного буфера. LWJGL и Android берут данные с position, а веб (gdx-teavm в WebAssembly)
 * отдаёт WebGL буфер целиком с нулевого байта, не глядя ни на position, ни на limit. В хвост
 * попадало начало буфера: у клеток последней строки текстуры «микроскопа» оказывались чужие
 * позиции, и их треугольники тянулись через весь экран (28.11). Копия хвоста с нуля одинаково
 * верна на всех платформах; на ПК это меньше строки текстуры за кадр — единицы КБ.
 */
object GlTail {
    /** Байты [src] с [offset] длиной [length] — в [scratch] (растёт при нужде), с нуля. */
    fun bytes(src: ByteBuffer, offset: Int, length: Int, scratch: ByteBuffer?): ByteBuffer {
        val out = if (scratch != null && scratch.capacity() >= length) scratch else BufferUtils.newByteBuffer(length)
        (out as Buffer).clear()
        val view = src.duplicate()
        (view as Buffer).limit(offset + length)
        (view as Buffer).position(offset)
        out.put(view)
        (out as Buffer).flip()
        return out
    }

    /** То же для целых: [length] чисел [src] с индекса [offset]. */
    fun ints(src: IntBuffer, offset: Int, length: Int, scratch: IntBuffer?): IntBuffer {
        val out = if (scratch != null && scratch.capacity() >= length) scratch else BufferUtils.newIntBuffer(length)
        (out as Buffer).clear()
        val view = src.duplicate()
        (view as Buffer).limit(offset + length)
        (view as Buffer).position(offset)
        out.put(view)
        (out as Buffer).flip()
        return out
    }
}
