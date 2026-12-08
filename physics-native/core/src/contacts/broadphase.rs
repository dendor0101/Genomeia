//! Широкая фаза касаний — `updateCandidates` и соседи из `BoundaryContacts.kt`: перекладка уехавших вершин по
//! подвижной сетке, неподвижная сетка, поиск пар 3x3 по следу DDA, слияние в канонический порядок
//! (меньший номер, потом больший). Поиск пар по воркерам — parallel_broadphase.rs; перекладка, отбор уцелевших и
//! слияние пока в одном потоке (в Kotlin — ParallelReinsert, ParallelPairs; биты те же).

use super::helpers::PairKeyBuffer;
use super::parallel_broadphase::{PARALLEL_QUERY_MIN, STAMP_RENEW_AT};
use crate::solver::blocks::{SCOPE_ALL, SCOPE_WORLD};
use super::parallel_prepare::PARALLEL_PAIRS_MIN;
use super::{BoundaryContacts, ContactCtx};
use crate::jmath::sqrtf;

impl BoundaryContacts {
    /// `renewQueryMarks` (Kotlin 3bcfb151; нашла сессия rust-port 01.12.2026). Номер прохода поиска пар (`stamp` у мира и
    /// копий островов, у воркеров — в ParallelCandidates) растёт на каждую вершину запроса и на большом мире проходит круг
    /// i32 за часы игры; тогда он совпадает со старой пометкой соседа, и пара пропадает (в параллельном поиске — ещё и
    /// по-разному от прогона к прогону: воркеры разбирают куски как успеют). Раз в тик, в главном потоке до островов (копии
    /// островов делят с миром массив пометок), номер за половиной i32 обнуляется вместе с пометками: за один тик к нему не
    /// прибавится и SUBSTEPS × n. На пары это не влияет — биты те же.
    pub fn renew_query_marks(&mut self) {
        if self.stamp > STAMP_RENEW_AT {
            self.mark.fill(0);
            self.stamp = 0;
        }
        if let Some(p) = self.parallel_candidates.as_mut() {
            p.renew_marks();
        }
    }

    /// Для сверки переполнения (RustQueryStampRenewTest): пометки и номер прохода мира и воркеров.
    pub fn dbg_set_query_stamp(&mut self, mark: i32, stamp: i32) {
        self.mark.fill(mark);
        self.stamp = stamp;
        if let Some(p) = self.parallel_candidates.as_mut() {
            p.dbg_set_stamps(mark, stamp);
        }
    }

    /// Для сверки переполнения: [k] = 0 — мир, 1.. — воркеры параллельного поиска; (номер, наибольшая пометка).
    pub fn dbg_query_stamp(&self, k: usize) -> Option<(i32, i32)> {
        if k == 0 {
            return Some((self.stamp, self.mark.iter().copied().max().unwrap_or(0)));
        }
        let p = self.parallel_candidates.as_ref()?;
        if k - 1 < p.worker_count() {
            Some(p.dbg_stamp(k - 1))
        } else {
            None
        }
    }

    #[inline]
    pub(crate) fn pack_key(lo: i32, hi: i32, near: bool) -> i64 {
        ((((lo as i64) << 32) | hi as i64) << 1) | if near { 1 } else { 0 }
    }

    /// Порог перекладки: дальше половины запаса от привязки.
    #[inline]
    fn moved_limit2(&self) -> f32 {
        let lim = 0.5f32 * self.bp_margin;
        lim * lim
    }

    /// `writeMoved`: уехавшие из movers[from, to) в moved начиная с [at]; возвращает конец.
    pub(crate) fn write_moved(&mut self, from: usize, to: usize, at: usize, px: &[f32], py: &[f32]) -> usize {
        let lim2 = self.moved_limit2();
        let mut o = at;
        for a in from..to {
            let v = self.movers[a] as usize;
            let dx = px[v] - self.bp_x[v];
            let dy = py[v] - self.bp_y[v];
            if dx * dx + dy * dy > lim2 {
                self.moved[o] = v as i32;
                o += 1;
            }
        }
        o
    }

    /// `shardOf`: часть подвижной сетки для ячейки [cell].
    #[inline]
    pub(crate) fn shard_of(&self, cell: i64) -> usize {
        let n = self.shards.len();
        if n == 1 {
            0
        } else {
            (((cell.wrapping_mul(super::helpers::GOLDEN) as u64) >> 33) as usize) % n
        }
    }

