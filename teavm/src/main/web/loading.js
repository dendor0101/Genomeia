// Экран загрузки поверх холста — до первого кадра меню.
//
// ЗАЧЕМ (08.12, автор: «между загрузкой libgdx и меню чёрный экран — человек думает, что всё
// зависло»; затем «показывать не просто круг, а реальные проценты загруженных данных»). После
// предзагрузки ресурсов игра одним длинным кадром собирает шрифты, фон микроскопа и меню (на ПК
// ~1.5 с, на телефоне дольше) — холст в это время ничего не рисует. Пока игра занята, страница тоже
// не перерисовывается, но анимация вращения (transform) идёт в потоке композитора браузера — круг
// крутится и тогда.
//
// ПРОЦЕНТЫ — ПО БАЙТАМ. Скачивается код игры (app.wasm, размер вписывает сборка —
// window.__GENOMEIA_BUILD.wasmSize) и файлы списка предзагрузки assets/preload.txt (в строке списка —
// размер файла). Код игры качается через fetch — он перехвачен и читается потоком; файлы — через
// XMLHttpRequest gdx-teavm — у них считаются события progress, а по завершении берётся точный
// размер из списка (браузер может считать сжатые байты). Байты — разжатые, как в сборке.
//
// Убирает экран игра — window.genomeiaLoaded() после первого показанного кадра
// (TeaVMLauncher.WebGame.render); ошибку запуска показывает startup-diag.js и тоже убирает экран.
//
// ЯЗЫК. Тексты — ключи web.loading.* из MyBundle*.properties, сборка вписывает их в страницу
// (window.__GENOMEIA_LOADING_TEXT, TeaVMBuilder.loadingTextScript). Язык — тот, что игрок выбрал в
// игре (gdx-teavm хранит настройки в localStorage: «pref:app:genomeia:language» + «s» — тип строки,
// UserPreferences.LANGUAGE), иначе язык браузера, иначе английский.
//
// НЕ ЗАГРУЗИТСЯ НИКОГДА — так и сказать, а не крутить круг: страница открыта файлом с диска
// (браузер не даёт читать соседние файлы; 08.12 автор открыл index.html из zip — «бесконечная
// загрузка») или 30 с не пришло ни байта.
(function () {
  // ХРАНИЛИЩЕ ЗАКРЫТО БРАУЗЕРОМ (09.12, itch-6, Firefox на Windows ARM: «The operation is insecure» при старте). Когда
  // закрыты куки сторонних сайтов, а itch.io показывает игру во фрейме с другого адреса, само обращение к localStorage
  // бросает SecurityError — а настройки игры gdx-teavm хранит там (WebPreferences), и игра упала бы на первом же чтении
  // настроек. Тогда — хранилище в памяти: игра идёт, настройки живут до закрытия страницы. Файлы игрока (IndexedDB)
  // в этом случае тоже не сохраняются — это WebStorage.loadAll.
  //
  // IndexedDB при запрете бросает прямо из indexedDB.open, а файловая система gdx-teavm (LocalDBStorage) открывает свою
  // базу при старте игры и ждёт ошибку только событием onerror — исключение роняло запуск. Поэтому open обёрнут: вместо
  // исключения — запрос, который сразу завершается ошибкой; так обе базы (наша и gdx-teavm) идут по пути «нет базы».
  (function () {
    function failed(err) {
      var req = { result: null, error: err, readyState: 'done', source: null, transaction: null,
        onerror: null, onsuccess: null, onupgradeneeded: null, onblocked: null };
      setTimeout(function () { if (req.onerror) req.onerror({ type: 'error', target: req }); }, 0);
      return req;
    }
    var idb;
    try { idb = window.indexedDB; } catch (e) {
      try { Object.defineProperty(window, 'indexedDB', { configurable: true, value: { open: function () { return failed(e); } } }); } catch (e2) {}
      window.__genomeiaNoIndexedDb = true;
      return;
    }
    if (!idb || typeof idb.open !== 'function') return;
    var open0 = idb.open;
    try {
      idb.open = function () {
        try { return open0.apply(idb, arguments); } catch (e) { window.__genomeiaNoIndexedDb = true; return failed(e); }
      };
    } catch (e) { /* не вышло — WebStorage.loadAll поймает своё, а gdx-teavm упадёт с понятной причиной в отчёте */ }
  })();
  (function () {
    try { if (window.localStorage) return; } catch (e) { /* закрыто — подменить */ }
    var data = {}, keys = [];
    var mem = {
      getItem: function (k) { k = String(k); return Object.prototype.hasOwnProperty.call(data, k) ? data[k] : null; },
      setItem: function (k, v) { k = String(k); if (!Object.prototype.hasOwnProperty.call(data, k)) keys.push(k); data[k] = String(v); },
      removeItem: function (k) { k = String(k); if (!Object.prototype.hasOwnProperty.call(data, k)) return; delete data[k]; keys.splice(keys.indexOf(k), 1); },
      key: function (i) { return i >= 0 && i < keys.length ? keys[i] : null; },
      clear: function () { data = {}; keys = []; }
    };
    Object.defineProperty(mem, 'length', { get: function () { return keys.length; } });
    try {
      Object.defineProperty(window, 'localStorage', { configurable: true, value: mem });
      window.__genomeiaMemoryStorage = true;
    } catch (e) { /* не вышло — игра упадёт на настройках, отчёт скажет почему */ }
  })();
  var all = window.__GENOMEIA_LOADING_TEXT || {};
  function pick() {
    var tags = [];
    try { tags.push(localStorage.getItem('pref:app:genomeia:languages') || ''); } catch (e) {}
    (navigator.languages || [navigator.language || '']).forEach(function (l) { tags.push(String(l).toLowerCase()); });
    for (var i = 0; i < tags.length; i++) {
      var t = tags[i];
      if (!t) continue;
      if (all[t]) return all[t];
      var base = t.split(/[-_]/)[0];
      if (all[base]) return all[base];
    }
    return all.en || {};
  }
  var T = pick();
  T.load = T.load || 'Loading';
  T.of = T.of || 'of';
  T.mb = T.mb || 'MB';
  T.prepare = T.prepare || 'Preparing the game…';
  var localFile = location.protocol === 'file:';
  window.__genomeiaLocalFile = localFile;

  // БЕЗ WebGL2 ИГРУ НЕ ЗАПУСКАТЬ (08.12, отчёт игрока с itch.io: Chrome на Windows без WebGL2 — чаще
  // всего выключено аппаратное ускорение; загрузка шла дальше и падала «pixelStorei is not defined»).
  // Автор: «говорил, что игра аппаратно не поддерживается, попробуйте нативную версию». Проверка —
  // пробный контекст на отдельном холсте (сразу отпускается). Нет — старт игры (слушатель load
  // шаблона gdx-teavm) не вызывается: наш слушатель стоит раньше и обрывает событие.
  var webgl2 = (function () {
    try {
      var gl = document.createElement('canvas').getContext('webgl2');
      if (!gl) return false;
      var lose = gl.getExtension('WEBGL_lose_context');
      if (lose) lose.loseContext();
      return true;
    } catch (e) { return false; }
  })();
  window.__genomeiaNoWebgl2 = !webgl2;
  // БЕЗ WebAssembly GC ИГРУ ТОЖЕ НЕ ЗАПУСКАТЬ (08.12, игрок с itch.io: Android 13, браузер HeyTap на Chrome 115 —
  // «CompileError: Unknown type code 0x5e», красная панель и отчёт как о падении). Код игры собран в wasm с GC:
  // старому браузеру его не прочитать никак. Модуль с одним типом struct {} принимает только браузер с GC.
  var wasmGc = (function () {
    try {
      return typeof WebAssembly === 'object' &&
        WebAssembly.validate(new Uint8Array([0, 97, 115, 109, 1, 0, 0, 0, 1, 3, 1, 0x5f, 0]));
    } catch (e) { return false; }
  })();
  window.__genomeiaNoWasmGc = !wasmGc;
  var startable = webgl2 && wasmGc;
  if (!startable && !localFile) {
    window.addEventListener('load', function (e) { e.stopImmediatePropagation(); }, true);
  }

  var style = document.createElement('style');
  style.textContent =
    '#genomeia-loading{position:fixed;inset:0;z-index:2147483000;display:flex;flex-direction:column;align-items:center;' +
    'justify-content:center;gap:18px;background:#0b0b10;color:#d8c9a0;font:15px/1.4 system-ui,-apple-system,Segoe UI,Roboto,sans-serif;' +
    'transition:opacity .35s ease}' +
    '#genomeia-loading.done{opacity:0;pointer-events:none}' +
    '#genomeia-loading .t{font-size:28px;font-weight:700;letter-spacing:.12em;color:#b9a473}' +
    '#genomeia-loading .s{width:44px;height:44px;border-radius:50%;border:4px solid rgba(185,164,115,.2);' +
    'border-top-color:#b9a473;animation:genomeia-spin .9s linear infinite;will-change:transform}' +
    '#genomeia-loading .b{width:min(320px,70vw);height:6px;border-radius:3px;background:rgba(185,164,115,.18);overflow:hidden}' +
    '#genomeia-loading .b i{display:block;height:100%;width:0;background:#b9a473;transition:width .2s}' +
    '#genomeia-loading .m{min-height:1.4em;text-align:center;padding:0 16px;opacity:.85;font-variant-numeric:tabular-nums}' +
    '@keyframes genomeia-spin{to{transform:rotate(360deg)}}';
  document.head.appendChild(style);

  var root, bar, msg;
  function build() {
    var fallback = document.getElementById('genomeia-boot');
    if (fallback && fallback.parentNode) fallback.parentNode.removeChild(fallback);
    // Убрать экран велели раньше, чем появился <body> (ошибка в скрипте из <head>): не создавать его вовсе —
    // иначе «Загрузка…» висела бы поверх игры навсегда (hide без root ничего не убирает; 09.12).
    if (finished) return;
    root = document.createElement('div');
    root.id = 'genomeia-loading';
    root.innerHTML = '<div class="t">GENOMEIA</div><div class="s"></div><div class="b"><i></i></div><div class="m"></div>';
    bar = root.querySelector('.b i');
    msg = root.querySelector('.m');
    msg.textContent = T.load + '…';
    document.body.appendChild(root);
    if (localFile) stop(T.localFile);
    else if (!wasmGc) stop(T.noWasmGc);
    else if (!webgl2) stop(T.noWebgl2);
    else render();
  }

  /** Загрузка не пойдёт: круг остановить, полосу убрать, объяснить словами. */
  var stopped = false;
  function stop(text) {
    if (stopped || finished || !root) return;
    stopped = true;
    root.querySelector('.s').style.animation = 'none';
    root.querySelector('.s').style.borderTopColor = 'rgba(185,164,115,.2)';
    root.querySelector('.b').style.display = 'none';
    msg.style.maxWidth = '560px';
    msg.textContent = text || '';
  }
  window.genomeiaLoadingStop = stop;
  window.genomeiaLoadFailed = function () { window.__genomeiaAssetFailed = true; stop(T.stalled); };
  if (document.body) build(); else document.addEventListener('DOMContentLoaded', build);

  var finished = false, hideTimer = 0;
  function hide() {
    if (finished) return;
    finished = true;
    if (!root) return;
    root.classList.add('done');
    hideTimer = setTimeout(function () { if (root && root.parentNode) root.parentNode.removeChild(root); }, 400);
  }
  window.genomeiaLoaded = function () {
    hide();
    if (window.genomeiaStartupReady) window.genomeiaStartupReady();
  };
  window.genomeiaLoadingHide = hide;

  // ГРАФИКУ СБРОСИЛ БРАУЗЕР (08.12, отчёт игрока: Linux, Chromium — фон меню отрисовал микроскоп, затем
  // сборка отладочных шейдеров вернула пустые журналы, игра упала «Debug shader compilation failed»).
  // Пустой журнал шейдера — так WebGL отвечает при потерянном контексте: видеокарта не справилась, и
  // браузер сбросил графику. Вернуть её игре нельзя (все текстуры и шейдеры пропали) — только
  // перезагрузка страницы. Значит, не красная панель с крашем, а тот же экран, что при загрузке, и
  // понятные слова. Пробные холсты проверок (не в документе) сюда не попадают: их событие не проходит
  // через document.
  var lostShown = false;
  function contextLost() {
    if (lostShown) return;
    lostShown = true;
    window.__genomeiaContextLost = true;
    if (!document.body) return;
    clearTimeout(hideTimer);
    if (!root || !root.parentNode) {
      root = document.createElement('div');
      root.id = 'genomeia-loading';
      root.innerHTML = '<div class="t">GENOMEIA</div><div class="s"></div><div class="b"><i></i></div><div class="m"></div>';
      bar = root.querySelector('.b i');
      msg = root.querySelector('.m');
      document.body.appendChild(root);
    }
    root.classList.remove('done');
    finished = false;
    stopped = false;
    stop(T.contextLost || 'The browser reset the graphics. Reload the page.');
  }
  window.genomeiaContextLost = contextLost;

  // СТРАНИЦА УШЛА — СОБЫТИЕ ВИДИМОСТИ ДО gdx-teavm НЕ ДОХОДИТ (08.12, отчёт с itch.io на сборке c11e97e8: «RuntimeError:
  // dereferencing a null pointer» дважды в WebApplication.handleEvent). На pagehide gdx-teavm выгружает игру и обнуляет
  // её слушатель, а его же обработчик visibilitychange потом зовёт у слушателя pause()/resume() без проверки — уход со
  // страницы и возврат (кнопка «Назад», кэш страниц браузера) роняли её. Наш перехват стоит на window в фазе захвата —
  // раньше обработчика на document. Вернулась из кэша страниц — игра уже выгружена: перезагрузить, а не показать мёртвую.
  var pageGone = false;
  window.addEventListener('pagehide', function () { pageGone = true; }, true);
  window.addEventListener('visibilitychange', function (e) { if (pageGone) e.stopImmediatePropagation(); }, true);
  window.addEventListener('pageshow', function (e) { if (e.persisted) location.reload(); });
  document.addEventListener('webglcontextlost', function (e) {
    if (e.target && e.target.isConnected) contextLost();
  }, true);

  // ---- байты ----
  var info = window.__GENOMEIA_BUILD || {};
  var wasmTotal = info.wasmSize || 0, wasmLoaded = 0;
  var sizes = null, assetsTotal = 0;        // путь из preload.txt → размер
  var assetLoaded = {};                     // путь → скачано байт
  var pending = 0;
  var lastBytes = -1, lastChange = Date.now();
  // Ни байта за 30 с, а качать ещё есть что — загрузка встала (сеть пропала, сервер не отвечает).
  //
  // ВКЛАДКА В ФОНЕ НЕ СЧИТАЕТСЯ (08.12, нашёл BUILD на itch.io: игру открыли и переключились на другую вкладку —
  // вернулись к «Загрузка остановилась», хотя сеть была). Скрытую вкладку браузер тормозит: и скачивание, и таймеры.
  // Пока document.hidden, отсчёт стоит; после возвращения он начинается заново.
  document.addEventListener('visibilitychange', function () { if (!document.hidden) lastChange = Date.now(); });
  setInterval(function () {
    if (finished || stopped || localFile || !startable) return;
    if (document.hidden) { lastChange = Date.now(); return; }
    var now = wasmLoaded;
    for (var k in assetLoaded) now += assetLoaded[k];
    var preparing = sizes && assetsTotal && wasmLoaded >= wasmTotal &&
      Object.keys(sizes).every(function (k) { return assetLoaded[k] >= sizes[k]; });
    if (now !== lastBytes) { lastBytes = now; lastChange = Date.now(); return; }
    // После последнего байта ждём ещё первую отрисовку. Раньше preparing
    // каждую проверку обнулял таймер, даже когда запуск уже не продвигался.
    if (Date.now() - lastChange > (preparing ? 90000 : 30000)) {
      if (!preparing) stop(T.stalled);
      if (window.genomeiaStartupStalled) window.genomeiaStartupStalled(now, !!preparing);
    }
  }, 2000);

  function render() {
    if (finished || stopped || !bar) return;
    if (pending) return;
    pending = requestAnimationFrame(function () {
      pending = 0;
      if (finished || stopped || !bar) return;
      var total = wasmTotal + assetsTotal;
      var got = Math.min(wasmLoaded, wasmTotal);
      for (var k in assetLoaded) got += sizes && sizes[k] ? Math.min(assetLoaded[k], sizes[k]) : 0;
      if (!total) { msg.textContent = T.load + '…'; return; }
      var p = Math.min(1, got / total);
      bar.style.width = (p * 100).toFixed(1) + '%';
      var allAssets = sizes && assetsTotal && Object.keys(sizes).every(function (k) { return assetLoaded[k] >= sizes[k]; });
      msg.textContent = allAssets && wasmLoaded >= wasmTotal ? T.prepare
        : T.load + ' ' + Math.floor(p * 100) + '% · ' + (got / 1048576).toFixed(1) + ' ' + T.of + ' ' +
          (total / 1048576).toFixed(1) + ' ' + T.mb;
    });
  }
  function assetPath(url) {
    var m = /(?:^|\/)assets\/(.+)$/.exec(String(url).split(/[?#]/)[0]);
    if (!m) return null;
    try { return decodeURIComponent(m[1]).replace(/^\/+/, ''); } catch (_) { return null; }
  }

  // Код игры: fetch(app.wasm) читается потоком — так видно, сколько уже пришло.
  //
  // ОБРЫВ СВЯЗИ ПОСРЕДИ СКАЧИВАНИЯ (09.12, отчёт с itch.io: Edge 158 — «unhandled: TypeError: network error», красная
  // панель и отчёт как о падении игры). Так Chrome отклоняет чтение тела ответа, когда соединение рвётся на середине
  // (в Firefox — «NetworkError…», в Safari — «Load failed»). Это не ошибка игры: код скачивается заново, до двух раз
  // (через 1 и 2 с), а если связи так и нет — экран загрузки говорит «проверьте интернет» (T.stalled), и
  // startup-diag.js не шлёт отчёт (__genomeiaNetworkFailed).
  var fetch0 = window.fetch;
  if (fetch0 && window.ReadableStream) {
    window.fetch = function (input, init) {
      var url = typeof input === 'string' ? input : (input && input.url) || '';
      if (!/app\.wasm(\?|$)/.test(url) || finished) return fetch0.apply(this, arguments);
      var self = this, tries = 0;
      function attempt() {
        wasmLoaded = 0;
        // Повторно запрашиваем файл у сервера, даже если браузер закэшировал 404 во время выкладки.
        var options = tries ? Object.assign({}, init, {cache: 'reload'}) : init;
        return fetch0.call(self, input, options).then(function (r) {
          if (!r.ok) {
            // Safari компилировал страницу ошибки как wasm и сообщал о неверном MIME (485385d1).
            var message = 'app.wasm: HTTP ' + r.status + (r.statusText ? ' ' + r.statusText : '');
            (window.__genomeiaLoadNotes = window.__genomeiaLoadNotes || []).push(message + ', попытка ' + (tries + 1));
            var failure = new Error(message);
            failure.wasmHttpError = true;
            throw failure;
          }
          if (!r.body) return r;
          var reader = r.body.getReader(), chunks = [];
          function pump() {
            return reader.read().then(function (step) {
              if (step.done) return new Response(new Blob(chunks), { status: 200, headers: { 'Content-Type': 'application/wasm' } });
              chunks.push(step.value);
              wasmLoaded += step.value.length;
              render();
              return pump();
            });
          }
          return pump();
        }).catch(function (e) {
          if (init && init.signal && init.signal.aborted) throw e;
          if (++tries <= 2) return new Promise(function (ok) { setTimeout(ok, 1000 * tries); }).then(attempt);
          // Сохраняем отчёт об ошибке сервера. Только обрыв без ответа считаем потерей сети.
          if (e && e.wasmHttpError) throw e;
          window.__genomeiaNetworkFailed = true;
          stop(T.stalled);
          throw e;
        });
      }
      return attempt();
    };
  }

  // ChromeOS, 94be86b4 и 9a3c2b21. В 32-битной вкладке может не найтись
  // адресного пространства для линейной памяти с обычным потолком TeaVM 2 ГиБ.
  // У 8fa31899 отказала и попытка с 512 МиБ. Подбираем память до повторной
  // загрузки модуля, чтобы не скачивать и не компилировать его для каждого лимита.
  window.genomeiaLoadWasm = function (path) {
    function allocationFailed(e) {
      return e instanceof RangeError && /WebAssembly\.Memory\(\): could not allocate memory/.test(e.message);
    }
    return TeaVM.wasmGC.load(path).catch(function (error) {
      if (!allocationFailed(error)) throw error;
      for (var mib = 512; mib >= 128; mib /= 2) {
        (window.__genomeiaLoadNotes = window.__genomeiaLoadNotes || []).push('Wasm memory: retry, max ' + mib + ' MiB');
        var memory;
        try {
          // Страница Wasm равна 64 КиБ. Начальные 4 МиБ покрывают минимум app.wasm,
          // совместимость импорта проверяет wasm.cjs на настоящей сборке.
          memory = new WebAssembly.Memory({ initial: 64, maximum: mib * 16 });
        } catch (e) {
          if (!allocationFailed(e) || mib === 128) throw e;
          continue;
        }
        return TeaVM.wasmGC.load(path, { memory: { external: memory, maxSize: mib * 1024 * 1024 } });
      }
    });
  };

  // Ресурсы: XMLHttpRequest gdx-teavm.
  var open0 = XMLHttpRequest.prototype.open, send0 = XMLHttpRequest.prototype.send;
  var missing = Object.create(null);
  window.genomeiaAssetSize = function (path) { return sizes && sizes[path] || 0; };
  XMLHttpRequest.prototype.open = function (method, url) {
    var path = this.__genomeiaAsset = finished || method !== 'GET' ? null : assetPath(url);
    // GamePreloader даёт файлу ещё одну попытку. Не читаем прежнюю 404 из кэша.
    if (path && missing[path] && typeof url === 'string' && !/[?#]/.test(url)) {
      arguments[1] = url + '?genomeia-retry=1';
    }
    return open0.apply(this, arguments);
  };
  XMLHttpRequest.prototype.send = function () {
    var path = this.__genomeiaAsset, xhr = this;
    if (path && path !== 'preload.txt') {
      xhr.addEventListener('progress', function (e) { assetLoaded[path] = Math.max(assetLoaded[path] || 0, e.loaded); render(); });
      xhr.addEventListener('loadend', function () {
        if (xhr.status === 200) {
          var expected = window.genomeiaAssetSize(path);
          if (xhr.responseType === 'arraybuffer' && (!xhr.response || xhr.response.byteLength < (expected || 1))) {
            missing[path] = true;
            assetLoaded[path] = 0;
          } else assetLoaded[path] = expected || (assetLoaded[path] || 0);
        }
        else if (!finished && (xhr.status === 404 || xhr.status === 0 || xhr.status >= 500)) {
          if (xhr.status === 404) missing[path] = true;
          var notes = window.__genomeiaLoadNotes = window.__genomeiaLoadNotes || [];
          if (notes.length < 12 && /^[a-zA-Z0-9_./-]{1,120}$/.test(path)) notes.push(path + ': HTTP ' + xhr.status);
        }
        render();
      });
    }
    return send0.apply(this, arguments);
  };

  // Размеры файлов предзагрузки — из того же списка, что читает gdx-teavm.
  fetch0.call(window, 'assets/preload.txt').then(function (r) { return r.ok ? r.text() : ''; }).then(function (text) {
    var map = {}, sum = 0;
    text.split('\n').forEach(function (line) {
      var t = line.split(':');
      if (t.length !== 5) return;
      var path = t[2].trim().replace(/^\/+/, ''), size = parseInt(t[3], 10) || 0;
      if (!path || path === 'preload.txt') return;
      map[path] = size;
      sum += size;
    });
    sizes = map;
    assetsTotal = sum;
    render();
  }).catch(function () {});
})();
