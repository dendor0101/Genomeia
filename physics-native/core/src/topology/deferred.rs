//! Чистая перенумерация рабочих списков — `topology/DeferredPacking.kt` (задача «без пересборок мира», 28.11.2026).
//!
//! Упаковка по месту (`rebuild_after_tear`) оставляет в списках мёртвые записи, которые полная упаковка выбросила бы на
//! своём тике: рёбра `edge_settled` и треугольники `tri_settled`. Здесь они выбрасываются сдвигом, а всё остальное едет
//! с записью значениями — без того, что полная упаковка меняет в поведении (`structure_version`, сброс `link_torn`,
//! порядок списка пределов контура). После этого номера связей и треугольников те же, что в прежней раскладке.
//!
//! Зовётся перед дописыванием тела, которое застанет погибших с прошлой упаковки: новое тело дописывается за живыми,
//! мёртвые записи не копятся до полной упаковки по доле. Стоит O(списков от первой мёртвой записи), поэтому только
//! тогда. (До нового закона 29.11.2026 она ещё выравнивала раскладку с прежней: там новое тело собирало блоки заново.)

use crate::state::BodyState;

/// `moveShortRun`: кусок [from, from + len) необязательного массива длины [size] — на место [to] (to ≤ from); места, чья
/// запись была за длиной массива, получают значение по умолчанию [default] (новый закон 29.11.2026, Kotlin 91491437).
/// Пустой массив не трогается.
fn move_short_run<T: Copy>(a: &mut [T], size: usize, from: usize, to: usize, len: usize, default: T) {
    let h = len.min(size.saturating_sub(from));
    if h > 0 {
        a.copy_within(from..from + h, to);
    }
    let f = to + h;
    let e = (to + len).min(size);
    if f < e {
        a[f..e].fill(default);
    }
}

/// `grownCapacity` (Capacity.kt): ёмкость с запасом в полтора раза, не меньше 64.
fn grown_capacity(have: usize, need: usize) -> usize {
    if need <= have {
        have
    } else {
        need.max(have + (have >> 1)).max(64)
    }
}

impl BodyState {
    /// `recordTailCons`: ХВОСТ СВЯЗЕЙ ПРЕЖНЕЙ РАСКЛАДКИ — на тике, где полная упаковка выбросила бы [gone] записей
    /// (починка 29.11.2026, коммит eaf60b63). Прежний список — наши записи без отмеченных `edge_settled`, его длина c1.
    /// Полная упаковка сдвинула бы живых вниз, а места [c1 − gone, c1) остались бы со значениями тех, кто стоял там до
    /// сдвига, — последних gone записей того списка, на этот тик. Новое тело наследует эти места: `con_hold`,
    /// `con_grow_age`, `con_fiber_c2`. Здесь они запоминаются, [restore_tail_cons] кладёт их на место при сдвиге. Зовётся
    /// ДО того, как погибшие этого тика отмечены. O(gone) плюс пропуск отмеченных среди них; хвост из одних отмеченных
    /// пропускается один раз (`tail_con_end`).
    pub fn record_tail_cons(&mut self, gone: usize) {
        if gone == 0 {
            return;
        }
        if self.deferred_dead_cons == 0 {
            self.tail_con_top = self.con_count;
            self.tail_con_n = 0;
            self.tail_con_end = self.con_count;
        }
        let es = &self.edge_settled;
        let settled = |e: i32| (e as usize) < es.len() && es[e as usize];
        while self.tail_con_end > 0 && settled(self.con_edge[self.tail_con_end - 1]) {
            self.tail_con_end -= 1;
        }
        let need = self.tail_con_n + gone;
        if self.tail_con_hold.len() < need {
            let cap = grown_capacity(self.tail_con_hold.len(), need);
            self.tail_con_hold.resize(cap, 0);
            self.tail_con_grow_age.resize(cap, 0);
            self.tail_con_fiber.resize(cap, 0.0);
        }
        let mut c = self.tail_con_end as isize - 1;
        let mut left = gone;
        while left > 0 {
            let cu = c as usize;
            if !settled(self.con_edge[cu]) {
                let q = self.tail_con_n;
                self.tail_con_n += 1;
                self.tail_con_hold[q] = if cu < self.con_hold.len() { self.con_hold[cu] } else { 0 };
                self.tail_con_grow_age[q] = if cu < self.con_grow_age.len() { self.con_grow_age[cu] } else { 0 };
                // Волокна ещё нет: место, заведённое потом, ensure_fiber_size ставит в 1 («не посчитано»).
                self.tail_con_fiber[q] = if cu < self.con_fiber_c2.len() { self.con_fiber_c2[cu] } else { 1.0 };
                left -= 1;
            }
            c -= 1;
        }
    }

