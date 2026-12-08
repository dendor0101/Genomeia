package io.github.some_example_name.teavm;

import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * ВЕБ НА iPhone: app.wasm без br_on_cast / br_on_cast_fail.
 *
 * ЗАЧЕМ. Safari (iOS 18.7, проверено 08.12 на iPhone XR) WebAssembly GC знает, но команд
 * br_on_cast и br_on_cast_fail (0xFB 24/25) — нет: модуль целиком не проходит разбор
 * («WebAssembly.Module doesn't parse … invalid extended GC op 24»), и игра — чёрный экран ещё до
 * загрузки. Такую же ошибку у программы на TeaVM видели и другие (форум Apple, тема 793852, без
 * ответа). TeaVM 0.14 ставит br_on_cast в каждый catch по типу исключения и в проверку приведения
 * типов (WasmGCGenerationVisitor), выключить это настройкой нельзя.
 *
 * ЧТО ДЕЛАЕТ. После сборки переписывает тела функций: каждая br_on_cast заменяется равнозначной
 * связкой из команд, которые Safari знает (ref.test, ref.cast, if, br, ref.as_non_null):
 * <pre>
 *   br_on_cast L t1 t2   →  local.tee $tmp; ref.test t2; if; local.get $tmp; ref.cast t2; br L+1; end;
 *                           local.get $tmp; [ref.as_non_null]
 *   br_on_cast_fail L …  →  local.tee $tmp; ref.test t2; i32.eqz; if; local.get $tmp; [ref.as_non_null];
 *                           br L+1; end; local.get $tmp; ref.cast t2
 * </pre>
 * $tmp — новая локальная переменная типа (ref null t1), по одной на каждый t1 в функции.
 * ref.as_non_null там, где спецификация делает тип остатка ненулевым: t1 ненулевой или t2 с null
 * (null тогда уже ушёл по переходу). Смысл программы тот же, побитовость мира не затронута
 * (проверка — повтор .bug с ПК в Chrome, docs/web.md). Цена — лишняя проверка типа в catch и в
 * проверяемом приведении: это не горячий путь физики.
 *
 * Команды находит проход по командам каждой функции, а не поиск байтов: пара 0xFB 0x18 бывает и
 * внутри чисел. Проход не понял функцию — сборка падает, а не выпускает модуль наполовину.
 */
final class BrOnCastLowering {
    private BrOnCastLowering() {
    }

    /** Итог правки для лога сборки. */
    static final class Result {
        final byte[] wasm;
        final int replaced;
        final int deadRemoved;
        final int functions;

        Result(byte[] wasm, int replaced, int deadRemoved, int functions) {
            this.wasm = wasm;
            this.replaced = replaced;
            this.deadRemoved = deadRemoved;
            this.functions = functions;
        }
    }

    private static final int SECTION_TYPE = 1;
    private static final int SECTION_FUNCTION = 3;
    private static final int SECTION_CODE = 10;

    static Result lower(byte[] wasm) {
        if (wasm.length < 8 || wasm[0] != 0 || wasm[1] != 'a' || wasm[2] != 's' || wasm[3] != 'm') {
            throw new IllegalStateException("BrOnCastLowering: не wasm");
        }
        int[] typeParams = null;
        int[] funcTypes = null;
        int codeStart = -1;
        int codeEnd = -1;
        int codeHeader = -1;
        int p = 8;
        while (p < wasm.length) {
            int id = wasm[p] & 0xFF;
            int header = p;
            int[] size = leb(wasm, p + 1);
            int start = size[1];
            int end = start + size[0];
            // Импорт функций нумерацию тел не сдвигает: тела идут строго по секции функций.
            if (id == SECTION_TYPE) typeParams = parseTypes(wasm, start);
            else if (id == SECTION_FUNCTION) funcTypes = parseFunctions(wasm, start);
            else if (id == SECTION_CODE) {
                codeHeader = header;
                codeStart = start;
                codeEnd = end;
            }
            p = end;
        }
        if (typeParams == null || funcTypes == null || codeStart < 0) {
            throw new IllegalStateException("BrOnCastLowering: нет секции типов, функций или кода");
        }

        ByteArrayOutputStream code = new ByteArrayOutputStream(codeEnd - codeStart + 1024);
        int[] count = leb(wasm, codeStart);
        if (count[0] != funcTypes.length) {
            throw new IllegalStateException("BrOnCastLowering: функций " + funcTypes.length + ", тел " + count[0]);
        }
        writeLeb(code, count[0]);
        int replaced = 0;
        int deadRemoved = 0;
        int touched = 0;
        p = count[1];
        for (int f = 0; f < count[0]; f++) {
            int[] bodySize = leb(wasm, p);
            int bodyStart = bodySize[1];
            int bodyEnd = bodyStart + bodySize[0];
            int[] sitesInFunction = {0, 0};
            byte[] body = lowerFunction(wasm, bodyStart, bodyEnd, typeParams[funcTypes[f]], f, sitesInFunction);
            if (body == null) {
                writeLeb(code, bodySize[0]);
                code.write(wasm, bodyStart, bodySize[0]);
            } else {
                touched++;
                replaced += sitesInFunction[0];
                deadRemoved += sitesInFunction[1];
                writeLeb(code, body.length);
                code.write(body, 0, body.length);
            }
            p = bodyEnd;
        }

        ByteArrayOutputStream out = new ByteArrayOutputStream(wasm.length + 1024);
        out.write(wasm, 0, codeHeader);
        out.write(SECTION_CODE);
        writeLeb(out, code.size());
        out.write(code.toByteArray(), 0, code.size());
        out.write(wasm, codeEnd, wasm.length - codeEnd);
        return new Result(out.toByteArray(), replaced, deadRemoved, touched);
    }

    /** Тело функции с заменой или null, если менять нечего; в [replaced][0] — число замен. */
    private static byte[] lowerFunction(byte[] wasm, int bodyStart, int bodyEnd, int params, int index, int[] replaced) {
        int[] groups = leb(wasm, bodyStart);
        int p = groups[1];
        int locals = 0;
        for (int g = 0; g < groups[0]; g++) {
            int[] n = leb(wasm, p);
            locals += n[0];
            p = skipValType(wasm, n[1]);
        }
        int localsEnd = p;
        int exprStart = p;

        List<int[]> edits = scan(wasm, exprStart, bodyEnd, index);
        if (edits.isEmpty()) return null;

        // По локальной на каждый тип источника: ключ — байты кучи-типа t1.
        Map<String, Integer> tempOf = new LinkedHashMap<>();
        List<byte[]> tempTypes = new ArrayList<>();
        ByteArrayOutputStream expr = new ByteArrayOutputStream(bodyEnd - exprStart + edits.size() * 16);
        int copied = exprStart;
        int casts = 0;
        int dead = 0;
        for (int[] edit : edits) {
            int site = edit[0];
            expr.write(wasm, copied, site - copied);
            if (edit[2] == EDIT_DEAD) {
                copied = edit[1];
                dead++;
                continue;
            }
            casts++;
            int op = wasm[site + 1] & 0xFF;
            int flags = wasm[site + 2] & 0xFF;
            int[] depth = leb(wasm, site + 3);
            int h1 = depth[1];
            int h2 = skipLeb(wasm, h1);
            int after = skipLeb(wasm, h2);
            byte[] t1 = slice(wasm, h1, h2);
            byte[] t2 = slice(wasm, h2, after);
            String key = hex(t1);
            Integer tmp = tempOf.get(key);
            if (tmp == null) {
                tmp = params + locals + tempTypes.size();
                tempOf.put(key, tmp);
                tempTypes.add(t1);
            }
            boolean sourceNullable = (flags & 1) != 0;
            boolean targetNullable = (flags & 2) != 0;
            boolean restNonNull = !sourceNullable || targetNullable;
            int test = targetNullable ? 21 : 20;
            int cast = targetNullable ? 23 : 22;

            expr.write(0x22); writeLeb(expr, tmp);                       // local.tee $tmp
            expr.write(0xFB); writeLeb(expr, test); expr.write(t2, 0, t2.length); // ref.test t2
            if (op == 25) expr.write(0x45);                              // i32.eqz
            expr.write(0x04); expr.write(0x40);                          // if (пустой тип)
            expr.write(0x20); writeLeb(expr, tmp);                       //   local.get $tmp
            if (op == 24) {
                expr.write(0xFB); writeLeb(expr, cast); expr.write(t2, 0, t2.length); // ref.cast t2
            } else if (restNonNull) {
                expr.write(0xD4);                                        //   ref.as_non_null
            }
            expr.write(0x0C); writeLeb(expr, depth[0] + 1);              //   br L+1
            expr.write(0x0B);                                            // end
            expr.write(0x20); writeLeb(expr, tmp);                       // local.get $tmp
            if (op == 24) {
                if (restNonNull) expr.write(0xD4);                       // ref.as_non_null
            } else {
                expr.write(0xFB); writeLeb(expr, cast); expr.write(t2, 0, t2.length); // ref.cast t2
            }
            copied = after;
        }
        expr.write(wasm, copied, bodyEnd - copied);

        ByteArrayOutputStream body = new ByteArrayOutputStream(expr.size() + 64);
        writeLeb(body, groups[0] + tempTypes.size());
        body.write(wasm, groups[1], localsEnd - groups[1]);
        for (byte[] t1 : tempTypes) {
            writeLeb(body, 1);
            body.write(0x63);                                            // (ref null t1)
            body.write(t1, 0, t1.length);
        }
        body.write(expr.toByteArray(), 0, expr.size());
        replaced[0] = casts;
        replaced[1] = dead;
        return body.toByteArray();
    }

    private static final int EDIT_CAST = 1;
    private static final int EDIT_DEAD = 2;

    /** Команды, после которых до конца блока код недостижим. */
    private static boolean endsFlow(int op) {
        switch (op) {
            case 0x00: case 0x08: case 0x09: case 0x0A: case 0x0C: case 0x0E: case 0x0F:
            case 0x12: case 0x13: case 0x15:
                return true;
            default:
                return false;
        }
    }

    /**
     * Правки тела: br_on_cast на замену и недостижимый код на удаление, по порядку адресов
     * ({начало, конец, вид}).
     *
     * ЗАЧЕМ УДАЛЯТЬ НЕДОСТИЖИМОЕ. Safari (iOS 18.7) разбирает код после unreachable/br/return по
     * упрощённым правилам и у call_ref (0x14) не пропускает номер типа — разбор съезжает, и байт
     * числа читается как команда: «can't get inline type for If in unreachable context» (08.12,
     * функция с call_ref после unreachable, который TeaVM ставит за вызовом, не возвращающим
     * управление). Недостижимый код не выполняется никогда, а стек там «любой», поэтому вырезать
     * его до конца блока (end / else / catch / catch_all / delegate того же уровня) — законно.
     */
    private static List<int[]> scan(byte[] w, int p, int bodyEnd, int index) {
        List<Integer> sites = new ArrayList<>();
        List<int[]> edits = new ArrayList<>();
        int depth = 0;
        int deadStart = -1;
        int deadLevel = -1;
        while (p < bodyEnd) {
            int at = p;
            int op = w[at] & 0xFF;
            if (deadStart >= 0 && depth == deadLevel
                    && (op == 0x0B || op == 0x05 || op == 0x07 || op == 0x19 || op == 0x18)) {
                if (at > deadStart) edits.add(new int[] {deadStart, at, EDIT_DEAD});
                deadStart = -1;
            }
            sites.clear();
            int[] state = {depth};
            p = step(w, p, bodyEnd, index, state, sites);
            depth = state[0];
            if (depth < 0) return edits;
            if (deadStart < 0) {
                for (int site : sites) edits.add(new int[] {site, -1, EDIT_CAST});
                if (endsFlow(op)) {
                    deadStart = p;
                    deadLevel = depth;
                }
            }
        }
        throw broken(index, p, "тело кончилось без end");
    }

    /**
     * Одна команда: адрес следующей; глубина блоков — в state[0] (-1 — конец функции); начало
     * br_on_cast/br_on_cast_fail — в sites. Проход по командам, а не поиск байтов: пара 0xFB 0x18
     * бывает и внутри чисел. Разборщик самого TeaVM (CodeParser) не годится — он не знает throw
     * (0x08), который TeaVM же и ставит. Незнакомая команда или выражение, которое кончилось не там,
     * где тело функции, — ошибка сборки.
     */
    private static int step(byte[] w, int p, int bodyEnd, int index, int[] state, List<Integer> sites) {
        int depth = state[0];
        {
            int at = p;
            int op = w[p++] & 0xFF;
            switch (op) {
                case 0x00: case 0x01: case 0x05: case 0x0A: case 0x0F: case 0x19: case 0x1A: case 0x1B:
                case 0xD1: case 0xD3: case 0xD4:
                    break;
                case 0x0B:
                    if (--depth < 0) {
                        if (p != bodyEnd) throw broken(index, at, "конец функции раньше конца тела");
                    }
                    break;
                case 0x02: case 0x03: case 0x04: case 0x06:
                    p = skipBlockType(w, p);
                    depth++;
                    break;
                case 0x1F: {                                  // try_table
                    p = skipBlockType(w, p);
                    int[] n = leb(w, p);
                    p = n[1];
                    for (int i = 0; i < n[0]; i++) {
                        int kind = w[p++] & 0xFF;
                        if (kind == 0x00 || kind == 0x01) p = skipLeb(w, p);
                        p = skipLeb(w, p);
                    }
                    depth++;
                    break;
                }
                case 0x18:                                    // delegate: закрывает try вместо end
                    p = skipLeb(w, p);
                    depth--;
                    break;
                case 0x07: case 0x08: case 0x09: case 0x0C: case 0x0D:
                case 0x10: case 0x12: case 0x14: case 0x15:
                case 0x20: case 0x21: case 0x22: case 0x23: case 0x24: case 0x25: case 0x26:
                case 0x3F: case 0x40: case 0xD2: case 0xD5: case 0xD6:
                case 0x41: case 0x42:
                    p = skipLeb(w, p);
                    break;
                case 0x11: case 0x13:
                    p = skipLeb(w, skipLeb(w, p));
                    break;
                case 0x0E: {                                  // br_table
                    int[] n = leb(w, p);
                    p = n[1];
                    for (int i = 0; i <= n[0]; i++) p = skipLeb(w, p);
                    break;
                }
                case 0x1C: {                                  // select t*
                    int[] n = leb(w, p);
                    p = n[1];
                    for (int i = 0; i < n[0]; i++) p = skipValType(w, p);
                    break;
                }
                case 0x43:
                    p += 4;
                    break;
                case 0x44:
                    p += 8;
                    break;
                case 0xD0:
                    p = skipLeb(w, p);                        // куча-тип: один байт или s33
                    break;
                case 0xFB:
                    p = skipGc(w, p, at, sites, index);
                    break;
                case 0xFC:
                    p = skipMisc(w, p, at, index);
                    break;
                default:
                    if (op >= 0x28 && op <= 0x3E) {           // загрузки и записи памяти: memarg
                        p = skipLeb(w, skipLeb(w, p));
                    } else if (op >= 0x45 && op <= 0xC4) {    // числовые без операндов
                        // ничего
                    } else {
                        throw broken(index, at, "незнакомая команда 0x" + Integer.toHexString(op));
                    }
            }
        }
        state[0] = depth;
        return p;
    }

    private static int skipGc(byte[] w, int p, int at, List<Integer> sites, int index) {
        int[] sub = leb(w, p);
        p = sub[1];
        switch (sub[0]) {
            case 0: case 1: case 6: case 7: case 11: case 12: case 13: case 14: case 16:
                return skipLeb(w, p);                         // тип
            case 2: case 3: case 4: case 5: case 8: case 9: case 10: case 17: case 18: case 19:
                return skipLeb(w, skipLeb(w, p));             // тип + поле / второй индекс
            case 15: case 26: case 27: case 28: case 29: case 30:
                return p;
            case 20: case 21: case 22: case 23:
                return skipLeb(w, p);                         // куча-тип
            case 24: case 25:
                if (p != at + 2) throw broken(index, at, "br_on_cast с длинным номером команды");
                sites.add(at);
                return skipLeb(w, skipLeb(w, skipLeb(w, p + 1)));   // флаги, метка, t1, t2
            default:
                throw broken(index, at, "незнакомая команда GC " + sub[0]);
        }
    }

    private static int skipMisc(byte[] w, int p, int at, int index) {
        int[] sub = leb(w, p);
        p = sub[1];
        switch (sub[0]) {
            case 0: case 1: case 2: case 3: case 4: case 5: case 6: case 7:
                return p;
            case 9: case 11: case 13: case 15: case 16: case 17:
                return skipLeb(w, p);
            case 8: case 10: case 12: case 14:
                return skipLeb(w, skipLeb(w, p));
            default:
                throw broken(index, at, "незнакомая команда 0xFC " + sub[0]);
        }
    }

    /** Тип блока: пусто (0x40), тип значения (с кучей-типом у ref) или номер типа (s33). */
    private static int skipBlockType(byte[] w, int p) {
        int b = w[p] & 0xFF;
        if (b == 0x63 || b == 0x64) return skipLeb(w, p + 1);
        return skipLeb(w, p);
    }

    private static IllegalStateException broken(int index, int at, String what) {
        return new IllegalStateException("BrOnCastLowering: функция " + index + ", адрес " + at + ": " + what);
    }

    /** Число параметров каждого типа (для не-функций — 0). Нумерация как в модуле: подтип = тип. */
    private static int[] parseTypes(byte[] w, int p) {
        int[] n = leb(w, p);
        p = n[1];
        List<Integer> params = new ArrayList<>();
        for (int i = 0; i < n[0]; i++) {
            if ((w[p] & 0xFF) == 0x4E) {
                int[] group = leb(w, p + 1);
                p = group[1];
                for (int j = 0; j < group[0]; j++) p = parseSubType(w, p, params);
            } else {
                p = parseSubType(w, p, params);
            }
        }
        int[] result = new int[params.size()];
        for (int i = 0; i < result.length; i++) result[i] = params.get(i);
        return result;
    }

    private static int parseSubType(byte[] w, int p, List<Integer> params) {
        int b = w[p] & 0xFF;
        if (b == 0x50 || b == 0x4F) {
            int[] supers = leb(w, p + 1);
            p = supers[1];
            for (int i = 0; i < supers[0]; i++) p = skipLeb(w, p);
        }
        int kind = w[p++] & 0xFF;
        if (kind == 0x60) {
            int[] in = leb(w, p);
            p = in[1];
            for (int i = 0; i < in[0]; i++) p = skipValType(w, p);
            int[] out = leb(w, p);
            p = out[1];
            for (int i = 0; i < out[0]; i++) p = skipValType(w, p);
            params.add(in[0]);
        } else if (kind == 0x5F) {
            int[] fields = leb(w, p);
            p = fields[1];
            for (int i = 0; i < fields[0]; i++) p = skipValType(w, p) + 1;
            params.add(0);
        } else if (kind == 0x5E) {
            p = skipValType(w, p) + 1;
            params.add(0);
        } else {
            throw new IllegalStateException("BrOnCastLowering: неизвестный вид типа 0x" + Integer.toHexString(kind));
        }
        return p;
    }

    private static int[] parseFunctions(byte[] w, int p) {
        int[] n = leb(w, p);
        p = n[1];
        int[] types = new int[n[0]];
        for (int i = 0; i < n[0]; i++) {
            int[] t = leb(w, p);
            types[i] = t[0];
            p = t[1];
        }
        return types;
    }

    /** Тип значения или хранения: (ref t)/(ref null t) — с кучей-типом, остальные — один байт. */
    private static int skipValType(byte[] w, int p) {
        int b = w[p] & 0xFF;
        if (b == 0x63 || b == 0x64) return skipLeb(w, p + 1);
        return p + 1;
    }

    /** [значение, адрес после] беззнакового LEB128. */
    private static int[] leb(byte[] w, int p) {
        int result = 0;
        int shift = 0;
        while (true) {
            int b = w[p++] & 0xFF;
            result |= (b & 0x7F) << shift;
            shift += 7;
            if ((b & 0x80) == 0) return new int[] {result, p};
        }
    }

    private static int skipLeb(byte[] w, int p) {
        while ((w[p++] & 0x80) != 0) {
            // до байта без старшего бита
        }
        return p;
    }

    private static void writeLeb(ByteArrayOutputStream out, int value) {
        do {
            int b = value & 0x7F;
            value >>>= 7;
            if (value != 0) b |= 0x80;
            out.write(b);
        } while (value != 0);
    }

    private static byte[] slice(byte[] w, int from, int to) {
        byte[] r = new byte[to - from];
        System.arraycopy(w, from, r, 0, r.length);
        return r;
    }

    private static String hex(byte[] bytes) {
        StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) sb.append(String.format("%02x", b & 0xFF));
        return sb.toString();
    }
}
