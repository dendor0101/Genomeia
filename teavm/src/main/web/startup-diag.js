// Причина неудачного запуска — на экран, а не только в консоль браузера.
//
// ЗАЧЕМ. При любой ошибке до первого кадра веб-версия показывала чёрный экран, а текст ошибки был
// только в консоли. На iPhone консоль открывается лишь с Mac (Safari → «Разработка»), и игроки
// присылали «чёрный экран» без причины (08.12, iPhone XR, iOS 18.7.6). Здесь:
//  - ошибки страницы, отклонённые промисы и сообщения об исключениях игры выводятся поверх холста;
//  - до загрузки игры проверяется, что умеет браузер (WebAssembly GC, WebGL2, рисование во float);
//  - этап запуска пишется в localStorage: следующий запуск знает, на каком этапе оборвался прошлый
//    (на экран не выводится — чаще всего страницу просто закрыли; строка идёт в отчёт и ?diag=1);
//  - ошибка до запуска игры уходит отчётом .bug на сервер отчётов (sendReport).
// Скрипт вставляет в index.html TeaVMBuilder.patchIndexHtml; ?diag=1 показывает панель всегда.
// Только язык ES2017 без зависимостей: страница должна сказать причину и в старом браузере.
(function () {
  var KEY = 'genomeia.startup.stage';
  var lines = [];
  var panel = null;
  // __GENOMEIA_DIAG — тестовая сборка одним файлом: там к адресу ?diag=1 не дописать.
  var forced = /[?&]diag=1/.test(location.search) || !!window.__GENOMEIA_DIAG;

  function show() {
    if (!document.body) { document.addEventListener('DOMContentLoaded', show); return; }
    if (!panel) {
      panel = document.createElement('div');
      panel.style.cssText = 'position:fixed;left:0;top:0;right:0;max-height:70vh;overflow:auto;z-index:2147483647;' +
        'background:rgba(20,0,0,0.92);color:#ffd9d0;font:12px/1.4 monospace;white-space:pre-wrap;' +
        'word-break:break-word;padding:10px 12px;-webkit-user-select:text;user-select:text';
      var close = document.createElement('button');
      close.textContent = '×';
      close.style.cssText = 'float:right;font-size:18px;margin-left:8px';
      close.onclick = function () { panel.style.display = 'none'; };
      panel.appendChild(close);
      panel.appendChild(document.createElement('span'));
      document.body.appendChild(panel);
    }
    panel.style.display = 'block';
    panel.lastChild.textContent = 'Genomeia — диагностика запуска / startup diagnostics\n' + lines.join('\n');
  }

  function add(text, important) {
    text = String(text);
    if (text.length > 1500) text = text.slice(0, 1500) + '…';
    lines.push(text);
    // Открыто файлом с диска: ошибки чтения файлов ожидаемы, объяснение уже на экране загрузки
    // (loading.js) — ни панели поверх него, ни отчёта (08.12 такой отчёт ушёл на сервер зря).
    if (location.protocol === 'file:' && !forced) return;
    // Графику сбросил браузер: всё, что упадёт следом, — его следствие. Экран с объяснением даёт
    // loading.js, вместо краша уходит пометка context-lost (graphicsLost).
    if (important && graphicsLost()) { onContextLost(); if (!forced) return; }
    // Код игры не скачался и после повторов (loading.js): связь, а не игра — экран загрузки уже просит проверить
    // интернет, отчёт о падении не нужен.
    if (important && window.__genomeiaNetworkFailed && !forced) return;
    // После исчерпания попыток оставляем на экране переведённое сообщение
    // загрузчика, но сохраняем путь сбойного ресурса для разработчика.
    if (important && window.__genomeiaAssetFailed && !forced) { scheduleReport(text); return; }
    // Браузер без WebAssembly GC: игру loading.js не запускает и уже отправил пометку no-wasm-gc, а ошибки дальше —
    // её следствие (09.12, itch-7, Chromebook на Chrome 77: «SyntaxError: Unexpected token '?'» в wasm-gc-runtime.min.js —
    // старый движок не разбирает ?. и ??, — и вслед за пометкой ушёл ещё и отчёт как о падении). Строка остаётся в пометке.
    if (important && window.__genomeiaNoWasmGc && !forced) return;
    // Ошибка — экран загрузки (loading.js) убрать: иначе круг крутился бы над упавшей игрой.
    if (important && window.genomeiaLoadingHide) window.genomeiaLoadingHide();
    if (important) scheduleReport(text);
    if (important || forced) show();
  }

  // ---- Отчёт об ошибке загрузки ----
  // Игра свои падения отправляет сама (CrashHandler) — но только когда она уже запущена
  // (BugSession). Ошибку раньше — код игры не разобрался (Safari), нет WebGL2, упала загрузка —
  // отправляет страница: маленький .bug (заголовок genombug + zip: manifest, crash.txt, meta.json)
  // тем же запросом, что игра (BugUploader: multipart «meta» + «bug»). Одна и та же ошибка — не
  // чаще раза в сутки, чтобы перезагрузки страницы не засыпали отчёты.
  var gameStarted = false, reportTimer = 0, firstError = '';

  // ---- Сброс графики браузером (webglcontextlost) ----
  // Видеокарта не справилась, браузер отнял у игры контекст WebGL (08.12, Linux, Chromium: «Debug shader
  // compilation failed» с пустыми журналами). Событие приходит задачей позже, чем игра споткнулась о
  // мёртвый контекст, поэтому при ошибке контекст проверяется и напрямую — но только когда игра уже
  // создала свой: раньше getContext создал бы его сам, с чужими настройками.
  var lostReported = false;
  function graphicsLost() {
    if (window.__genomeiaContextLost) return true;
    if (!gameStarted) return false;
    try {
      var c = document.getElementById('canvas');
      var gl = c && c.getContext && c.getContext('webgl2');
      return !!(gl && gl.isContextLost && gl.isContextLost());
    } catch (e) { return false; }
  }
  function onContextLost() {
    if (window.genomeiaContextLost) window.genomeiaContextLost();
    if (panel && !forced) panel.style.display = 'none';
    if (lostReported) return;
    // Safari 0e69f476: при создании WebGL сначала падает чтение строки версии,
    // затем приходит событие сброса. Стек уже в lines и попадёт в context-lost.
    if (reportTimer && /RuntimeError: access to a null reference/.test(firstError)) {
      clearTimeout(reportTimer);
      reportTimer = 0;
    }
    lostReported = true;
    stage('context-lost');
    lines.push('WebGL: контекст потерян / context lost');
    if (location.protocol !== 'file:') setTimeout(function () { sendReport('context-lost'); }, 1500);
  }
  document.addEventListener('webglcontextlost', function (e) {
    if (e.target && e.target.isConnected) onContextLost();
  }, true);
  function scheduleReport(text) {
    if (gameStarted || reportTimer) return;
    firstError = text;
    reportTimer = setTimeout(sendReport, 1500); // собрать и строки, пришедшие следом
  }
  /**
   * Таймаут до первого кадра — обычный report с кодом startup-stalled.
   * Ошибки и таймауты повторяем раз в сутки, пометки о поддержке и сбросе WebGL — раз в неделю.
   */
  function sendReport(kind) {
    kind = typeof kind === 'string' ? kind : 'crash';
    var build = window.__GENOMEIA_BUILD || {};
    if (!build.uploadUrl || !window.FormData || !window.fetch) return;
    var noWebgl2 = kind === 'no-webgl2';
    var lost = kind === 'context-lost';
    var noGc = kind === 'no-wasm-gc';
    var stalled = kind === 'report';
    var note = noWebgl2 || lost || noGc || stalled;
    var signature = (build.commit || '') + '|' + (note ? kind : firstError.slice(0, 200));
    var storeKey = noWebgl2 ? 'genomeia.noWebgl2Report' : lost ? 'genomeia.contextLostReport'
      : noGc ? 'genomeia.noWasmGcReport' : stalled ? 'genomeia.stallReport' : 'genomeia.loadReport';
    var period = note && !stalled ? 7 * 86400000 : 86400000;
    try {
      var sent = JSON.parse(localStorage.getItem(storeKey) || '{}');
      if (sent.sig === signature && Date.now() - sent.at < period) {
        lines.push('(отчёт уже отправлен / already reported)');
        if (panel) show();
        return;
      }
    } catch (e) { /* без localStorage — просто отправить */ }
    var now = new Date(), iso = now.toISOString();
    var meta = {
      format: 1, game: build.game || '?', kind: kind, source: 'web-loading', created: iso,
      platform: { type: 'WebGL', browser: navigator.userAgent },
      build: { commit: build.commit || '', branch: build.branch || '', dirty: !!build.dirty },
      description: noWebgl2 ? 'Нет WebGL2 — игра не запускалась (устройство или браузер не поддерживает)'
        : lost ? 'Браузер сбросил графику игры (webglcontextlost) — видеокарта не справилась'
        : noGc ? 'Нет WebAssembly GC — браузер слишком старый, игра не запускалась'
        : stalled ? 'startup-stalled · ' + stallInfo.stage + ' · ' + stallInfo.waitingFor + ' · ' + stallInfo.bytes + ' bytes'
        : 'Ошибка загрузки веб-версии: ' + firstError.slice(0, 300)
    };
    if (stalled) meta.startup = stallInfo;
    var manifest = ['format=1', 'game=' + meta.game, 'kind=' + kind, 'source=web-loading', 'created=' + iso,
      'build.commit=' + meta.build.commit, 'build.branch=' + meta.build.branch, 'build.dirty=' + meta.build.dirty,
      'platform=WebGL', 'browser=' + navigator.userAgent, 'page=' + location.href.split('?')[0]].join('\n') + '\n';
    // Сведения загрузчика (loading.js): например, коды ответов на app.wasm.
    (window.__genomeiaLoadNotes || []).forEach(function (note) { if (lines.indexOf(note) < 0) lines.push(note); });
    var text = (noWebgl2 ? 'Нет WebGL2 — игра не запускалась' : lost ? 'Браузер сбросил графику игры (webglcontextlost)'
      : noGc ? 'Нет WebAssembly GC — игра не запускалась'
      : stalled ? meta.description
      : 'Ошибка загрузки веб-версии (до запуска игры)') +
      '\n\n' + lines.join('\n') + '\n';
    var enc = new TextEncoder();
    var zip = makeZip([
      { name: 'manifest.properties', data: enc.encode(manifest) },
      { name: note ? 'description.txt' : 'crash.txt', data: enc.encode(text) },
      { name: 'meta.json', data: enc.encode(JSON.stringify(meta)) }
    ]);
    var bug = new Uint8Array(12 + zip.length);
    bug.set(enc.encode('genombug'), 0);
    bug.set([0, 0, 0, 1], 8);
    bug.set(zip, 12);
    var form = new FormData();
    form.append('meta', JSON.stringify(meta));
    var stamp = iso.replace(/[-:]/g, '').replace('T', '-').slice(0, 15);
    form.append('bug', new Blob([bug], { type: 'application/octet-stream' }), 'genomeia-' + stamp + '-web-load-' + kind + '.bug');
    fetch(build.uploadUrl, { method: 'POST', body: form }).then(function (r) {
      var ok = r.status === 201;
      if (ok) try { localStorage.setItem(storeKey, JSON.stringify({ sig: signature, at: Date.now() })); } catch (e) {}
      lines.push(ok ? 'Отчёт отправлен разработчику / report sent'
        : 'Отчёт не отправлен / report not sent: HTTP ' + r.status);
      if (!note || forced) show(); // при пометке игроку хватает текста экрана загрузки
    }).catch(function (e) {
      lines.push('Отчёт не отправлен / report not sent: ' + e);
      if (note && !forced) return;
      show();
    });
  }
  // zip без сжатия (stored): только то, что нужно .bug — заголовки, CRC-32, оглавление.
  var crcTable = null;
  function crc32(b) {
    if (!crcTable) {
      crcTable = new Uint32Array(256);
      for (var n = 0; n < 256; n++) { var c = n; for (var k = 0; k < 8; k++) c = c & 1 ? 0xEDB88320 ^ (c >>> 1) : c >>> 1; crcTable[n] = c >>> 0; }
    }
    var crc = 0xFFFFFFFF;
    for (var i = 0; i < b.length; i++) crc = crcTable[(crc ^ b[i]) & 0xFF] ^ (crc >>> 8);
    return (crc ^ 0xFFFFFFFF) >>> 0;
  }
  function makeZip(entries) {
    var enc = new TextEncoder(), parts = [], central = [], offset = 0;
    function u16(v) { return [v & 255, (v >>> 8) & 255]; }
    function u32(v) { return [v & 255, (v >>> 8) & 255, (v >>> 16) & 255, (v >>> 24) & 255]; }
    entries.forEach(function (e) {
      var name = enc.encode(e.name), crc = crc32(e.data), size = e.data.length;
      var common = [].concat(u16(20), u16(0x0800), u16(0), u16(0), u16(0x21), u32(crc), u32(size), u32(size), u16(name.length), u16(0));
      var local = new Uint8Array([].concat(u32(0x04034b50), common));
      parts.push(local, name, e.data);
      central.push(new Uint8Array([].concat(u32(0x02014b50), u16(20), common, u16(0), u16(0), u16(0), u32(0), u32(offset))), name);
      offset += local.length + name.length + size;
    });
    var centralSize = central.reduce(function (s, p) { return s + p.length; }, 0);
    var end = new Uint8Array([].concat(u32(0x06054b50), u16(0), u16(0), u16(entries.length), u16(entries.length),
      u32(centralSize), u32(offset), u16(0)));
    var all = parts.concat(central, [end]), total = all.reduce(function (s, p) { return s + p.length; }, 0);
    var out = new Uint8Array(total), at = 0;
    all.forEach(function (p) { out.set(p, at); at += p.length; });
    return out;
  }

  var currentStage = 'page', stallInfo = null, ready = false;
  window.genomeiaStartupReady = function () {
    ready = true;
    stage('menu');
    if (stallInfo && panel && !forced && !firstError) panel.style.display = 'none';
  };
  window.genomeiaStartupStalled = function (bytes, preparing) {
    // BugSession уже мог начаться, пока игра ещё не показала первый кадр.
    // Один отчёт на запуск, без дублей уже диагностированных сбоев.
    if (ready || stallInfo || lostReported || firstError || document.hidden ||
        location.protocol === 'file:' || !gc || window.__genomeiaNoWasmGc || window.__genomeiaNoWebgl2 ||
        window.__genomeiaNetworkFailed || window.__genomeiaAssetFailed) return;
    if (graphicsLost()) { onContextLost(); return; }
    stallInfo = { code: 'startup-stalled', stage: currentStage, bytes: bytes,
      waitingFor: preparing ? 'first-frame' : 'download' };
    lines.push('Startup stalled · stage=' + currentStage + ' · bytes=' + bytes +
      (preparing ? ' · waiting for first frame' : ' · waiting for downloads'));
    show();
    sendReport('report');
  };
  function stage(name) {
    currentStage = name;
    try { localStorage.setItem(KEY, name + ' @ ' + new Date().toISOString()); } catch (e) { /* приватный режим */ }
  }

  // Прошлый запуск не дошёл до меню: чаще всего игрок просто закрыл страницу во время загрузки —
  // на экран это не выводится (автор, 08.12), строка остаётся только для отчёта и ?diag=1.
  try {
    var last = localStorage.getItem(KEY);
    if (last && last.indexOf('menu ') !== 0) {
      add('Прошлый запуск не дошёл до меню / previous launch stopped at: ' + last, false);
    }
  } catch (e) { /* нет localStorage */ }
  stage('page');

  add('UA: ' + navigator.userAgent);
  if (navigator.deviceMemory) add('deviceMemory: ' + navigator.deviceMemory + ' GB');
  if (window.__genomeiaMemoryStorage) add('localStorage закрыт браузером — настройки только в памяти / storage blocked', false);

  // WebAssembly GC: модуль с одним типом struct {} — его принимает только браузер с GC.
  var gc = false;
  try {
    gc = typeof WebAssembly === 'object' &&
      WebAssembly.validate(new Uint8Array([0, 97, 115, 109, 1, 0, 0, 0, 1, 3, 1, 0x5f, 0]));
  } catch (e) { gc = false; }
  // Без GC игру loading.js не запускает и объясняет игроку словами: это не падение, а пометка no-wasm-gc
  // (08.12: старый браузер на Android присылал отчёт как о краше).
  add('WebAssembly GC: ' + (gc ? 'да / yes' : 'НЕТ / NO'), false);
  if (!gc) {
    add('Браузер не умеет WebAssembly GC: нужен Safari 18.2+, Chrome 119+ или Firefox 120+.\n' +
      'This browser lacks WebAssembly GC: Safari 18.2+, Chrome 119+ or Firefox 120+ is required.', false);
    if (location.protocol !== 'file:') setTimeout(function () { sendReport('no-wasm-gc'); }, 0);
  }

  try {
    var gl = window.__genomeiaNoWebgl2 ? null : document.createElement('canvas').getContext('webgl2');
    if (!gl) {
      // Игру loading.js не запускает и пишет игроку, что устройство не поддерживается. Это не
      // падение: вместо отчёта crash — короткая пометка no-webgl2, чтобы видеть, как часто бывает.
      add('WebGL2: НЕТ / NO', false);
      if (location.protocol !== 'file:') setTimeout(function () { sendReport('no-webgl2'); }, 0);
    } else {
      var need = ['EXT_color_buffer_float', 'EXT_color_buffer_half_float', 'OES_texture_float_linear', 'EXT_float_blend'];
      var have = need.filter(function (n) { return !!gl.getExtension(n); });
      var dbg = gl.getExtension('WEBGL_debug_renderer_info');
      add('WebGL2: ' + (dbg ? gl.getParameter(dbg.UNMASKED_RENDERER_WEBGL) : gl.getParameter(gl.RENDERER)) +
        '\nрасширения / extensions: ' + have.join(', '), false);
      // Без EXT_color_buffer_float игра сама отключает микроскоп (PlatformTuning.microscopeSupported, 09.12) — это
      // сведение для отчёта, а не ошибка: раньше здесь была красная панель, отчёт crash и вечный экран загрузки
      // поверх работающей игры (Firefox без расширения, проверка сборки 8c65ff93).
      if (have.indexOf('EXT_color_buffer_float') < 0) add('Нет EXT_color_buffer_float: микроскоп выключен, мир в отладочном виде / no float buffers', false);
      var lose = gl.getExtension('WEBGL_lose_context');
      if (lose) lose.loseContext(); // проверочный контекст не должен отнимать память у игры
    }
  } catch (e) {
    add('WebGL2: ошибка / error ' + e, true);
  }

  // Ошибка целиком из расширения браузера: в стеке есть адреса, и все они — moz-/chrome-/safari-web-extension://.
  // Firefox приписывает ошибку такого скрипта самой странице (09.12, itch-8, Firefox 162: «SyntaxError: `` literal not
  // terminated … @ index.html:243» — весь стек из sandbox/injected-web.js менеджера пользовательских скриптов, игра тут ни
  // при чём, а ушёл отчёт как о падении загрузки). Хоть один кадр с адреса игры — ошибка наша, отчёт как раньше.
  function fromExtension(error) {
    var stack = error && error.stack ? String(error.stack) : '';
    // В тексте исключения могут быть ссылки на документацию (wxt/storage).
    // Проверяем адреса в кадрах, в том числе смешанный eval в одной строке.
    var frames = stack.split('\n').filter(function (s) {
      return /^\s*at\s/.test(s) || /@[a-z-]+:\/\//i.test(s) || /^\s*[a-z-]+:\/\//i.test(s);
    });
    var urls = frames.join('\n').match(/[a-z][a-z0-9+.-]*:\/\//ig) || [];
    return urls.length > 0 && urls.every(function (url) {
      return /^(moz|chrome|safari-web)-extension:\/\//i.test(url);
    });
  }

  window.addEventListener('error', function (e) {
    // «Script error.» без файла и без объекта ошибки — так браузер прячет ошибку скрипта с ЧУЖОГО адреса (расширение,
    // обёртка itch.io): наши скрипты лежат на адресе страницы, и их ошибки приходят с текстом и файлом. Это сведение
    // для отчёта, а не падение игры (09.12, itch-7, Safari 26 на Mac: два «Script error.» — красная панель и отчёт).
    var foreign = !e.filename && !e.error && /^Script error\.?$/.test(String(e.message)) || fromExtension(e.error);
    add('error: ' + (e.message || e) + (e.filename ? ' @ ' + e.filename + ':' + e.lineno : '') +
      (e.error && e.error.stack ? '\n' + e.error.stack : ''), !foreign);
  });
  window.addEventListener('unhandledrejection', function (e) {
    // Текст ошибки и стек вместе: в Firefox стек не начинается с текста ошибки, и отчёт без него немой (09.12,
    // Firefox 161 на Windows ARM прислал один стек, без причины).
    var r = e.reason, s = String(r);
    if (r && r.stack) s = String(r.stack).indexOf(s) === 0 ? String(r.stack) : s + '\n' + r.stack;
    add('unhandled: ' + s, !fromExtension(r));
  });

  // Исключения игры TeaVM печатает в консоль (Fatal error, стек). Этапы запуска — по её же строкам.
  function hook(kind) {
    var original = console[kind];
    if (!original) return;
    console[kind] = function () {
      try {
        var s = Array.prototype.map.call(arguments, function (a) {
          return a && a.stack ? a.stack : String(a);
        }).join(' ');
        if (/BugSession:/.test(s)) { stage('game-started'); gameStarted = true; }
        else if (/TissueMicroscope:/.test(s)) stage('menu');
        // Текст краша для журнала (CrashHandler) — игра сама показывает окно отчёта, панель не нужна.
        if (/^GenomeiaCrash:/.test(s)) return original.apply(console, arguments);
        // База файлов не открылась (хранилище закрыто браузером, loading.js): игра идёт без сохранения — это сведение
        // для отчёта, а не падение (09.12; и наш TeaVMLauncher, и LocalDBStorage gdx-teavm пишут об этом в System.err).
        if (/IndexedDB/.test(s) && !/Exception|Fatal|RuntimeError/.test(s)) {
          add(kind + ': ' + s, false);
          return original.apply(console, arguments);
        }
        // Сообщение сторонней оболочки вкладки, а не исключение игры.
        if (kind === 'log' && /^\[LOAD\] Error in initializing tab: TypeError: parent\.updateOmni is not a function$/.test(s)) {
          add(kind + ': ' + s, false);
        } else if (kind === 'error' || /Exception|Fatal|RuntimeError|Error:/.test(s)) add(kind + ': ' + s, true);
      } catch (e) { /* диагностика не должна ломать игру */ }
      return original.apply(console, arguments);
    };
  }
  ['log', 'info', 'warn', 'error', 'group', 'groupCollapsed'].forEach(hook);

  window.addEventListener('load', function () { stage('loading-wasm'); });
  if (forced) show();
})();