    /// `restoreTailCons`: места хвоста связей [top − n, top) — значениями прежней раскладки (после сдвига к её длине).
    pub fn restore_tail_cons(&mut self) {
        for q in 0..self.tail_con_n {
            let p = self.tail_con_top - 1 - q;
            if p < self.con_hold.len() {
                self.con_hold[p] = self.tail_con_hold[q];
            }
            if p < self.con_grow_age.len() {
                self.con_grow_age[p] = self.tail_con_grow_age[q];
            }
            if p < self.con_fiber_c2.len() {
                self.con_fiber_c2[p] = self.tail_con_fiber[q];
            }
        }
        self.tail_con_n = 0;
    }

    /// `recordTailTris`: то же у треугольников — наследуется `tri_hold` (`tri_inverted` прежняя упаковка гасит целиком).
    pub fn record_tail_tris(&mut self, gone: usize) {
        if gone == 0 {
            return;
        }
        if self.deferred_dead_tris == 0 {
            self.tail_tri_top = self.tri_count;
            self.tail_tri_n = 0;
            self.tail_tri_end = self.tri_count;
        }
        let ts = &self.tri_settled;
        let settled = |id: i32| (id as usize) < ts.len() && ts[id as usize];
        while self.tail_tri_end > 0 && settled(self.tri_id[self.tail_tri_end - 1]) {
            self.tail_tri_end -= 1;
        }
        let need = self.tail_tri_n + gone;
        if self.tail_tri_hold.len() < need {
            let cap = grown_capacity(self.tail_tri_hold.len(), need);
            self.tail_tri_hold.resize(cap, 0);
        }
        let mut t = self.tail_tri_end as isize - 1;
        let mut left = gone;
        while left > 0 {
            let tu = t as usize;
            if !settled(self.tri_id[tu]) {
                let q = self.tail_tri_n;
                self.tail_tri_n += 1;
                self.tail_tri_hold[q] = if tu < self.tri_hold.len() { self.tri_hold[tu] } else { 0 };
                left -= 1;
            }
            t -= 1;
        }
    }

    /// `restoreTailTris`.
    pub fn restore_tail_tris(&mut self) {
        for q in 0..self.tail_tri_n {
            let p = self.tail_tri_top - 1 - q;
            if p < self.tri_hold.len() {
                self.tri_hold[p] = self.tail_tri_hold[q];
            }
        }
        self.tail_tri_n = 0;
    }


    /// `queuedDeadCons`: связей погибших рёбер очереди разрывов [nd] (цепочки `con_of_edge` ещё целы).
    pub fn queued_dead_cons(&self, nd: usize) -> usize {
        let mut gone = 0usize;
        for k in 0..nd {
            let mut c = self.con_of_edge[self.tear_queue[k] as usize];
            while c >= 0 {
                gone += 1;
                c = self.con_next_for_edge[c as usize];
            }
        }
        gone
    }