    /// `reshard`: разложить записи по [count] частям; набор записей и привязки прежние.
    pub(crate) fn reshard(&mut self, count: usize) {
        let mut vs: Vec<i32> = Vec::new();
        let mut ks: Vec<i64> = Vec::new();
        for g in &self.shards {
            g.live_entries(&mut vs, &mut ks);
        }
        self.shards = (0..count).map(|_| super::helpers::AnchoredContactGrid::new(self.n)).collect();
        for k in 0..vs.len() {
            let s = self.shard_of(ks[k]);
            self.shards[s].insert(vs[k], ks[k]);
        }
    }

    /// `countMoved`: сколько вершин movers[from, to) уехало от привязки дальше половины запаса.
    pub(crate) fn count_moved(&self, from: usize, to: usize, px: &[f32], py: &[f32]) -> usize {
        let lim2 = self.moved_limit2();
        let mut c = 0usize;
        for a in from..to {
            let v = self.movers[a] as usize;
            let dx = px[v] - self.bp_x[v];
            let dy = py[v] - self.bp_y[v];
            if dx * dx + dy * dy > lim2 {
                c += 1;
            }
        }
        c
    }

    /// `countKept`: сколько пар pair[from, to) уцелеет (ни одна вершина не перекладывается).
    pub(crate) fn count_kept(&self, from: usize, to: usize) -> usize {
        let mut c = 0usize;
        for p in from..to {
            if self.moved_mark[self.pair_a[p] as usize] != self.moved_stamp && self.moved_mark[self.pair_b[p] as usize] != self.moved_stamp {
                c += 1;
            }
        }
        c
    }

    /// `writeKept`: уцелевшие пары из pair[from, to) в kept_keys начиная с [at].
    pub(crate) fn write_kept(&mut self, from: usize, to: usize, at: usize) -> usize {
        let mut o = at;
        for p in from..to {
            let i = self.pair_a[p];
            let j = self.pair_b[p];
            if self.moved_mark[i as usize] == self.moved_stamp || self.moved_mark[j as usize] == self.moved_stamp {
                continue;
            }
            self.kept_keys[o] = Self::pack_key(i, j, true);
            self.kept_slot[o] = self.near_rest_slot[p];
            o += 1;
        }
        o
    }

    /// `ensureNearCapacity`: список ближних — сам список пар.
    pub(crate) fn ensure_near_capacity(&mut self) {
        self.near_n = self.pair_n;
        if self.near_rest_slot.len() < self.pair_n {
            let cap = self.pair_n * 2;
            self.near_rest_slot.resize(cap, 0);
        }
    }

    /// `anchorVertex`: новая привязка перекладываемой вершины — пометка, место, длина пути подшага.
    #[inline]
    pub(crate) fn anchor_vertex(&mut self, v: usize, px: &[f32], py: &[f32], qx: &[f32], qy: &[f32]) {
        self.moved_mark[v] = self.moved_stamp;
        self.bp_x[v] = px[v];
        self.bp_y[v] = py[v];
        let sx = px[v] - qx[v];
        let sy = py[v] - qy[v];
        self.bp_sweep[v] = sqrtf(sx * sx + sy * sy);
    }

    /// `reach`: может ли пара коснуться, пока обе вершины у своих привязок.
    #[inline]
    fn reach(&self, v: usize, j: usize, jx: f32, jy: f32, j_sweep: f32) -> bool {
        let lim = self.contact_radius[v] + self.contact_radius[j] + self.bp_margin + self.bp_sweep[v] + j_sweep;
        let dx = self.bp_x[v] - jx;
        let dy = self.bp_y[v] - jy;
        dx * dx + dy * dy <= lim * lim
    }

