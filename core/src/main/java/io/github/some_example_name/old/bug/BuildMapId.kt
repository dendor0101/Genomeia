package io.github.some_example_name.old.bug

import java.io.File
import java.util.zip.ZipFile

/**
 * Номер конкретной релизной сборки Android для отчёта — pg-map-id, по нему находится нужный mapping.txt (R8).
 *
 * Стек краша с телефона написан именами после обфускации и читается только тем mapping.txt, которым собран именно этот
 * APK. Коммит сборки для этого мал: у нескольких dirty-сборок он один. R8 же вшивает id своей карты в classes.dex
 * (маркер `~~R8{"…","pg-map-id":"2bc15b4",…}`), и тот же id стоит в шапке mapping.txt и в имени каталога архива
 * (release.gradle, archiveAndroidMapping) — поэтому из отчёта карта находится однозначно (`gradlew retraceStack`).
 *
 * ЦЕНА: dex в APK сжат (minSdk 21), его надо распаковать целиком — это ~4.4 МБ и порядка десятков миллисекунд на
 * телефоне. Поэтому читать это в момент краша нельзя: лаунчер Android запускает [fromApk] один раз в фоновом потоке после
 * старта и кладёт ответ в PlatformTuning.buildMapId, а отчёт берёт готовую строку. Нет маркера (ПК, веб, сборка без R8)
 * или нет доступа к APK — null, поле в отчёт не пишется, отчёт от этого не ломается.
 */
object BuildMapId {

    // Собирается из кусков во время работы, а не литералом: литерал `"pg-map-id":"` лёг бы в этот же classes.dex отдельной
    // строкой раньше настоящего маркера R8 и без id за ним (проверка на телефоне 08.12 нашла ровно это — поле не писалось).
    // Кусок кода, а не константа, чтобы компилятор и R8 не склеили его обратно в литерал.
    private val MARKER = listOf("\"pg-map", "-id\":", "\"").joinToString("").toByteArray(Charsets.ISO_8859_1)

    /** id карты из APK по пути [apkPath] (у Android — `Context.getPackageCodePath()`) или null. */
    fun fromApk(apkPath: String): String? = runCatching {
        ZipFile(File(apkPath)).use { zip ->
            // classes.dex первым: маркер ставится в него, остальные dex перебираются, только если там не нашли.
            zip.entries().asSequence()
                .filter { it.name.matches(DEX_NAME) }
                .sortedBy { it.name.length }
                .firstNotNullOfOrNull { entry -> find(zip.getInputStream(entry).use { it.readBytes() }) }
        }
    }.getOrNull()

    private val DEX_NAME = Regex("classes\\d*\\.dex")

    /**
     * id из байтов dex: шестнадцатеричная строка после `"pg-map-id":"`, 4–64 знака. Совпадение без id за ним (строка
     * того же вида где-то ещё) пропускается, поиск идёт дальше; нашлось не там — null.
     */
    fun find(dex: ByteArray): String? {
        val last = dex.size - MARKER.size
        var i = 0
        while (i <= last) {
            if (dex[i] == MARKER[0] && matchesAt(dex, i)) {
                var end = i + MARKER.size
                while (end < dex.size && isHex(dex[end])) end++
                val length = end - (i + MARKER.size)
                if (length in 4..64) return String(dex, i + MARKER.size, length, Charsets.ISO_8859_1)
            }
            i++
        }
        return null
    }

    private fun matchesAt(dex: ByteArray, at: Int): Boolean {
        for (k in 1 until MARKER.size) if (dex[at + k] != MARKER[k]) return false
        return true
    }

    private fun isHex(b: Byte): Boolean {
        val c = b.toInt().toChar()
        return c in '0'..'9' || c in 'a'..'f'
    }
}
