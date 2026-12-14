// Node 24+, после :teavm:buildRelease. Компиляция и создание экземпляра без запуска игры.
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const vm = require('node:vm');
const dir = path.resolve(__dirname, '../../../build/dist/webapp');
const code = fs.readFileSync(path.join(dir, 'app.wasm'));
const html = fs.readFileSync(path.join(dir, 'index.html'), 'utf8');
assert.ok(html.includes('id="genomeia-boot"'), 'Missing static startup message');
const runtime = fs.readFileSync(path.join(dir, 'wasm-gc-runtime.min.js'), 'utf8');
const loader = html.match(/window\.genomeiaLoadWasm = function[\s\S]*?\n  };/)[0];

async function load(limit) {
    const requests = [];
    const wasm = Object.create(WebAssembly);
    wasm.Memory = function (options) {
        requests.push(options.maximum);
        if (options.maximum > limit) throw new RangeError('WebAssembly.Memory(): could not allocate memory');
        return new WebAssembly.Memory(options);
    };
    const env = { WebAssembly: wasm, Response, TextDecoder, TextEncoder, RangeError, console,
        fetch: async url => {
            assert.equal(url, 'app.wasm');
            return new Response(code, { headers: { 'Content-Type': 'application/wasm' } });
        }
    };
    env.window = env;
    vm.runInNewContext(runtime + '\n' + loader, env);
    if (!limit) {
        await assert.rejects(env.genomeiaLoadWasm('app.wasm'), RangeError);
    } else {
        const app = await env.genomeiaLoadWasm('app.wasm');
        assert.equal(typeof app.exports.main, 'function');
    }
    assert.deepEqual(requests, limit >= 32768 ? [32768] : [32768, 8192]);
}

(async () => {
    assert.ok(html.includes('await window.genomeiaLoadWasm("app.wasm")'));
    await load(32768);
    await load(8192);
    await load(0);
    console.log('TeaVM: normal startup, reduced memory limit and permanent refusal passed');
})().catch(error => { console.error(error); process.exitCode = 1; });