    /// `queryVertex`: пары одной перекладываемой вершины [v] в [out] — перебор 3x3 её следа в обеих сетках. Пометка
    /// [mark]/[stamp] и буферы DDA — вызывающего: у каждого воркера свои. Сетки и привязки здесь только читаются.
    #[allow(clippy::too_many_arguments)]
    pub(crate) fn query_vertex_into(
        &self,
        v: usize,
        px: &[f32],
        py: &[f32],
        qx: &[f32],
        qy: &[f32],
        mark: &mut [i32],
        stamp: i32,
        dda_x: &mut [i32],
        dda_y: &mut [i32],
        out: &mut PairKeyBuffer,
        group: &[i32],
    ) {
        mark[v] = stamp;
        let segment = out.new_n;
        let c = Self::dda_into(self.cell_size, qx[v], qy[v], px[v], py[v], dda_x, dda_y);
        let vi = v as i32;
        for k in 0..c {
            let cx = dda_x[k];
            let cy = dda_y[k];
            for ox in -1..=1 {
                for oy in -1..=1 {
                    let cell = Self::key(cx.wrapping_add(ox), cy.wrapping_add(oy));
                    let g = &self.shards[self.shard_of(cell)];
                    let mut e = g.first(cell);
                    while e >= 0 {
                        let j = g.ids()[e as usize];
                        e = g.next()[e as usize];
                        let ju = j as usize;
                        if mark[ju] == stamp {
                            continue;
                        }
                        mark[ju] = stamp;
                        // Пара двух перекладываемых берётся один раз — со стороны меньшего.
                        if self.moved_mark[ju] == self.moved_stamp && j < vi {
                            continue;
                        }
                        if self.bonded(vi, j, group) {
                            continue;
                        }
                        if !self.reach(v, ju, self.bp_x[ju], self.bp_y[ju], self.bp_sweep[ju]) {
                            continue;
                        }
                        if j > vi {
                            out.add_new(Self::pack_key(vi, j, true));
                        } else {
                            out.add_low(Self::pack_key(j, vi, true));
                        }
                    }
                    e = if self.static_count > 0 { self.static_grid.first(cell) } else { -1 };
                    while e >= 0 {
                        let j = self.static_grid.ids()[e as usize];
                        e = self.static_grid.next()[e as usize];
                        let ju = j as usize;
                        if mark[ju] == stamp {
                            continue;
                        }
                        mark[ju] = stamp;
                        if self.bonded(vi, j, group) {
                            continue;
                        }
                        // Неподвижная вершина не сдвигается: её место и есть привязка.
                        if !self.reach(v, ju, px[ju], py[ju], 0.0) {
                            continue;
                        }
                        if j > vi {
                            out.add_new(Self::pack_key(vi, j, true));
                        } else {
                            out.add_low(Self::pack_key(j, vi, true));
                        }
                    }
                }
            }
        }
        // Пары этой вершины с большими номерами — по возрастанию партнёра (вставками).
        let nk = &mut out.new_keys;
        for x in segment + 1..out.new_n {
            let k = nk[x];
            let mut y = x as isize - 1;
            while y >= segment as isize && nk[y as usize] > k {
                nk[y as usize + 1] = nk[y as usize];
                y -= 1;
            }
            nk[(y + 1) as usize] = k;
        }
    }

    /// `inScope`: вершина [v] — текущей области (без островов — всегда).
    #[inline]
    pub(crate) fn in_scope(&self, v: usize, vertex_scope: &[i32]) -> bool {
        if !self.vertex_scope_on || self.scope == SCOPE_ALL {
            return true;
        }
        let vs = if v < vertex_scope.len() { vertex_scope[v] } else { SCOPE_WORLD };
        vs == self.scope
    }

    /// `setScope`: область [sc] для широкой фазы — она пересоберётся с нуля.
    pub fn set_scope(&mut self, sc: i32) {
        self.scope = sc;
        self.bp_valid = false;
        self.static_valid = false;
    }

    /// `rebuildStaticGrid`: вершины контура с нулевой обратной массой — в неподвижную сетку.
    fn rebuild_static_grid(&mut self, px: &[f32], py: &[f32], qx: &[f32], qy: &[f32], inv_mass: &[f32], ctx: &ContactCtx) {
        self.static_count = 0;
        for a in 0..self.vert_count {
            let v = self.verts[a] as usize;
            if inv_mass[v] <= 0.0 && self.in_scope(v, ctx.vertex_scope) {
                self.static_count += 1;
            }
        }
        self.static_grid.clear();
        if self.static_count > 0 {
            self.static_grid.grow_feet(self.n);
        }
        // Без неподвижных вершин прошлой сборки чистить нечего: у копии острова их не бывает, а проход по всем
        // частицам мира шёл бы на каждый остров.
        if self.in_static.len() < self.n {
            self.in_static = vec![false; self.n.max(self.contact_radius.len())];
        } else if self.in_static_any {
            self.in_static.fill(false);
        }
        self.in_static_any = self.static_count > 0;
        for a in 0..self.vert_count {
            let v = self.verts[a] as usize;
            if inv_mass[v] > 0.0 || !self.in_scope(v, ctx.vertex_scope) {
                continue;
            }
            self.in_static[v] = true;
            let c = Self::dda_into(self.cell_size, qx[v], qy[v], px[v], py[v], &mut self.dda_x, &mut self.dda_y);
            for k in 0..c {
                self.static_grid.insert(v as i32, Self::key(self.dda_x[k], self.dda_y[k]));
            }
        }
        self.static_valid = true;
    }

