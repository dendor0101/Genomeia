// Порядок событий запуска Safari. Сеть и отправка отчётов отключены.
const fs = require('node:fs');
const vm = require('node:vm');
const path = require('node:path');
const assert = require('node:assert/strict');
const script = fs.readFileSync(path.join(__dirname, '../../main/web/startup-diag.js'), 'utf8');
function pending(message, lost) {
    const events = {}, timers = new Map();
    const listen = (name, fn) => { events[name] = fn; };
    let id = 0;
    const env = {
        window: { addEventListener: listen },
        document: { addEventListener: listen, createElement: () => ({
            getContext: () => ({ getExtension: () => null, getParameter: () => 'test' })
        }) },
        location: { protocol: 'https:', search: '' }, navigator: { userAgent: 'test' },
        setTimeout: fn => { timers.set(++id, fn); return id; },
        clearTimeout: token => timers.delete(token)
    };
    vm.runInNewContext(script, env);
    events.error({ message, filename: 'wasm-gc-runtime.min.js' });
    if (lost) events.webglcontextlost({ target: { isConnected: true } });
    return [...timers.values()].map(fn => fn.name || 'context');
}
const nullRef = 'RuntimeError: access to a null reference';
assert.deepEqual(pending(nullRef, false), ['sendReport']);
assert.deepEqual(pending(nullRef, true), ['context']);
assert.deepEqual(pending('Unrelated failure', true), ['sendReport', 'context']);
console.log('3 startup diagnostics checks passed');

// Изолируем таймер от сети и кадров, чтобы воспроизвести долгую загрузку мгновенно.
const loading = fs.readFileSync(path.join(__dirname, '../../main/web/loading.js'), 'utf8');
const timer = loading.slice(loading.indexOf('  var lastBytes'), loading.indexOf('  function render() {'));
function watch(bytes) {
    let tick, visible, now = 0;
    const calls = [];
    const env = {
        Date: { now: () => now }, setInterval: fn => { tick = fn; },
        window: { genomeiaStartupStalled: (...args) => calls.push(args) },
        document: { addEventListener: (_, fn) => { visible = fn; } },
        finished: false, stopped: false, localFile: false, startable: true,
        wasmTotal: 2, wasmLoaded: 2, assetsTotal: 10, sizes: { a: 10 }, assetLoaded: { a: bytes },
        T: {}, stop() { env.stopped = true; }
    };
    vm.runInNewContext(timer, env);
    tick();
    return { env, calls, step(t) { now = t; tick(); }, visible() { env.document.hidden = false; visible(); } };
}
const slow = watch(10);
slow.step(31000);
slow.step(89999);
assert.deepEqual(slow.calls, []);
slow.step(90001);
assert.deepEqual(slow.calls, [[12, true]]);
assert.equal(slow.env.stopped, false);
const network = watch(3);
network.step(30001);
assert.deepEqual(network.calls, [[5, false]]);
assert.equal(network.env.stopped, true);
const resume = watch(9);
resume.env.document.hidden = true;
resume.step(200000);
resume.visible();
resume.step(229999);
resume.env.assetLoaded.a = 10;
resume.step(230001);
resume.step(310000);
resume.env.finished = true;
resume.step(500000);
assert.deepEqual(resume.calls, []);
console.log('3 startup watchdog checks passed');

// На медленном ПК временное предупреждение должно уйти после первого кадра.
function recover(search) {
    let panel;
    const env = {
        window: { addEventListener() {} },
        document: {
            body: { appendChild(node) { panel = node; } },
            addEventListener() {},
            createElement: () => ({
                style: {}, appendChild(node) { this.lastChild = node; },
                getContext: () => ({ getExtension: () => null, getParameter: () => 'test' })
            })
        },
        location: { protocol: 'https:', search }, navigator: { userAgent: 'test' }
    };
    vm.runInNewContext(script, env);
    env.window.genomeiaStartupStalled(12, true);
    assert.match(panel.lastChild.textContent, /stage=page · bytes=12 · waiting for first frame/);
    assert.equal(panel.style.display, 'block');
    env.window.genomeiaStartupReady();
    return panel.style.display;
}
assert.equal(recover(''), 'none');
assert.equal(recover('?diag=1'), 'block');
console.log('2 startup recovery checks passed');

// Разбираем настоящий multipart и .bug без сети и реальных адресов.
async function checkStallUpload() {
    const requests = [], storage = new Map();
    function launch() {
        const events = {};
        const listen = (name, fn) => { events[name] = fn; };
        const env = {
            document: {
                addEventListener: listen, body: { appendChild() {} },
                createElement: () => ({
                    style: {}, appendChild(node) { this.lastChild = node; },
                    getContext: () => ({ getExtension: () => null, getParameter: () => 'test' })
                })
            },
            navigator: { userAgent: 'test-browser' },
            location: { protocol: 'https:', search: '', href: 'https://example.invalid/?secret=omit' },
            window: { __GENOMEIA_BUILD: { uploadUrl: '/test', commit: 'test' }, addEventListener: listen },
            localStorage: { setItem: (k,v) => storage.set(k,v), getItem: k => storage.get(k) },
            TextEncoder, Blob, FormData, setTimeout: () => 1,
            fetch: async (url, req) => { requests.push(req.body); return { status: 201 }; }
        };
        Object.assign(env.window, { fetch: env.fetch, FormData });
        vm.runInNewContext(script, env);
        events.load();
        return env;
    }
    const first = launch();
    first.document.hidden = true;
    first.window.genomeiaStartupStalled(0, false);
    first.document.hidden = false;
    first.window.genomeiaStartupStalled(123, true);
    first.window.genomeiaStartupStalled(123, true);
    assert.equal(requests.length, 1);
    const meta = JSON.parse(requests[0].get('meta'));
    assert.equal(meta.kind, 'report');
    assert.deepEqual(meta.startup, { code: 'startup-stalled', stage: 'loading-wasm', bytes: 123, waitingFor: 'first-frame' });
    const body = Buffer.from(await requests[0].get('bug').arrayBuffer());
    assert.equal(body.subarray(0,8).toString(), 'genombug');
    assert.ok(body.includes('description.txt') && body.includes('startup-stalled'));
    assert.ok(!body.includes('secret=omit') && !body.includes('crash.txt'));
    launch().window.genomeiaStartupStalled(123, true);
    assert.equal(requests.length, 1);
    storage.clear();
    const success = launch();
    success.window.genomeiaStartupReady();
    success.window.genomeiaStartupStalled(0, false);
    const offline = launch();
    offline.location.protocol = 'file:';
    offline.window.genomeiaStartupStalled(0, false);
    assert.equal(requests.length, 1);
    launch().window.genomeiaStartupStalled(42, false);
    assert.equal(JSON.parse(requests[1].get('meta')).startup.waitingFor, 'download');
    console.log('Startup report, deduplication and exclusions passed');
}
checkStallUpload().catch(error => { console.error(error); process.exitCode = 1; });
