package io.github.some_example_name.teavm

import io.github.some_example_name.old.core.FileProvider
import java.io.File

class WebFileProvider : FileProvider {
    /** В браузере нет каталога с jar: геномы лежат в локальном хранилище (Gdx.files.local). */
    override fun getGenomeFile(fileName: String): File = File(fileName)

    override fun exportGenome(fileName: String) {

    }

    override fun getExternalFilesDir(type: String?): File? {
        return null
    }

    override val canPickTextFile: Boolean get() = true

    override fun pickTextFile(
        extensions: List<String>,
        callback: (name: String?, content: String?) -> Unit
    ) {
        val accept = extensions.joinToString(",") { ".$it" }
        WebFilePicker.pick(accept) { name, text -> callback(name, text) }
    }

    override val canSaveTextFile: Boolean get() = true

    override fun saveTextFile(
        suggestedName: String,
        content: String,
        callback: (saved: Boolean, name: String) -> Unit
    ) {
        val saved = runCatching { WebFilePicker.save(suggestedName, content) }.isSuccess
        callback(saved, suggestedName)
    }
}