    /// `applyPending`: помеченные событием вершины (pending) — вынуть из сеток и разложить по нынешнему состоянию:
    /// подвижная (invMass > 0 на контуре своей области) — в [pend_movers] к перекладке, неподвижная — сразу в неподвижную
    /// сетку и в [pend_static] к обратному поиску, ушедшая с контура — никуда. Пары всех неподвижных и ушедших
    /// выбрасываются ([pend_out]). Список подвижных — прежний без вынутых плюс новые, по возрастанию номера, как у полной
    /// пересборки.
    fn apply_pending(&mut self, px: &[f32], py: &[f32], qx: &[f32], qy: &[f32], inv_mass: &[f32], ctx: &ContactCtx) {
        let m = self.pending_n;
        if self.pend_movers.len() < m {
            self.pend_movers = vec![0; m];
            self.pend_added = vec![0; m];
            self.pend_static = vec![0; m];
            self.pend_out = vec![0; m];
        }
        self.pend_movers_n = 0;
        self.pend_added_n = 0;
        self.pend_static_n = 0;
        self.pend_out_n = 0;
        if self.in_static.len() < self.n {
            let cap = self.n.max(self.contact_radius.len());
            self.in_static.resize(cap, false);
        }
        let mut removed_mover = false;
        for k in 0..m {
            let v = self.pending[k] as usize;
            self.pending_mark[v] = false;
            let was_mover = self.is_mover[v];
            if was_mover {
                for g in self.shards.iter_mut() {
                    g.remove(v as i32);
                }
                self.is_mover[v] = false;
            }
            if self.in_static[v] {
                self.static_grid.remove(v as i32);
                self.in_static[v] = false;
                self.static_count -= 1;
            }
            let on = self.on_bound[v] && self.in_scope(v, ctx.vertex_scope);
            if on && inv_mass[v] > 0.0 {
                self.is_mover[v] = true;
                self.pend_movers[self.pend_movers_n] = v as i32;
                self.pend_movers_n += 1;
                if !was_mover {
                    self.pend_added[self.pend_added_n] = v as i32;
                    self.pend_added_n += 1;
                }
                continue;
            }
            if was_mover {
                removed_mover = true;
            }
            self.pend_out[self.pend_out_n] = v as i32;
            self.pend_out_n += 1;
            if !on {
                continue;
            }
            self.in_static[v] = true;
            self.in_static_any = true;
            self.static_count += 1;
            let c = Self::dda_into(self.cell_size, qx[v], qy[v], px[v], py[v], &mut self.dda_x, &mut self.dda_y);
            for q in 0..c {
                self.static_grid.insert(v as i32, Self::key(self.dda_x[q], self.dda_y[q]));
            }
            self.pend_static[self.pend_static_n] = v as i32;
            self.pend_static_n += 1;
        }
        self.pending_n = 0;
        if removed_mover || self.pend_added_n > 0 {
            self.pend_added[..self.pend_added_n].sort_unstable();
            let total = self.mover_count + self.pend_added_n;
            // Черновики широкой фазы — с запасом и без копии (crate::capacity::fit_scratch; 01.12.2026: прежде точно по числу
            // вершин контура — новый массив при каждом новом теле).
            if self.scratch_ids.len() < total {
                crate::capacity::fit_scratch(&mut self.scratch_ids, total.max(self.vert_count), 0);
            }
            let (mut i, mut j, mut o) = (0usize, 0usize, 0usize);
            while i < self.mover_count || j < self.pend_added_n {
                let a = if i < self.mover_count { self.movers[i] } else { i32::MAX };
                let b = if j < self.pend_added_n { self.pend_added[j] } else { i32::MAX };
                if a < b {
                    if self.is_mover[a as usize] {
                        self.scratch_ids[o] = a;
                        o += 1;
                    }
                    i += 1;
                } else {
                    self.scratch_ids[o] = b;
                    o += 1;
                    j += 1;
                }
            }
            std::mem::swap(&mut self.scratch_ids, &mut self.movers);
            self.mover_count = o;
        }
        self.pend_movers[..self.pend_movers_n].sort_unstable();
    }

