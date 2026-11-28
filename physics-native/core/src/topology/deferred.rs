//! Чистая перенумерация рабочих списков — `topology/DeferredPacking.kt` (задача «без пересборок мира», 28.11.2026).
//!
//! Упаковка по месту (`rebuild_after_tear`) оставляет в списках мёртвые записи, которые полная упаковка выбросила бы на
//! своём тике: рёбра `edge_settled` и треугольники `tri_settled`. Здесь они выбрасываются сдвигом, а всё остальное едет
//! с записью значениями — без того, что полная упаковка меняет в поведении (`structure_version`, сброс `link_torn`,
//! порядок списка пределов контура). После этого номера связей и треугольников те же, что в прежней раскладке. Нужна
//! перед дописыванием тела; стоит O(мира), поэтому только тогда.

use crate::state::BodyState;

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

    /// `auxListsShort`: массивы связей по номеру записи короче списка — так бывает после нового тела, пока не родится
    /// клетка (`con_grow_target`, `con_grow_age` растут при рождении, `con_fiber_c2` — при задании волокна). Прежняя
    /// упаковка переносит запись из-за их длины ниже её без копии, и запись берёт значение прежнего хозяина места;
    /// повторить это может только она сама. Отложенных записей в этом окне нет: новое тело снимает их перенумерацией.
    pub fn aux_lists_short(&self) -> bool {
        let cc = self.con_count;
        (!self.con_grow_target.is_empty() && self.con_grow_target.len() < cc)
            || (!self.con_grow_age.is_empty() && self.con_grow_age.len() < cc)
            || (!self.con_fiber_c2.is_empty() && self.con_fiber_c2.len() < cc)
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

    /// `relabelPackDeferred`.
    pub fn relabel_pack_deferred(&mut self) {
        if self.deferred_dead_cons == 0 && self.deferred_dead_tris == 0 {
            return;
        }
        // 1. Полный список связей (по ходу тика его не читают; нужен сборкам мира и снимку).
        {
            let mut m = 0usize;
            for k in 0..self.lnk_count {
                let e = self.lnk_edge[k];
                if (e as usize) < self.edge_settled.len() && self.edge_settled[e as usize] {
                    continue;
                }
                if m != k {
                    self.lnk_a[m] = self.lnk_a[k];
                    self.lnk_b[m] = self.lnk_b[k];
                    self.lnk_edge[m] = e;
                }
                m += 1;
            }
            self.lnk_count = m;
        }
        // 2. Треугольники. tri_inverted едет с записью (полная упаковка его гасит — здесь поведение не трогаем).
        if self.deferred_dead_tris > 0 {
            let mut m = 0usize;
            for k in 0..self.tri_count {
                let id = self.tri_id[k];
                if (id as usize) < self.tri_settled.len() && self.tri_settled[id as usize] {
                    continue;
                }
                if m != k {
                    if let Some(cb) = self.constraint_blocks.as_mut() {
                        cb.move_triangle(k as i32, m as i32, id as usize);
                    }
                    self.tri_a[m] = self.tri_a[k];
                    self.tri_b[m] = self.tri_b[k];
                    self.tri_c[m] = self.tri_c[k];
                    if self.tri_hold.len() > k {
                        self.tri_hold[m] = self.tri_hold[k];
                    }
                    self.tri_rest_area2[m] = self.tri_rest_area2[k];
                    self.tri_muscle[m] = self.tri_muscle[k];
                    self.tri_id[m] = id;
                    self.tri_cell_scale[m] = self.tri_cell_scale[k];
                    self.tri_softness[m] = self.tri_softness[k];
                    self.tri_inverted[m] = self.tri_inverted[k];
                }
                m += 1;
            }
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
            let mut new_index = vec![0i32; self.con_count];
            let mut m = 0usize;
            for c in 0..self.con_count {
                let e = self.con_edge[c];
                if (e as usize) < self.edge_settled.len() && self.edge_settled[e as usize] {
                    new_index[c] = -1;
                    continue;
                }
                if m != c {
                    if let Some(cb) = self.constraint_blocks.as_mut() {
                        cb.move_constraint(c as i32, m as i32);
                    }
                    self.con_a[m] = self.con_a[c];
                    self.con_b[m] = self.con_b[c];
                    self.con_rest[m] = self.con_rest[c];
                    self.con_dead[m] = self.con_dead[c];
                    if self.con_hold.len() > c {
                        self.con_hold[m] = self.con_hold[c];
                    }
                    self.con_muscle[m] = self.con_muscle[c];
                    self.con_edge[m] = e;
                    self.con_cell_scale[m] = self.con_cell_scale[c];
                    self.con_softness[m] = self.con_softness[c];
                    if self.con_fiber_c2.len() > c {
                        self.con_fiber_c2[m] = self.con_fiber_c2[c];
                    }
                    if self.con_grow_target.len() > c {
                        self.con_grow_target[m] = self.con_grow_target[c];
                    }
                    if self.con_grow_age.len() > c {
                        self.con_grow_age[m] = self.con_grow_age[c];
                    }
                    self.link_torn[m] = self.link_torn[c];
                    self.con_boundary[m] = self.con_boundary[c];
                    self.con_tendon[m] = self.con_tendon[c];
                }
                new_index[c] = m as i32;
                m += 1;
            }
            // Хвост — свободные места, как после полной упаковки: следующее тело займёт их со своей целью дорастания.
            if self.con_grow_target.len() > m {
                let end = self.con_count.min(self.con_grow_target.len());
                if end > m {
                    self.con_grow_target[m..end].fill(0.0);
                }
            }
            self.con_count = m;
            self.restore_tail_cons();
            if let Some(cb) = self.constraint_blocks.as_mut() {
                cb.links.pack_dirty();
            }
            // Цепочки связей ребра — в порядке номеров, как строит их полная упаковка (тот же порядок, новые номера).
            self.con_of_edge.fill(-1);
            for c in 0..self.con_count {
                let e = self.con_edge[c] as usize;
                self.con_next_for_edge[c] = self.con_of_edge[e];
                self.con_of_edge[e] = c as i32;
            }
            self.boundary_link_limits.remap(&new_index);
            let mut q = 0usize;
            for k in 0..self.torn_mark_n {
                let c = new_index[self.torn_marks[k] as usize];
                if c >= 0 {
                    self.torn_marks[q] = c;
                    q += 1;
                }
            }
            self.torn_mark_n = q;
        }
        self.deferred_dead_cons = 0;
        self.deferred_dead_tris = 0;
    }
}
