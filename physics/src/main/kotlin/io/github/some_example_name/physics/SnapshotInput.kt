package io.github.some_example_name.physics

import java.io.ByteArrayInputStream
import java.io.DataInputStream

/** Поток одной записи ZIP. Сам ZIP принадлежит загрузчику карты. После нативного
 * чтения продолжаем из уже прочитанного хвоста, содержащего поля игры. */
class StreamingSnapshotInput(source: java.io.InputStream, internal val maxSize: Int) : DataInputStream(source) {
    internal fun resumeWith(tail: ByteArray) {
        this.`in` = ByteArrayInputStream(tail)
    }
}

/** Уже распакованная запись карты. В отличие от произвольного потока, available()
 * у ByteArrayInputStream — точная длина остатка. В конце записи есть ещё поля игры. */
class SnapshotInput(private val data: ByteArray) : DataInputStream(ByteArrayInputStream(data)) {
    internal fun consumeSection(read: (ByteArray, Int) -> Int) {
        val remaining = available()
        val size = read(data, data.size - remaining)
        require(size in 1..remaining && skipBytes(size) == size) { "неверная длина снимка физики" }
    }

    internal fun readSection(parse: (DataInputStream) -> Unit): ByteArray {
        val start = data.size - available()
        parse(this)
        return data.copyOfRange(start, data.size - available())
    }
}
