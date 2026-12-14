// После :teavm:buildRelease запустить node teavm/src/test/web/freetype.cjs.
// Проверяем поставляемый JS вместе с игровым шрифтом без браузера и сети.
const fs = require('node:fs');
const path = require('node:path');
const vm = require('node:vm');
const assert = require('node:assert/strict');
const dir = process.argv[2] || path.resolve(__dirname, '../../../build/dist/webapp');
const env = { console, window: {}, document: { currentScript: null } };
vm.runInNewContext(fs.readFileSync(path.join(dir, 'scripts/freetype.js'), 'utf8'), env);
const ft = env.Module;
const font = fs.readFileSync(path.join(dir, 'assets/fonts/GenomeiaSans.ttf'));
const library = ft._c_FreeType_initFreeTypeJni();
const start = ft._malloc(font.length);
ft.HEAP8.set(font, start);
const face = ft._c_Library_newMemoryFace(library, start, font.length, 0);
assert.ok(face);
const chars = Array.from({ length: 95 }, (_, i) => String.fromCharCode(32 + i))
    .concat(Array.from({ length: 64 }, (_, i) => String.fromCharCode(1040 + i)), [...'Ёё‘’“”…−–—•←→↑↓≈≤≥·']);
let checked = 0;
for (const size of [240, 15, 32, 48, 64, 80, 96, 120, 128, 144, 168, 192, 210, 224, 256, 280, 320, 384]) {
    assert.ok(ft._c_Face_setPixelSizes(face, 0, size));
    for (const ch of ['№', ...chars]) {
        assert.ok(ft._c_Face_loadChar(face, ch.charCodeAt(0), 0));
        const glyph = ft._c_GlyphSlot_getGlyph(ft._c_Face_getGlyph(face));
        const rendered = ft._c_Glyph_toBitmap(glyph, 0);
        assert.ok(rendered);
        const bitmap = ft._c_Glyph_getBitmap(rendered);
        const offset = ft._c_Bitmap_getBufferAddress(bitmap);
        const length = ft._c_Bitmap_getBufferSize(bitmap);
        const label = ch + ' @ ' + size;
        assert.equal(length, Math.abs(ft._c_Bitmap_getPitch(bitmap)) * ft._c_Bitmap_getRows(bitmap), label);
        assert.equal(ft.HEAP8.subarray(offset, offset + length).length, length, label);
        if (ch === '№') assert.ok(length > 0);
        ft._c_Glyph_done(rendered);
        checked++;
    }
}
ft._c_Face_doneFace(face);
ft._free(start);
ft._c_Library_doneFreeType(library);
console.log(checked, 'FreeType bitmap checks passed');
