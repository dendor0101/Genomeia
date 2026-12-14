package io.github.some_example_name.old.systems.maps

import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.OutputStream
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNull

class SnapshotBufferTest {
    @Test fun bothArchivePathsFreezeStateAndPreserveEntryBoundaries() {
        val expected = kotlin.random.Random(13).nextBytes(400_003)
        for (compressNow in listOf(true, false)) {
            val live = expected.copyOf()
            val snapshot = captureMap(compressNow, java.util.zip.Deflater.BEST_SPEED) { add ->
                add("meta.bin") { it.writeInt(37) }
                add("empty") {}
                add("physics.bin") { it.write(live) }
                add("rules.bin") { it.writeByte(99) }
            }
            live.fill(0)
            val output = ByteArrayOutputStream()
            snapshot.writeTo(output)
            MapFile.read(output.toByteArray().inputStream()).use { zip ->
                assertEquals("meta.bin", zip.nextEntry.name)
                assertContentEquals(byteArrayOf(0, 0, 0, 37), zip.readBytes())
                assertEquals("empty", zip.nextEntry.name)
                assertEquals(-1, zip.read())
                assertEquals("physics.bin", zip.nextEntry.name)
                assertContentEquals(expected, zip.readBytes())
                assertEquals("rules.bin", zip.nextEntry.name)
                assertContentEquals(byteArrayOf(99), zip.readBytes())
                assertNull(zip.nextEntry)
            }
        }
    }

    @Test fun matchesOriginalEncodingAcrossBlockBoundaries() {
        val source = ByteArray(400000) { it.toByte() }
        fun encode(target: OutputStream) = DataOutputStream(target).use {
            it.write(source, 1, 1023)
            it.writeByte(-1)
            it.writeInt(123456)
            it.writeUTF("Карта")
            it.write(source, 50, 399950)
            it.write(source, 0, 0)
            it.writeLong(-1L)
        }
        val expected = ByteArrayOutputStream()
        val actual = SnapshotBuffer()
        assertContentEquals(byteArrayOf(), actual.toByteArray())
        encode(expected)
        encode(actual)
        assertContentEquals(expected.toByteArray(), actual.toByteArray())
        val streamed = ByteArrayOutputStream()
        actual.writeTo(streamed)
        assertContentEquals(expected.toByteArray(), streamed.toByteArray())
    }
}