    /// `mergePendingMovers`: подвижные задетые — в moved к уехавшим, по возрастанию номера, без повторов.
    fn merge_pending_movers(&mut self) {
        let pm = self.pend_movers_n;
        if pm == 0 {
            return;
        }
        let mc = self.moved_count;
        if self.scratch_ids.len() < mc + pm {
            crate::capacity::fit_scratch(&mut self.scratch_ids, (mc + pm).max(self.vert_count), 0);
        }
        let (mut i, mut j, mut o) = (0usize, 0usize, 0usize);
        while i < mc || j < pm {
            let a = if i < mc { self.moved[i] } else { i32::MAX };
            let b = if j < pm { self.pend_movers[j] } else { i32::MAX };
            if a < b {
                self.scratch_ids[o] = a;
                i += 1;
            } else if b < a {
                self.scratch_ids[o] = b;
                j += 1;
            } else {
                self.scratch_ids[o] = a;
                i += 1;
                j += 1;
            }
            o += 1;
        }
        if self.moved.len() < o {
            // Прежнее содержимое moved уже слито в scratch_ids выше.
            crate::capacity::fit_scratch(&mut self.moved, o.max(self.vert_count), 0);
        }
        self.moved[..o].copy_from_slice(&self.scratch_ids[..o]);
        self.moved_count = o;
    }

    /// `queryStatic`: ОБРАТНЫЙ ПОИСК ПАР ЗАДЕТОЙ НЕПОДВИЖНОЙ [s] — подвижные с привязкой в соседних ячейках её следа.
    /// Условие то же, что у прямого поиска подвижной по неподвижной сетке (reach по привязке подвижной и месту
    /// неподвижной); соседство ячеек симметрично, поэтому находится ровно то, что нашёл бы прямой поиск от каждой.
    /// Перекладываемые в этом обновлении пропускаются — их пары с [s] найдёт их прямой поиск. Ключи — в нижние.
    #[allow(clippy::too_many_arguments)]
    fn query_static(&self, s: usize, px: &[f32], py: &[f32], qx: &[f32], qy: &[f32], mark: &mut [i32], stamp: i32,
                    dda_x: &mut [i32], dda_y: &mut [i32], out: &mut PairKeyBuffer, group: &[i32]) {
        mark[s] = stamp;
        let c = Self::dda_into(self.cell_size, qx[s], qy[s], px[s], py[s], dda_x, dda_y);
        let si = s as i32;
        for k in 0..c {
            let cx = dda_x[k];
            let cy = dda_y[k];
            for ox in -1..=1 {
                for oy in -1..=1 {
                    let cell = Self::key(cx.wrapping_add(ox), cy.wrapping_add(oy));
                    let g = &self.shards[self.shard_of(cell)];
                    let mut e = g.first(cell);
                    while e >= 0 {
                        let u = g.ids()[e as usize];
                        e = g.next()[e as usize];
                        let uu = u as usize;
                        if mark[uu] == stamp {
                            continue;
                        }
                        mark[uu] = stamp;
                        if self.moved_mark[uu] == self.moved_stamp {
                            continue;
                        }
                        if self.bonded(u, si, group) {
                            continue;
                        }
                        if !self.reach(uu, s, px[s], py[s], 0.0) {
                            continue;
                        }
                        out.add_low(if u < si { Self::pack_key(u, si, true) } else { Self::pack_key(si, u, true) });
                    }
                }
            }
        }
    }

