package io.github.some_example_name.old.bug

import com.badlogic.gdx.Gdx
import com.badlogic.gdx.Net
import com.badlogic.gdx.files.FileHandle
import com.badlogic.gdx.net.HttpRequestBuilder
import com.badlogic.gdx.utils.JsonReader
import com.badlogic.gdx.utils.StreamUtils
import io.github.some_example_name.old.core.GameVersion
import io.github.some_example_name.old.core.HostServices

/**
 * Отправка .bug на сервер Genomeia по HTTPS.
 *
 * Запрос — multipart/form-data из двух частей:
 *  - meta — JSON (BugMeta): версия, платформа, устройство, подпись краша. По нему сервер
 *    сортирует и группирует отчёты, не распаковывая файл;
 *  - bug  — сам .bug.
 *
 * Успех — только подтверждение сервера с идентификатором и совпавшим размером файла.
 * Исходный .bug остаётся у игрока и при успехе, и при ошибке сети.
 */
object BugUploader {

    const val UPLOAD_URL = "https://199.189.252.141/upload"

    private const val TIMEOUT_MS = 120_000

    /**
     * [onResult] приходит в поток рендера: можно сразу трогать интерфейс. [onRenderThread] = false —
     * сразу из ответа сети: веб после краша кадров уже не крутит, и postRunnable не выполнился бы
     * никогда (CrashHandler.reportStoppedGame).
     */
    fun upload(bug: FileHandle, onRenderThread: Boolean = true, onResult: (success: Boolean, message: String) -> Unit) {
        val deliver: (Boolean, String) -> Unit =
            if (onRenderThread) { ok, message -> Gdx.app.postRunnable { onResult(ok, message) } } else onResult
        val body = try {
            BugUploadBody(BugReports.meta(bug), bug)
        } catch (e: Exception) {
            onResult(false, e.message ?: e::class.java.simpleName)
            return
        }
        // Веб: своя отправка двоичного тела (HostServices.postBytes), без своего заголовка —
        // тогда браузер не шлёт предварительный OPTIONS; версия есть в meta.
        HostServices.postBytes?.let { post ->
            post(UPLOAD_URL, "multipart/form-data; boundary=${body.boundary}", body.bytes(), TIMEOUT_MS) { status, text, error ->
                val ok = status == 201 && text != null && receiptOk(text, body.fileSize)
                val message = when {
                    ok -> "OK"
                    status == 0 -> error ?: "network error"
                    status == 201 -> "Invalid upload response"
                    else -> "HTTP $status"
                }
                deliver(ok, message)
            }
            return
        }
        val request = HttpRequestBuilder()
            .newRequest()
            .method(Net.HttpMethods.POST)
            .url(UPLOAD_URL)
            .header("Content-Type", "multipart/form-data; boundary=${body.boundary}")
            .header("X-Genomeia-Version", GameVersion.NAME)
            .timeout(TIMEOUT_MS)
            .build()
        val stream = try {
            body.openStream()
        } catch (e: Exception) {
            onResult(false, e.message ?: e::class.java.simpleName)
            return
        }
        request.setContent(stream, body.length)

        val listener = object : Net.HttpResponseListener {
            override fun handleHttpResponse(response: Net.HttpResponse) {
                StreamUtils.closeQuietly(stream)
                val status = response.status.statusCode
                val ok = status == 201 && receiptOk(response.resultAsString, body.fileSize)
                val message = if (ok) "OK" else if (status == 201) "Invalid upload response" else "HTTP $status"
                deliver(ok, message)
            }

            override fun failed(t: Throwable) {
                StreamUtils.closeQuietly(stream)
                deliver(false, t.message ?: t::class.java.simpleName)
            }

            override fun cancelled() {
                StreamUtils.closeQuietly(stream)
                deliver(false, "cancelled")
            }
        }
        try {
            Gdx.net.sendHttpRequest(request, listener)
        } catch (e: Exception) {
            listener.failed(e)
        }
    }

    /** Квитанция сервера: принят, идентификатор на месте, размер совпал с отправленным. */
    private fun receiptOk(text: String, fileSize: Long): Boolean = runCatching {
        val receipt = JsonReader().parse(text)
        receipt.getBoolean("uploaded", false) && receipt.getLong("size", -1) == fileSize &&
            receipt.getString("id", "").matches(Regex("[0-9a-f]{32}"))
    }.getOrDefault(false)
}
