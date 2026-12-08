package io.github.some_example_name.teavm

import com.badlogic.gdx.Files
import com.badlogic.gdx.Files.FileType
import com.badlogic.gdx.files.FileHandle
import java.io.File

/**
 * Файлы игры в браузере.
 *
 * ЗАЧЕМ
 * -----
 * :core работает с файлами так же, как на ПК и телефоне: Gdx.files.local(...) и тут же
 * FileHandle.file() / java.io.File (журнал сессии, снимки .bug, атомарная запись карт и
 * геномов). У gdx-teavm local хранится в IndexedDB, а file() и absolute не поддерживаются
 * вовсе («Not supported in web backend») — игра падала ещё до меню, в BugSession.start.
 *
 * Здесь local, absolute и external — обычные FileHandle libGDX поверх java.io.File, а
 * java.io.File в TeaVM — виртуальная файловая система в памяти страницы. Тогда то, что ядро
 * записало через FileHandle, видно через File, и наоборот, как на ПК. Ресурсы игры (internal,
 * classpath) по-прежнему отдаёт gdx-teavm.
 *
 * Файлы local переживают перезагрузку страницы: их копирует в IndexedDB PersistentFileSystem.
 * FileHandle.file() libGDX для local отдаёт относительный File, и он считается от рабочего
 * каталога файловой системы страницы — а это [LOCAL_ROOT] (PersistentFileSystem.getUserDir).
 */
class WebGameFiles(private val web: Files) : Files {

    override fun getFileHandle(path: String, type: FileType): FileHandle = when (type) {
        FileType.Classpath, FileType.Internal -> web.getFileHandle(path, type)
        FileType.Absolute -> FileHandle(File(path))
        else -> VfsFileHandle(path, type)
    }

    override fun classpath(path: String): FileHandle = web.classpath(path)

    override fun internal(path: String): FileHandle = web.internal(path)

    override fun external(path: String): FileHandle = VfsFileHandle(path, FileType.External)

    override fun absolute(path: String): FileHandle = FileHandle(File(path))

    override fun local(path: String): FileHandle = VfsFileHandle(path, FileType.Local)

    override fun getExternalStoragePath(): String = EXTERNAL_ROOT

    override fun isExternalStorageAvailable(): Boolean = true

    override fun getLocalStoragePath(): String = LOCAL_ROOT

    override fun isLocalStorageAvailable(): Boolean = true

    /**
     * FileHandle libGDX с типом local/external: конструктор с типом у него protected. Всё
     * остальное — базовое поведение: путь от [getLocalStoragePath], чтение и запись через File.
     */
    private class VfsFileHandle(path: String, type: FileType) : FileHandle(File(path), type)

    companion object {
        const val LOCAL_ROOT = "/genomeia/local/"
        const val EXTERNAL_ROOT = "/genomeia/external/"
    }
}
