package io.github.some_example_name.teavm;

import org.teavm.jso.JSBody;
import org.teavm.jso.JSFunctor;
import org.teavm.jso.JSObject;
import org.teavm.jso.typedarrays.Int8Array;

/**
 * Файлы игрока в IndexedDB браузера: путь → байты. Только веб, см. {@link PersistentFileSystem}.
 *
 * IndexedDB, а не localStorage: у localStorage около 5 МБ на сайт и только строки, а миры игрока
 * весят мегабайты. Запись асинхронная, но транзакции одной базы идут по порядку, поэтому
 * последняя запись файла всегда остаётся последней.
 */
final class WebStorage {
    private WebStorage() {
    }

    @JSFunctor
    interface EntryCallback extends JSObject {
        void entry(String path, Int8Array data);
    }

    @JSFunctor
    interface DoneCallback extends JSObject {
        void done(String error);
    }

    /**
     * Открыть базу и выдать все файлы по одному; затем [done] (null — без ошибок).
     *
     * Браузер может запретить странице хранилище — тогда indexedDB.open бросает сразу, а не через onerror (09.12,
     * itch-6, Firefox 161 на Windows ARM: игра падала при старте «The operation is insecure», SecurityError). Так бывает,
     * когда закрыты куки сторонних сайтов: itch.io показывает игру во фрейме с другого адреса. Игра идёт дальше без
     * сохранения файлов, как и без IndexedDB вовсе.
     */
    @JSBody(params = {"onEntry", "done"}, script =
        "var req;" +
        "try { if (!window.indexedDB) { done('нет IndexedDB'); return; } req = indexedDB.open('genomeia-files', 1); }" +
        "catch (e) { done('закрыт браузером: ' + e); return; }" +
        "req.onupgradeneeded = function() { req.result.createObjectStore('files'); };" +
        "req.onerror = function() { done('' + req.error); };" +
        "req.onsuccess = function() {" +
        "  var db = req.result; window.__genomeiaFiles = db;" +
        "  var cursor = db.transaction('files', 'readonly').objectStore('files').openCursor();" +
        "  cursor.onerror = function() { done('' + cursor.error); };" +
        "  cursor.onsuccess = function() {" +
        "    var c = cursor.result;" +
        "    if (!c) { done(null); return; }" +
        "    onEntry('' + c.key, new Int8Array(c.value));" +
        "    c.continue();" +
        "  };" +
        "};")
    static native void loadAll(EntryCallback onEntry, DoneCallback done);

    /** Записать файл (копия байтов). Без открытой базы — ничего: игра идёт, но без сохранения. */
    @JSBody(params = {"path", "data"}, script =
        "var db = window.__genomeiaFiles; if (!db) return;" +
        "db.transaction('files', 'readwrite').objectStore('files').put(data.slice().buffer, path);")
    static native void put(String path, Int8Array data);

    /** Удалить файл. */
    @JSBody(params = {"path"}, script =
        "var db = window.__genomeiaFiles; if (!db) return;" +
        "db.transaction('files', 'readwrite').objectStore('files').delete(path);")
    static native void remove(String path);
}