    /// `mergePairs`: уцелевшие, новые и нижние ключи — одним слиянием в канонический порядок.
    fn merge_pairs(&mut self, kept: usize, fresh: usize, low: usize) {
        self.keys.low_keys[..low].sort_unstable();
        let total = kept + fresh + low;
        if self.pair_a.len() < total {
            let mut cap = self.pair_a.len() * 2;
            while cap < total {
                cap *= 2;
            }
            self.pair_a.resize(cap, 0);
            self.pair_b.resize(cap, 0);
        }
        let (mut i, mut j, mut l, mut out) = (0usize, 0usize, 0usize, 0usize);
        while out < total {
            let mut k = i64::MAX;
            let mut from = 0;
            if i < kept {
                k = self.kept_keys[i];
                from = 1;
            }
            if j < fresh && self.keys.new_keys[j] < k {
                k = self.keys.new_keys[j];
                from = 2;
            }
            if l < low && self.keys.low_keys[l] < k {
                k = self.keys.low_keys[l];
                from = 3;
            }
            self.near_rest_slot[out] = if from == 1 { self.kept_slot[i] } else { -2 };
            match from {
                1 => i += 1,
                2 => j += 1,
                _ => l += 1,
            }
            let pair = (k as u64) >> 1;
            self.pair_a[out] = (pair >> 32) as i32;
            self.pair_b[out] = (pair & 0xFFFF_FFFF) as i32;
            out += 1;
        }
        self.pair_n = out;
    }

