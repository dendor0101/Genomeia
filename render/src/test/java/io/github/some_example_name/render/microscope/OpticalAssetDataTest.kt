package io.github.some_example_name.render.microscope

import com.badlogic.gdx.files.FileHandle
import java.nio.file.Files
import java.util.zip.GZIPOutputStream
import kotlin.test.*

class OpticalAssetDataTest {
    @Test fun sourceGzipAndAndroidExpandedAssetHaveIdenticalBytes(){
        val dir=FileHandle(Files.createTempDirectory("optical-assets-").toFile())
        try{
            val data=ByteArray(8976){(it*31).toByte()}
            GZIPOutputStream(dir.child("texture-0.bin.gz").write(false)).use{it.write(data)}
            assertContentEquals(data,OpticalAssetData.read(dir,"texture-0.bin.gz"))
            // Точно как в присланном Android APK: JSON ссылается на .gz, в assets только .bin.
            dir.child("texture-0.bin.gz").delete();dir.child("texture-0.bin").writeBytes(data,false)
            assertContentEquals(data,OpticalAssetData.read(dir,"texture-0.bin.gz"))
            assertContentEquals(data,OpticalAssetData.read(dir,"texture-0.bin"))
            assertFails{OpticalAssetData.read(dir,"missing.bin.gz")}
        }finally{dir.deleteDirectory()}
    }
    /** itch.io отдаёт *.gz с Content-Encoding: gzip, и браузер разжимает его до игры (чёрный экран 07.12). */
    @Test fun gzipAlreadyExpandedByBrowserIsAcceptedOnlyWithExpectedSize(){
        val dir=FileHandle(Files.createTempDirectory("optical-expanded-").toFile())
        try{
            val data=ByteArray(16*16*4){(it*7).toByte()}
            dir.child("noise.rgba.gz").writeBytes(data,false)
            assertContentEquals(data,OpticalAssetData.read(dir,"noise.rgba.gz",data.size))
            // Размер не тот или неизвестен — это битый файл, а не разжатый.
            assertFails{OpticalAssetData.read(dir,"noise.rgba.gz",data.size+4)}
            assertFails{OpticalAssetData.read(dir,"noise.rgba.gz")}
            // Настоящий gzip читается как раньше и при известном размере.
            GZIPOutputStream(dir.child("noise.rgba.gz").write(false)).use{it.write(data)}
            assertContentEquals(data,OpticalAssetData.read(dir,"noise.rgba.gz",data.size))
        }finally{dir.deleteDirectory()}
    }
    @Test fun corruptGzipIsNotSilentlyReplacedByAnotherAsset(){
        val dir=FileHandle(Files.createTempDirectory("optical-corrupt-").toFile())
        try{
            dir.child("map.bin.gz").writeBytes(byteArrayOf(1,2,3),false)
            dir.child("map.bin").writeBytes(byteArrayOf(4),false)
            assertFails{OpticalAssetData.read(dir,"map.bin.gz")}
        }finally{dir.deleteDirectory()}
    }
}
