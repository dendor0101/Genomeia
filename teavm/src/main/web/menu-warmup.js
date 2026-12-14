// Один запрос компоновки за раз. LINK_STATUS и журнал компилятора синхронные,
// поэтому до COMPLETION_STATUS_KHR не запрашиваем ни то, ни другое.
window.genomeiaMenuWarmup = (function () {
  'use strict';
  var gl, ext, program, started;

  function available() {
    var canvas = document.getElementById('canvas');
    gl = canvas && canvas.getContext('webgl2');
    ext = gl && gl.getExtension('KHR_parallel_shader_compile');
    return !!ext;
  }

  function attach(type, src) {
    var shader = gl.createShader(type);
    if (!shader) return false;
    try {
      gl.shaderSource(shader, src);
      gl.compileShader(shader);
      gl.attachShader(program, shader);
      return true;
    } finally {
      // Прикреплённый шейдер останется жив до удаления программы.
      gl.deleteShader(shader);
    }
  }

  function release(status) {
    if (program) gl.deleteProgram(program);
    program = null;
    return status;
  }

  function start(vs, fs) {
    if (!ext || program || gl.isContextLost()) return false;
    try {
      program = gl.createProgram();
      if (program && attach(gl.VERTEX_SHADER, vs) && attach(gl.FRAGMENT_SHADER, fs)) {
        gl.linkProgram(program);
        started = performance.now();
        return true;
      }
    } catch (e) { console.warn('Menu shader', e); }
    release(-1);
    return false;
  }

  function poll() {
    if (!program) return 1;
    try {
      if (gl.isContextLost()) return release(-1);
      if (!gl.getProgramParameter(program, ext.COMPLETION_STATUS_KHR)) {
        return performance.now() - started > 60000 ? release(-1) : 0;
      }
      return release(gl.getProgramParameter(program, gl.LINK_STATUS) ? 1 : -1);
    } catch (e) {
      console.warn('Menu shader', e);
      return release(-1);
    }
  }
  return { available: available, start: start, poll: poll };
})();
