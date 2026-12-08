package io.github.some_example_name.old.bug

import com.badlogic.gdx.utils.JsonReader
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class BuildMapIdTest {

    /** Кусок настоящего маркера R8 из classes.dex релизной сборки 08.12 (карта 2bc15b4). */
    private val marker =
        "~~R8{\"backend\":\"dex\",\"compilation-mode\":\"release\",\"min-api\":21,\"pg-map-id\":\"2bc15b4\",\"r8-mode\":\"compatibility\"}"

    private fun dex(text: String) = ByteArray(5000) { 7 } + text.toByteArray(Charsets.ISO_8859_1) + ByteArray(5000) { 9 }

    @Test
    fun `id берётся из маркера R8 внутри dex`() {
        assertEquals("2bc15b4", BuildMapId.find(dex(marker)))
    }

    @Test
    fun `одинаковая по виду строка без id раньше настоящего маркера не мешает`() {
        // В настоящем dex такая строка есть (литерал из кода), и стоит она раньше маркера R8.
        assertEquals("2bc15b4", BuildMapId.find(dex("\"pg-map-id\":\"\u0000 прочее " + marker)))
        assertEquals("2bc15b4", BuildMapId.find(dex("\"pg-map-id\":\"zz " + marker)))
    }

    @Test
    fun `нет маркера, пустой id или обрыв — null, а не исключение`() {
        assertNull(BuildMapId.find(dex("без маркера")))
        assertNull(BuildMapId.find(dex("\"pg-map-id\":\"\"")))
        assertNull(BuildMapId.find(dex("\"pg-map-id\":\"ab\"")))
        assertNull(BuildMapId.find(ByteArray(0)))
        // Маркер оборван концом файла: цифр нет совсем.
        assertNull(BuildMapId.find("xx\"pg-map-id\":\"".toByteArray()))
    }

    @Test
    fun `из APK читается classes dex, а чужие файлы и неверный путь не мешают`() {
        val apk = File.createTempFile("buildmapid", ".apk")
        try {
            ZipOutputStream(apk.outputStream()).use { zip ->
                zip.putNextEntry(ZipEntry("assets/ui.txt")); zip.write("\"pg-map-id\":\"deadbeef\"".toByteArray()); zip.closeEntry()
                zip.putNextEntry(ZipEntry("classes.dex")); zip.write(dex(marker)); zip.closeEntry()
            }
            assertEquals("2bc15b4", BuildMapId.fromApk(apk.path))
        } finally {
            apk.delete()
        }
        assertNull(BuildMapId.fromApk("нет-такого-файла.apk"))
    }

    @Test
    fun `номер сборки попадает в meta json, а без него поля нет`() {
        val base = mapOf("kind" to "bug", "build.commit" to "a57522c5")
        val with = JsonReader().parse(BugMeta.json(base + ("build.mapId" to "2bc15b4"), "x.bug", 1))
        assertEquals("2bc15b4", with.get("build").getString("mapId"))
        val without = JsonReader().parse(BugMeta.json(base, "x.bug", 1))
        assertNull(without.get("build").get("mapId"))
    }
}
