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
  if (document.body) build(); else document.addEventListener('DOMContentLoaded', build);

  var finished = false, hideTimer = 0;
  function hide() {
    if (finished) return;
    finished = true;
    if (!root) return;
    root.classList.add('done');
    hideTimer = setTimeout(function () { if (root && root.parentNode) root.parentNode.removeChild(root); }, 400);
  }
  window.genomeiaLoaded = hide;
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
  setInterval(function () {
    if (finished || stopped || localFile || !startable) return;
    var now = wasmLoaded;
    for (var k in assetLoaded) now += assetLoaded[k];
    var preparing = sizes && assetsTotal && wasmLoaded >= wasmTotal &&
      Object.keys(sizes).every(function (k) { return assetLoaded[k] >= sizes[k]; });
    if (now !== lastBytes || preparing) { lastBytes = now; lastChange = Date.now(); return; }
    if (Date.now() - lastChange > 30000) stop(T.stalled);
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
    var m = /\/assets\/(.+)$/.exec(String(url).split(/[?#]/)[0]);
    return m ? decodeURIComponent(m[1]).replace(/^\/+/, '') : null;
  }

  // Код игры: fetch(app.wasm) читается потоком — так видно, сколько уже пришло.
  var fetch0 = window.fetch;
  if (fetch0 && window.ReadableStream) {
    window.fetch = function (input, init) {
      var url = typeof input === 'string' ? input : (input && input.url) || '';
      if (!/app\.wasm(\?|$)/.test(url) || finished) return fetch0.apply(this, arguments);
      return fetch0.apply(this, arguments).then(function (r) {
        if (!r.ok || !r.body) return r;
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
      });
    };
  }

  // Ресурсы: XMLHttpRequest gdx-teavm.
  var open0 = XMLHttpRequest.prototype.open, send0 = XMLHttpRequest.prototype.send;
  XMLHttpRequest.prototype.open = function (method, url) {
    this.__genomeiaAsset = finished ? null : assetPath(url);
    return open0.apply(this, arguments);
  };
  XMLHttpRequest.prototype.send = function () {
    var path = this.__genomeiaAsset, xhr = this;
    if (path && path !== 'preload.txt') {
      xhr.addEventListener('progress', function (e) { assetLoaded[path] = Math.max(assetLoaded[path] || 0, e.loaded); render(); });
      xhr.addEventListener('loadend', function () {
        if (xhr.status === 200) assetLoaded[path] = sizes && sizes[path] ? sizes[path] : (assetLoaded[path] || 0);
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
