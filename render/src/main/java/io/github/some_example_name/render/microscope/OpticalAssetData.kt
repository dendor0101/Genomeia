package io.github.some_example_name.render.microscope

import com.badlogic.gdx.files.FileHandle
import java.io.ByteArrayInputStream
import java.io.IOException
import java.util.zip.GZIPInputStream

/** AAPT разворачивает gzip-файлы в assets и убирает суффикс. JSON хранит исходное имя.
 * На ПК читаем gzip, на Android — упакованный AAPT несжатый вариант тех же байтов.
 *
 * Файл `.gz` может прийти уже разжатым: itch.io (Cloudflare) отдаёт `*.gz` с заголовком
 * `Content-Encoding: gzip`, и браузер разжимает его до игры. Повторный GZIPInputStream падал с
 * IOException в первом же кадре меню — на itch.io был чёрный экран (07.12). Поэтому без сигнатуры
 * gzip (1F 8B) байты принимаются как уже разжатые, но только если их ровно [expectedSize] — размер
 * текстуры из pipeline.json; иначе это битый файл, и он, как и раньше, не проходит молча.
 * Цена — сравнение двух байт и длины при загрузке микроскопа. */
internal object OpticalAssetData {
    /** [expectedSize] — длина разжатых данных, если известна; -1 — неизвестна (тогда нужен gzip). */
    fun read(directory:FileHandle,name:String,expectedSize:Int=-1):ByteArray {
        val file=directory.child(name)
        if(!name.endsWith(".gz"))return file.readBytes()
        if(!file.exists())return directory.child(name.removeSuffix(".gz")).readBytes()
        val bytes=file.readBytes()
        val gzip=bytes.size>=2&&bytes[0]==0x1f.toByte()&&bytes[1]==0x8b.toByte()
        if(gzip)return GZIPInputStream(ByteArrayInputStream(bytes)).use{it.readBytes()}
        if(expectedSize>=0&&bytes.size==expectedSize)return bytes
        throw IOException("$name: не gzip и не разжатые данные (${bytes.size} байт, ждали $expectedSize)")
    }
}
