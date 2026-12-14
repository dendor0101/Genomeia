package io.github.some_example_name.old.systems.maps

import java.io.OutputStream
import java.io.BufferedOutputStream
import java.io.DataOutputStream
import java.util.zip.ZipEntry

/** Снимок отделён от живого мира. Файл пишется после выхода из betweenTicks. */
internal fun interface SnapshotEntry {
    fun writeTo(target: OutputStream)
}

/** При сохранении отдаём блоки прямо архиватору. Для большой карты из 4d20a720
 * склейка одной сущности требовала ещё 35 586 864 байта поверх уже снятых блоков. */
internal class SnapshotBuffer : OutputStream(), SnapshotEntry {
    private val full = ArrayList<ByteArray>()
    private var block = ByteArray(1024)
    private var used = 0
    private var previous = 0

    private fun nextBlock() {
        previous += block.size
        full.add(block)
        block = ByteArray(minOf(block.size * 2, 65536))
        used = 0
    }

    override fun write(b: Int) {
        if (used == block.size) nextBlock()
        block[used++] = b.toByte()
    }

    override fun write(b: ByteArray, off: Int, len: Int) {
        if (off < 0 || len < 0 || off > b.size - len) throw IndexOutOfBoundsException()
        var pos = off
        val end = off + len
        while (pos < end) {
            if (used == block.size) nextBlock()
            val n = minOf(end - pos, block.size - used)
            b.copyInto(block, used, pos, pos + n)
            used += n
            pos += n
        }
    }

    override fun writeTo(target: OutputStream) {
        for (part in full) target.write(part)
        if (used > 0) target.write(block, 0, used)
    }

    fun toByteArray(): ByteArray {
        val result = ByteArray(previous + used)
        var pos = 0
        for (part in full) {
            part.copyInto(result, pos)
            pos += part.size
        }
        block.copyInto(result, pos, 0, used)
        return result
    }
}

/** Большой мир сжимаем сразу, пока идёт снимок. В dd05f23b хранение всех сырых записей
 * одновременно с массивом из Rust исчерпывало кучу 192 МиБ. Для обычных карт сжатие
 * по-прежнему вынесено за пределы блокировки симуляции. Обе ветки пишут один формат. */
internal fun captureMap(
    compressNow: Boolean,
    level: Int,
    capture: (entry: (String, (DataOutputStream) -> Unit) -> Unit) -> Unit
): SnapshotEntry {
    if (compressNow) {
        val archive = SnapshotBuffer()
        MapFile.write(archive).use { zip ->
            zip.setLevel(level)
            val out = DataOutputStream(BufferedOutputStream(zip, 65536))
            capture { name, write ->
                zip.putNextEntry(ZipEntry(name))
                write(out)
                out.flush()
                zip.closeEntry()
            }
        }
        return archive
    }
    val entries = LinkedHashMap<String, SnapshotBuffer>()
    capture { name, write ->
        val bytes = SnapshotBuffer()
        write(DataOutputStream(bytes))
        entries[name] = bytes
    }
    return SnapshotEntry { target ->
        MapFile.write(target).use { zip ->
            zip.setLevel(level)
            for ((name, bytes) in entries) {
                zip.putNextEntry(ZipEntry(name))
                bytes.writeTo(zip)
                zip.closeEntry()
            }
        }
    }
}