    /// `relabelPackDeferred`. Сдвиг идёт кусками (Kotlin 806f1522, 29.11.2026): живые записи между двумя мёртвыми едут
    /// одним `copy_within` на массив, поштучно — только то, что зависит от номера (новый номер, цепочка ребра, место в
    /// блоках). Итог тот же по построению: записи едут вниз в том же порядке, переносы в блоках — в том же порядке
    /// номеров (индексы блоков связей и пределов — разные структуры, поэтому «сначала все переносы куска одного, потом
    /// другого» итог не меняет).
    pub fn relabel_pack_deferred(&mut self) {
        if self.deferred_dead_cons == 0 && self.deferred_dead_tris == 0 {
            return;
        }
        let es = std::mem::take(&mut self.edge_settled);
        let edge_settled = |e: i32| (e as usize) < es.len() && es[e as usize];
        // 1. Полный список связей (по ходу тика его не читают; нужен сборкам мира и снимку).
        {
            let count = self.lnk_count;
            let (mut m, mut k) = (0usize, 0usize);
            while k < count {
                while k < count && edge_settled(self.lnk_edge[k]) {
                    k += 1;
                }
                let from = k;
                while k < count && !edge_settled(self.lnk_edge[k]) {
                    k += 1;
                }
                let len = k - from;
                if len > 0 && m != from {
                    self.lnk_a.copy_within(from..k, m);
                    self.lnk_b.copy_within(from..k, m);
                    self.lnk_edge.copy_within(from..k, m);
                }
                m += len;
            }
            self.lnk_count = m;
        }
        // 2. Треугольники. tri_inverted едет с записью (полная упаковка его гасит — здесь поведение не трогаем).
        if self.deferred_dead_tris > 0 {
            let ts = std::mem::take(&mut self.tri_settled);
            let tri_settled = |id: i32| (id as usize) < ts.len() && ts[id as usize];
            let count = self.tri_count;
            let hold_n = self.tri_hold.len();
            let (mut m, mut k) = (0usize, 0usize);
            while k < count {
                // Выбрасываемая запись выходит и из блоков (страховка; погибшие вынимаются при гибели, так что обычно это
                // пустой вызов): иначе запись осталась бы за новой длиной списка, и её номер достался бы треугольнику
                // нового тела (Kotlin 91491437; прежде это прятала полная сборка блоков после перенумерации).
                while k < count && tri_settled(self.tri_id[k]) {
                    let id = self.tri_id[k] as usize;
                    if let Some(cb) = self.constraint_blocks.as_mut() {
                        cb.remove_triangle(id);
                    }
                    k += 1;
                }
                let from = k;
                while k < count && !tri_settled(self.tri_id[k]) {
                    k += 1;
                }
                let len = k - from;
                if len > 0 && m != from {
                    self.tri_a.copy_within(from..k, m);
                    self.tri_b.copy_within(from..k, m);
                    self.tri_c.copy_within(from..k, m);
                    // Необязательный массив — в пределах своей длины; запись из-за длины — со значением по умолчанию.
                    move_short_run(&mut self.tri_hold, hold_n, from, m, len, 0);
                    self.tri_rest_area2.copy_within(from..k, m);
                    self.tri_muscle.copy_within(from..k, m);
                    self.tri_id.copy_within(from..k, m);
                    self.tri_cell_scale.copy_within(from..k, m);
                    self.tri_softness.copy_within(from..k, m);
                    self.tri_inverted.copy_within(from..k, m);
                    // moveTriangleRun: переносы в индексе площадей, потом места треугольников (номера описания — уже на
                    // новых местах).
                    if let Some(cb) = self.constraint_blocks.as_mut() {
                        for j in 0..len {
                            cb.areas.move_item((from + j) as i32, (m + j) as i32);
                        }
                        for j in 0..len {
                            let id = self.tri_id[m + j] as usize;
                            cb.triangle_slot[id] = (m + j) as i32;
                        }
                    }
                }
                m += len;
            }
            self.tri_settled = ts;
            // Хвост — как у прежней раскладки: tri_inverted там погашен (compact_triangles), tri_hold — с тиков упаковок.
            self.tri_inverted[m..self.tri_count].fill(false);
            self.tri_count = m;
            self.restore_tail_tris();
            if let Some(cb) = self.constraint_blocks.as_mut() {
                cb.areas.pack_dirty();
            }
        }
        // 3. Связи решателя: номер c → new_index[c]; пометки, граница и сухожилие едут значениями.
        if self.deferred_dead_cons > 0 {
            let count = self.con_count;
            let mut new_index = std::mem::take(&mut self.relabel_index);
            if new_index.len() < count {
                let cap = count.max(new_index.len() + (new_index.len() >> 1)).max(64);
                new_index.resize(cap, 0);
            }
            let (hold_n, fiber_n, grow_n, age_n) =
                (self.con_hold.len(), self.con_fiber_c2.len(), self.con_grow_target.len(), self.con_grow_age.len());
            let (mut m, mut c) = (0usize, 0usize);
            while c < count {
                // Выбрасываемая связь — и из блоков (связи и пределы), как треугольник выше.
                while c < count && edge_settled(self.con_edge[c]) {
                    if let Some(cb) = self.constraint_blocks.as_mut() {
                        cb.links.remove(c as i32);
                        cb.limits.remove(c as i32);
                    }
                    new_index[c] = -1;
                    c += 1;
                }
                let from = c;
                while c < count && !edge_settled(self.con_edge[c]) {
                    c += 1;
                }
                let len = c - from;
                if len > 0 && m != from {
                    // moveConstraintRun: связи, потом пределы — разные индексы.
                    if let Some(cb) = self.constraint_blocks.as_mut() {
                        for j in 0..len {
                            cb.links.move_item((from + j) as i32, (m + j) as i32);
                        }
                        for j in 0..len {
                            cb.limits.move_item((from + j) as i32, (m + j) as i32);
                        }
                    }
                    self.con_a.copy_within(from..c, m);
                    self.con_b.copy_within(from..c, m);
                    self.con_rest.copy_within(from..c, m);
                    self.con_dead.copy_within(from..c, m);
                    self.con_muscle.copy_within(from..c, m);
                    self.con_edge.copy_within(from..c, m);
                    self.con_cell_scale.copy_within(from..c, m);
                    self.con_softness.copy_within(from..c, m);
                    self.link_torn.copy_within(from..c, m);
                    self.con_boundary.copy_within(from..c, m);
                    self.con_tendon.copy_within(from..c, m);
                    self.con_next_for_edge.copy_within(from..c, m);
                    // Необязательные и короткие массивы — в пределах своей длины; запись из-за длины — со значением по
                    // умолчанию (Kotlin 91491437).
                    move_short_run(&mut self.con_hold, hold_n, from, m, len, 0);
                    move_short_run(&mut self.con_fiber_c2, fiber_n, from, m, len, 1.0);
                    move_short_run(&mut self.con_grow_target, grow_n, from, m, len, 0.0);
                    move_short_run(&mut self.con_grow_age, age_n, from, m, len, 0);
                    // Цепочка ребра — те же связи в том же порядке, с новыми номерами: голова — старшая связь ребра,
                    // ссылка — на предыдущую. Ребро гибнет целиком, поэтому у живой связи вся цепочка живая, а
                    // предыдущая уже перенумерована (номер меньше). Прежде — полная сборка цепочек по всем связям.
                    for j in 0..len {
                        let (p, old) = (m + j, from + j);
                        new_index[old] = p as i32;
                        let nx = self.con_next_for_edge[p];
                        self.con_next_for_edge[p] = if nx < 0 { -1 } else { new_index[nx as usize] };
                        let e = self.con_edge[p] as usize;
                        if self.con_of_edge[e] == old as i32 {
                            self.con_of_edge[e] = p as i32;
                        }
                    }
                } else {
                    for j in 0..len {
                        new_index[from + j] = (from + j) as i32;
                    }
                }
                m += len;
            }
            // Хвост — свободные места, как после полной упаковки: следующее тело займёт их со своей целью дорастания.
            if self.con_grow_target.len() > m {
                let end = count.min(self.con_grow_target.len());
                if end > m {
                    self.con_grow_target[m..end].fill(0.0);
                }
            }
            self.con_count = m;
            self.restore_tail_cons();
            if let Some(cb) = self.constraint_blocks.as_mut() {
                cb.links.pack_dirty();
            }
            // Цепочки связей ребра уже в том виде, что строит полная упаковка: в порядке номеров, новые номера (выше).
            self.boundary_link_limits.remap(&new_index[..count]);
            let mut q = 0usize;
            for k in 0..self.torn_mark_n {
                let c = new_index[self.torn_marks[k] as usize];
                if c >= 0 {
                    self.torn_marks[q] = c;
                    q += 1;
                }
            }
            self.torn_mark_n = q;
            self.relabel_index = new_index;
        }
        self.edge_settled = es;
        self.deferred_dead_cons = 0;
        self.deferred_dead_tris = 0;
    }
}