    /// `updateCandidates`: переложить уехавшие вершины и найти их пары. Полная перестройка — все подвижные.
    #[allow(clippy::too_many_arguments)]
    pub(crate) fn update_candidates(&mut self, px: &[f32], py: &[f32], qx: &[f32], qy: &[f32], inv_mass: &[f32], ctx: &ContactCtx) {
        let full = !self.bp_valid || !self.static_valid || self.bp_margin <= 0.0 || self.opt_bp_margin < 0.0;
        crate::capacity::fit_scratch(&mut self.moved, self.vert_count, 0);
        self.moved_count = 0;
        let mut local = false;
        if full {
            if !self.static_valid {
                self.rebuild_static_grid(px, py, qx, qy, inv_mass, ctx);
            }
            // Список подвижных ведёт только мир: у копии острова пометок нет (см. pending).
            let track = !self.island_bones_on;
            if track {
                for a in 0..self.mover_count {
                    let v = self.movers[a] as usize;
                    self.is_mover[v] = false;
                }
            }
            crate::capacity::fit_scratch(&mut self.movers, self.vert_count, 0);
            self.mover_count = 0;
            for a in 0..self.vert_count {
                let v = self.verts[a];
                if inv_mass[v as usize] > 0.0 && self.in_scope(v as usize, ctx.vertex_scope) {
                    self.movers[self.mover_count] = v;
                    self.mover_count += 1;
                }
            }
            // По возрастанию номера: на этом держится канонический порядок новых пар.
            self.movers[..self.mover_count].sort_unstable();
            if track {
                for a in 0..self.mover_count {
                    let v = self.movers[a] as usize;
                    self.is_mover[v] = true;
                }
                self.clear_pending();
            }
            for g in self.shards.iter_mut() {
                g.clear();
            }
            self.moved[..self.mover_count].copy_from_slice(&self.movers[..self.mover_count]);
            self.moved_count = self.mover_count;
            self.bp_valid = true;
        } else {
            local = self.pending_n > 0;
            if local {
                self.apply_pending(px, py, qx, qy, inv_mass, ctx);
            }
            self.moved_count = match self.workers.clone() {
                // Счёт по частям, потом запись со своего смещения (`ParallelMoved`).
                Some(w) if w.count > 1 && self.mover_count >= PARALLEL_PAIRS_MIN => self.moved_parallel(&w, px, py),
                _ => self.write_moved(0, self.mover_count, 0, px, py),
            };
            if local {
                self.merge_pending_movers();
            }
            if self.moved_count == 0 && !local {
                return;
            }
        }
        self.moved_stamp = self.moved_stamp.wrapping_add(1);
        // Пары неподвижных и ушедших с контура задетых — выбрасываются вместе с парами перекладываемых (write_kept).
        if local {
            for k in 0..self.pend_out_n {
                let v = self.pend_out[k] as usize;
                self.moved_mark[v] = self.moved_stamp;
            }
        }
        match self.workers.clone() {
            // След по частям moved, перекладка — по частям сетки (`ParallelReinsert`, parallel_broadphase.rs).
            Some(w) if w.count > 1 && self.moved_count >= PARALLEL_QUERY_MIN => {
                if self.shards.len() != w.count {
                    self.reshard(w.count);
                }
                self.reinsert_parallel(&w, px, py, qx, qy);
            }
            _ => {
                for a in 0..self.moved_count {
                    let v = self.moved[a] as usize;
                    self.anchor_vertex(v, px, py, qx, qy);
                    for g in self.shards.iter_mut() {
                        g.remove(v as i32);
                    }
                    let c = Self::dda_into(self.cell_size, qx[v], qy[v], px[v], py[v], &mut self.dda_x, &mut self.dda_y);
                    for k in 0..c {
                        let cell = Self::key(self.dda_x[k], self.dda_y[k]);
                        let s = self.shard_of(cell);
                        self.shards[s].insert(v as i32, cell);
                    }
                }
            }
        }
        let mut kept = 0usize;
        if !full {
            if self.kept_keys.len() < self.pair_n {
                self.kept_keys = vec![0; self.pair_n * 2];
                self.kept_slot = vec![0; self.pair_n * 2];
            }
            kept = match self.workers.clone() {
                // Фильтр с сохранением порядка по частям (`ParallelPairs.keep`).
                Some(w) if w.count > 1 && self.pair_n >= PARALLEL_PAIRS_MIN => self.keep_parallel(&w),
                _ => self.write_kept(0, self.pair_n, 0),
            };
        }
        self.keys.new_n = 0;
        self.keys.low_n = 0;
        let mut low_runs = 0usize;
        match &self.workers {
            // Куски подряд по moved: склейка кусков по порядку даёт тот же список новых ключей, что один проход; нижние
            // приходят отсортированными прогонами (`ParallelCandidates`, parallel_broadphase.rs).
            Some(w) if w.count > 1 && self.moved_count >= PARALLEL_QUERY_MIN => {
                let w = w.clone();
                low_runs = self.query_moved_parallel(&w, px, py, qx, qy, ctx.group);
            }
            _ => {
                // Буферы одного потока берутся у касаний на время прохода (пустой Vec не выделяет памяти).
                let mut mark = std::mem::take(&mut self.mark);
                let mut dda_x = std::mem::take(&mut self.dda_x);
                let mut dda_y = std::mem::take(&mut self.dda_y);
                let empty = PairKeyBuffer { new_keys: Vec::new(), new_n: 0, low_keys: Vec::new(), low_n: 0 };
                let mut out = std::mem::replace(&mut self.keys, empty);
                let mut stamp = self.stamp;
                for a in 0..self.moved_count {
                    stamp = stamp.wrapping_add(1);
                    let v = self.moved[a] as usize;
                    self.query_vertex_into(v, px, py, qx, qy, &mut mark, stamp, &mut dda_x, &mut dda_y, &mut out, ctx.group);
                }
                self.stamp = stamp;
                self.mark = mark;
                self.dda_x = dda_x;
                self.dda_y = dda_y;
                self.keys = out;
            }
        }
        // Задетые неподвижные — обратным поиском по подвижной сетке; их ключи в нижних, нижние — одной сортировкой.
        if local && self.pend_static_n > 0 {
            let mut mark = std::mem::take(&mut self.mark);
            let mut dda_x = std::mem::take(&mut self.dda_x);
            let mut dda_y = std::mem::take(&mut self.dda_y);
            let empty = PairKeyBuffer { new_keys: Vec::new(), new_n: 0, low_keys: Vec::new(), low_n: 0 };
            let mut out = std::mem::replace(&mut self.keys, empty);
            let mut stamp = self.stamp;
            for k in 0..self.pend_static_n {
                stamp = stamp.wrapping_add(1);
                let s = self.pend_static[k] as usize;
                self.query_static(s, px, py, qx, qy, &mut mark, stamp, &mut dda_x, &mut dda_y, &mut out, ctx.group);
            }
            self.stamp = stamp;
            self.mark = mark;
            self.dda_x = dda_x;
            self.dda_y = dda_y;
            self.keys = out;
            low_runs = 0;
        }
        let total = kept + self.keys.new_n + self.keys.low_n;
        if self.near_rest_slot.len() < total {
            self.near_rest_slot.resize(total * 2, 0);
        }
        // Слияние по частям между ключами-разделителями (`ParallelPairs.merge`); мелкие источники — подряд.
        if let Some(w) = self.workers.clone().filter(|w| w.count > 1) {
            let (fresh, low) = (self.keys.new_n, self.keys.low_n);
            if total >= PARALLEL_PAIRS_MIN && self.merge_parallel(&w, kept, fresh, low, low_runs) {
                return;
            }
        }
        self.merge_pairs(kept, self.keys.new_n, self.keys.low_n);
        self.ensure_near_capacity();
    }
}
