const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const vm = require('node:vm');
const script = fs.readFileSync(path.join(__dirname, '../../main/web/menu-warmup.js'), 'utf8');

function setup(supported = true) {
    const state = { now: 0, complete: false, linked: true, programs: 0, shaders: 0, lost: false };
    const gl = {
        LINK_STATUS: 1, VERTEX_SHADER: 2, FRAGMENT_SHADER: 3,
        getExtension: name => supported && name === 'KHR_parallel_shader_compile' ? { COMPLETION_STATUS_KHR: 4 } : null,
        isContextLost: () => state.lost,
        createProgram() { state.programs++; return {}; },
        deleteProgram() { state.programs--; },
        createShader() { state.shaders++; return {}; },
        deleteShader() { state.shaders--; },
        shaderSource() {}, compileShader() {}, attachShader() {}, linkProgram() {},
        getProgramParameter(p, type) {
            if (type === 4) return state.complete;
            assert.equal(type, gl.LINK_STATUS);
            assert.ok(state.complete, 'LINK_STATUS before asynchronous completion');
            return state.linked;
        }
    };
    const window = {};
    vm.runInNewContext(script, {
        window, performance: { now: () => state.now },
        document: { getElementById: () => ({ getContext: () => gl }) }
    });
    const queue = window.genomeiaMenuWarmup;
    assert.equal(queue.available(), supported);
    return { state, queue };
}

assert.equal(setup(false).queue.start('v', 'f'), false);
for (const result of ['ready', 'failed', 'lost', 'timeout']) {
    const { state, queue } = setup();
    assert.equal(queue.poll(), 1);
    assert.equal(queue.start('v', 'f'), true);
    assert.equal(queue.start('v', 'f'), false);
    assert.equal(queue.poll(), 0);
    assert.equal(state.programs, 1);
    state.lost = result === 'lost';
    state.complete = result === 'ready' || result === 'failed';
    state.linked = result === 'ready';
    state.now = 61000;
    assert.equal(queue.poll(), result === 'ready' ? 1 : -1);
    assert.equal(state.programs, 0);
    assert.equal(state.shaders, 0);
}
console.log('Menu WebGL warmup checks passed');
