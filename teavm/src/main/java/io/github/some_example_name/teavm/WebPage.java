package io.github.some_example_name.teavm;

import org.teavm.jso.JSBody;
import org.teavm.jso.JSFunctor;
import org.teavm.jso.JSObject;
import org.teavm.jso.typedarrays.Int8Array;

/** Адрес страницы и загрузка файлов с того же сайта. Только веб. */
final class WebPage {
    @JSBody(params = {"path"}, script = "if (window.genomeiaLoadFailed) window.genomeiaLoadFailed();"
            + "console.error('Genomeia: failed to load ' + path + ' after retry');")
    static native void loadFailed(String path);

    @JSBody(params = {"path"}, script = "return window.genomeiaAssetSize ? window.genomeiaAssetSize(path) : 0;")
    static native int expectedSize(String path);

    private WebPage() {
    }

    /**
     * ?mem=1: занятая куча JS в консоль раз в 3 с. Для разбора памяти: при смене миров веб
     * доходит до ~0.9 ГБ (замер 28.11), и Edge иногда падал с OutOfMemoryError (docs/TODO.md, «Веб»).
     */
    @JSBody(script = "setInterval(function() { var m = performance.memory; if (m) console.log('MEM used=' + (m.usedJSHeapSize >> 20) + 'MB total=' + (m.totalJSHeapSize >> 20) + 'MB limit=' + (m.jsHeapSizeLimit >> 20) + 'MB'); }, 3000);")
    static native void logMemory();

    /**
     * Основной указатель важнее дополнительного. На планшете со стилусом any-pointer: fine
     * скрывал кнопки повтора и нейросвязей, хотя основным вводом оставался палец.
     * На ноутбуке с мышью и сенсорным экраном сохраняем управление мышью.
     */
    @JSBody(script = "return !!(window.matchMedia && !window.matchMedia('(pointer: coarse)').matches " +
        "&& window.matchMedia('(any-pointer: fine)').matches);")
    static native boolean hasFinePointer();

    /** Значение параметра адреса (?name=...), или null. */
    /** Язык браузера ("ru", "en-US"), пустая строка — неизвестен. */
    @JSBody(script = "return (navigator.language || '') + '';")
    static native String browserLanguage();

    @JSBody(params = {"name"}, script = "return new URLSearchParams(window.location.search).get(name);")
    static native String queryParam(String name);

    @JSFunctor
    interface PostCallback extends JSObject {
        /** [status] 0 — запрос не дошёл (сеть, CORS, таймаут); тогда [error] — причина. */
        void done(int status, String text, String error);
    }

    /**
     * POST двоичного тела (копия байтов) без своих заголовков, кроме Content-Type: для
     * multipart/form-data это «простой» запрос, и браузер не шлёт предварительный OPTIONS.
     */
    @JSBody(params = {"url", "contentType", "body", "timeoutMs", "callback"}, script =
        "var ctl = window.AbortController ? new AbortController() : null;" +
        "var timer = ctl ? setTimeout(function() { ctl.abort(); }, timeoutMs) : 0;" +
        "fetch(url, {method: 'POST', headers: {'Content-Type': contentType}, body: body.slice()," +
        "            signal: ctl ? ctl.signal : undefined})" +
        "  .then(function(r) { return r.text().then(function(t) { clearTimeout(timer); callback(r.status, t, null); }); })" +
        "  .catch(function(e) { clearTimeout(timer); callback(0, null, '' + e); });")
    static native void postBytes(String url, String contentType, Int8Array body, int timeoutMs, PostCallback callback);

    @JSFunctor
    interface BytesCallback extends JSObject {
        /** [data] — байты файла или null, если загрузить не вышло. */
        void loaded(Int8Array data);
    }

    /** Скачать файл по [url] целиком; ответ — в [callback], null при ошибке. */
    @JSBody(params = {"url", "callback"}, script =
        "fetch(url).then(function(r) {" +
        "  if (!r.ok) throw new Error('HTTP ' + r.status);" +
        "  return r.arrayBuffer();" +
        "}).then(function(b) { callback(new Int8Array(b)); })" +
        ".catch(function(e) { console.error('не удалось загрузить ' + url + ': ' + e); callback(null); });")
    static native void fetchBytes(String url, BytesCallback callback);

    /** Первый кадр меню показан — убрать экран загрузки страницы (src/main/web/loading.js). */
    @JSBody(script = "if (window.genomeiaLoaded) window.genomeiaLoaded();")
    static native void loaded();

    /**
     * Браузер отнял у игры графику (webglcontextlost): видеокарта не справилась. Признак страницы — или прямо
     * isContextLost() холста игры: событие приходит задачей позже, чем игра спотыкается о мёртвый контекст.
     * Тогда экран с объяснением показывает loading.js, а не падение (src/main/web).
     */
    @JSBody(script = "if (window.__genomeiaContextLost) return true;" +
        "var c = document.getElementById('canvas'); var gl = c && c.getContext && c.getContext('webgl2');" +
        "var lost = !!(gl && gl.isContextLost && gl.isContextLost());" +
        "if (lost && window.genomeiaContextLost) window.genomeiaContextLost(); return lost;")
    static native boolean contextLost();
}
