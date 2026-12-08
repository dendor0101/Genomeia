//! Запечённая топология целого тела и что в ней ещё живо — `topology/BakedTopology.kt`.
//!
//! Рёбра — уникальные пары связей, отсортированные ключом (меньший номер << 32 | больший).
//! Описание тела здесь не хранится: методы, которым оно нужно, получают его параметром
//! (в Kotlin это поле `body`, общее с BodyState, — та же единственная копия).

use crate::capacity::cap_vec;
use crate::definition::BodyDefinition;
use crate::topology::kept_runs::{settle_tail, KeptRuns};
use crate::jmath::{coerce_inf, sqrtf, strict_acos};

#[derive(Clone, Debug, Default)]
pub struct BakedTopology {
    pub edge_count: usize,
    pub link_edge: Vec<i32>,
    edge_keys: Vec<i64>,
    pub tri_edge: Vec<i32>,
    pub edge_tri_start: Vec<i32>,
    pub edge_tris: Vec<i32>,
    use_init: Vec<i32>,
    pub vert_start: Vec<i32>,
    pub vert_other: Vec<i32>,
    pub vert_edge: Vec<i32>,
    pub edge_dead: Vec<bool>,
    pub edge_unborn: Vec<bool>,
    pub tri_unborn: Vec<bool>,
    pub tri_alive: Vec<bool>,
    pub inverted_ticks: Vec<i8>,
    pub triangle_revision: i64,
    pub live_triangle_count: i32,
    /// Треугольники, выбывшие из рабочего списка с прошлого обнуления (`trianglesGone`): номера —
    /// `gone_triangles[..triangles_gone]` (упаковка по месту, `BodyState::rebuild_after_tear`).
    pub triangles_gone: usize,
    pub gone_triangles: Vec<i32>,
    pub tri_use: Vec<i32>,
    pub dirty_vertices: Vec<i32>,
    dirty: Vec<bool>,
    pub dirty_count: usize,
    pub vertex_triangles: Vec<i32>,
    pub vertex_tri_start: Vec<i32>,
    rest_angles: Vec<f32>,
    pub bare_edges: i32,
}

#[inline]
fn key(a: i32, b: i32) -> i64 {
    ((a.min(b) as i64) << 32) | (a.max(b) as i64)
}

fn edge_index(edge_keys: &[i64], a: i32, b: i32) -> i32 {
    if a == b {
        return -1;
    }
    match edge_keys.binary_search(&key(a, b)) {
        Ok(i) => i as i32,
        Err(_) => -1,
    }
}

/// Уникальные ключи в порядке возрастания (`uniq.sort()` + сжатие повторов).
fn sorted_unique(mut keys: Vec<i64>) -> Vec<i64> {
    keys.sort_unstable();
    keys.dedup();
    keys
}

impl BakedTopology {
    pub fn new(body: &BodyDefinition) -> BakedTopology {
        let mut t = BakedTopology {
            edge_tri_start: vec![0; 1],
            vert_start: vec![0; 1],
            vertex_tri_start: vec![0; 1],
            inverted_ticks: vec![0; body.tri_count()],
            live_triangle_count: body.tri_count() as i32,
            dirty_vertices: vec![0; body.count()],
            dirty: vec![false; body.count()],
            ..Default::default()
        };
        t.build_all(body);
        t
    }

    #[inline]
    pub fn touch(&mut self, v: i32) {
        let vu = v as usize;
        if self.dirty[vu] {
            return;
        }
        self.dirty[vu] = true;
        self.dirty_vertices[self.dirty_count] = v;
        self.dirty_count += 1;
    }

    pub fn clear_dirty(&mut self) {
        for k in 0..self.dirty_count {
            let v = self.dirty_vertices[k] as usize;
            self.dirty[v] = false;
        }
        self.dirty_count = 0;
    }

    pub fn surface_angle(&self, v: usize) -> f32 {
        let mut angle = 0.0f32;
        for s in self.vertex_tri_start[v]..self.vertex_tri_start[v + 1] {
            let corner = self.vertex_triangles[s as usize];
            if self.tri_alive[(corner / 3) as usize] {
                angle += self.rest_angles[corner as usize];
            }
        }
        angle
    }

    pub fn opposite(&self, e: usize, body: &BodyDefinition) -> i32 {
        if self.tri_use[e] != 1 {
            return -1;
        }
        let t = self.live_tri(e);
        if t < 0 {
            return -1;
        }
        let u = self.edge_u(e);
        let v = self.edge_v(e);
        let t = t as usize;
        let a = body.tri_a[t];
        let b = body.tri_b[t];
        let c = body.tri_c[t];
        if a != u && a != v {
            a
        } else if b != u && b != v {
            b
        } else {
            c
        }
    }

    fn build_all(&mut self, body: &BodyDefinition) {
        let n = body.count();
        let lc = body.link_count();
        let keys: Vec<i64> = (0..lc).map(|i| key(body.link_a[i], body.link_b[i])).collect();
        let uniq = sorted_unique(keys.clone());
        let m = uniq.len();
        self.edge_count = m;
        self.edge_keys = uniq;
        self.link_edge = keys.iter().map(|k| self.edge_keys.binary_search(k).expect("ребро связи") as i32).collect();

        let tc = body.tri_count();
        self.tri_edge = vec![0; tc * 3];
        for t in 0..tc {
            let a = body.tri_a[t];
            let b = body.tri_b[t];
            let c = body.tri_c[t];
            self.tri_edge[3 * t] = edge_index(&self.edge_keys, a, b);
            self.tri_edge[3 * t + 1] = edge_index(&self.edge_keys, b, c);
            self.tri_edge[3 * t + 2] = edge_index(&self.edge_keys, c, a);
        }
        self.use_init = vec![0; m];
        for &e in &self.tri_edge {
            if e >= 0 {
                self.use_init[e as usize] += 1;
            }
        }
        self.edge_tri_start = vec![0; m + 1];
        for e in 0..m {
            self.edge_tri_start[e + 1] = self.edge_tri_start[e] + self.use_init[e];
        }
        self.edge_tris = vec![0; self.edge_tri_start[m] as usize];
        {
            let mut fill = self.edge_tri_start.clone();
            for s in 0..self.tri_edge.len() {
                let e = self.tri_edge[s];
                if e >= 0 {
                    self.edge_tris[fill[e as usize] as usize] = (s / 3) as i32;
                    fill[e as usize] += 1;
                }
            }
        }

        let mut deg = vec![0i32; n];
        for e in 0..m {
            deg[(self.edge_keys[e] as u64 >> 32) as usize] += 1;
            deg[self.edge_keys[e] as i32 as usize] += 1;
        }
        self.vert_start = vec![0; n + 1];
        for i in 0..n {
            self.vert_start[i + 1] = self.vert_start[i] + deg[i];
        }
        self.vert_other = vec![0; self.vert_start[n] as usize];
        self.vert_edge = vec![0; self.vert_start[n] as usize];
        {
            let mut fill = self.vert_start.clone();
            for e in 0..m {
                let u = (self.edge_keys[e] as u64 >> 32) as usize;
                let v = self.edge_keys[e] as i32 as usize;
                self.vert_other[fill[u] as usize] = v as i32;
                self.vert_edge[fill[u] as usize] = e as i32;
                fill[u] += 1;
                self.vert_other[fill[v] as usize] = u as i32;
                self.vert_edge[fill[v] as usize] = e as i32;
                fill[v] += 1;
            }
        }

        self.vertex_tri_start = vec![0; n + 1];
        for t in 0..tc {
            self.vertex_tri_start[body.tri_a[t] as usize + 1] += 1;
            self.vertex_tri_start[body.tri_b[t] as usize + 1] += 1;
            self.vertex_tri_start[body.tri_c[t] as usize + 1] += 1;
        }
        for v in 0..n {
            self.vertex_tri_start[v + 1] += self.vertex_tri_start[v];
        }
        self.vertex_triangles = vec![0; tc * 3];
        self.rest_angles = vec![0.0; tc * 3];
        let mut fill_tri = self.vertex_tri_start.clone();
        for t in 0..tc {
            let a = body.tri_a[t];
            let b = body.tri_b[t];
            let c = body.tri_c[t];
            self.vertex_triangles[fill_tri[a as usize] as usize] = (3 * t) as i32;
            fill_tri[a as usize] += 1;
            self.vertex_triangles[fill_tri[b as usize] as usize] = (3 * t + 1) as i32;
            fill_tri[b as usize] += 1;
            self.vertex_triangles[fill_tri[c as usize] as usize] = (3 * t + 2) as i32;
            fill_tri[c as usize] += 1;
            self.rest_angles[3 * t] = angle(body, a, b, c);
            self.rest_angles[3 * t + 1] = angle(body, b, a, c);
            self.rest_angles[3 * t + 2] = angle(body, c, a, b);
        }

        self.edge_dead = vec![false; m];
        self.tri_alive = vec![true; tc];
        self.tri_use = self.use_init.clone();
        for e in 0..self.tri_use.len() {
            if self.tri_use[e] == 0 {
                self.bare_edges += 1;
            }
        }
    }

    /// Угол покоя угла [corner] (3 · треугольник описания + вершина: 0 — A, 1 — B, 2 — C), `restAngle` Kotlin: та же формула
    /// и те же входы, что у `angle_at` хозяина, — побитово тот же угол (зонды нового тела берут его отсюда, 01.12.2026).
    #[inline]
    pub fn rest_angle(&self, corner: usize) -> f32 {
        self.rest_angles[corner]
    }

    /// Дописать тело (`append`): его рёбра идут после прежних, прежние номера не меняются.
    pub fn append(&mut self, combined: &BodyDefinition, n0: usize, l0: usize, t0: usize) {
        let n = combined.count();
        let lc = combined.link_count();
        let tc = combined.tri_count();
        let keys: Vec<i64> = (0..lc - l0).map(|it| key(combined.link_a[l0 + it], combined.link_b[l0 + it])).collect();
        let uniq = sorted_unique(keys.clone());
        let m1 = uniq.len();
        let m0 = self.edge_count;
        let m = m0 + m1;
        assert!(m1 == 0 || m0 == 0 || uniq[0] > self.edge_keys[m0 - 1], "новое тело обязано идти после прежних");
        self.edge_keys.truncate(m0);
        self.edge_keys.extend_from_slice(&uniq);
        self.edge_count = m;
        self.link_edge.resize(lc, 0);
        for k in l0..lc {
            self.link_edge[k] = (m0 + uniq.binary_search(&keys[k - l0]).expect("ребро")) as i32;
        }

        self.tri_edge.resize(tc * 3, 0);
        // Вершины треугольников нового тела — только его частицы, значит, и рёбра — только его: поиск среди его ключей
        // [m0, m), а не по всем рёбрам мира (Kotlin 3b257b7e, 01.12.2026; ответ тот же — ключи прежних рёбер меньше).
        let own = &self.edge_keys[m0..m];
        let at = |a: i32, b: i32| -> i32 {
            let e = edge_index(own, a, b);
            if e < 0 {
                -1
            } else {
                e + m0 as i32
            }
        };
        for t in t0..tc {
            let a = combined.tri_a[t];
            let b = combined.tri_b[t];
            let c = combined.tri_c[t];
            self.tri_edge[3 * t] = at(a, b);
            self.tri_edge[3 * t + 1] = at(b, c);
            self.tri_edge[3 * t + 2] = at(c, a);
        }
        self.use_init.resize(m, 0);
        for q in 3 * t0..3 * tc {
            let e = self.tri_edge[q];
            if e >= 0 {
                self.use_init[e as usize] += 1;
            }
        }
        self.edge_tri_start.resize(m + 1, 0);
        for e in m0..m {
            self.edge_tri_start[e + 1] = self.edge_tri_start[e] + self.use_init[e];
        }
        self.edge_tris.resize(self.edge_tri_start[m] as usize, 0);
        // Курсоры раскладки — только по рёбрам нового тела [m0, m): треугольники тела лежат только на них (задача «без
        // пересборок мира», 29.11.2026; раньше — копия курсоров всего мира на каждое тело).
        {
            let mut fill = self.edge_tri_start[m0..m].to_vec();
            for q in 3 * t0..3 * tc {
                let e = self.tri_edge[q];
                if e >= 0 {
                    let f = &mut fill[e as usize - m0];
                    self.edge_tris[*f as usize] = (q / 3) as i32;
                    *f += 1;
                }
            }
        }

        let mut deg = vec![0i32; n - n0];
        for e in m0..m {
            deg[(self.edge_keys[e] as u64 >> 32) as usize - n0] += 1;
            deg[self.edge_keys[e] as i32 as usize - n0] += 1;
        }
        self.vert_start.resize(n + 1, 0);
        for i in n0..n {
            self.vert_start[i + 1] = self.vert_start[i] + deg[i - n0];
        }
        self.vert_other.resize(self.vert_start[n] as usize, 0);
        self.vert_edge.resize(self.vert_start[n] as usize, 0);
        // Курсоры — только по вершинам нового тела [n0, n): его рёбра соединяют только их.
        {
            let mut fill = self.vert_start[n0..n].to_vec();
            for e in m0..m {
                let u = (self.edge_keys[e] as u64 >> 32) as usize;
                let v = self.edge_keys[e] as i32 as usize;
                let fu = fill[u - n0] as usize;
                self.vert_other[fu] = v as i32;
                self.vert_edge[fu] = e as i32;
                fill[u - n0] += 1;
                let fv = fill[v - n0] as usize;
                self.vert_other[fv] = u as i32;
                self.vert_edge[fv] = e as i32;
                fill[v - n0] += 1;
            }
        }

        self.vertex_tri_start.resize(n + 1, 0);
        for t in t0..tc {
            self.vertex_tri_start[combined.tri_a[t] as usize + 1] += 1;
            self.vertex_tri_start[combined.tri_b[t] as usize + 1] += 1;
            self.vertex_tri_start[combined.tri_c[t] as usize + 1] += 1;
        }
        for v in n0..n {
            self.vertex_tri_start[v + 1] += self.vertex_tri_start[v];
        }
        self.vertex_triangles.resize(tc * 3, 0);
        self.rest_angles.resize(tc * 3, 0.0);
        // Курсоры — только по вершинам нового тела: его треугольники — только на них.
        {
            let mut fill_tri = self.vertex_tri_start[n0..n].to_vec();
            for t in t0..tc {
                let a = combined.tri_a[t] as usize - n0;
                let b = combined.tri_b[t] as usize - n0;
                let c = combined.tri_c[t] as usize - n0;
                self.vertex_triangles[fill_tri[a] as usize] = (3 * t) as i32;
                fill_tri[a] += 1;
                self.vertex_triangles[fill_tri[b] as usize] = (3 * t + 1) as i32;
                fill_tri[b] += 1;
                self.vertex_triangles[fill_tri[c] as usize] = (3 * t + 2) as i32;
                fill_tri[c] += 1;
                let (a, b, c) = (combined.tri_a[t], combined.tri_b[t], combined.tri_c[t]);
                self.rest_angles[3 * t] = angle(combined, a, b, c);
                self.rest_angles[3 * t + 1] = angle(combined, b, a, c);
                self.rest_angles[3 * t + 2] = angle(combined, c, a, b);
            }
        }

        self.edge_dead.resize(m, false);
        self.edge_unborn.resize(m, false);
        self.tri_unborn.resize(tc, false);
        self.tri_alive.resize(tc, false);
        for t in t0..tc {
            self.tri_alive[t] = true;
        }
        self.inverted_ticks.resize(tc, 0);
        self.live_triangle_count += (tc - t0) as i32;
        self.tri_use.resize(m, 0);
        for e in m0..m {
            self.tri_use[e] = self.use_init[e];
            if self.tri_use[e] == 0 {
                self.bare_edges += 1;
            }
        }
        self.dirty_vertices.resize(n, 0);
        self.dirty.resize(n, false);
    }

    pub fn mark_unborn(&mut self, e: usize, body: &BodyDefinition) {
        if self.edge_unborn.len() < self.edge_count {
            self.edge_unborn.resize(self.edge_count, false);
        }
        if self.tri_unborn.len() < body.tri_count() {
            self.tri_unborn.resize(body.tri_count(), false);
        }
        if self.edge_dead[e] {
            return;
        }
        for s in self.edge_tri_start[e]..self.edge_tri_start[e + 1] {
            let t = self.edge_tris[s as usize] as usize;
            if self.tri_alive[t] {
                self.tri_unborn[t] = true;
            }
        }
        self.kill(e, body);
        self.edge_unborn[e] = true;
    }

    #[inline]
    pub fn is_unborn(&self, e: usize) -> bool {
        e < self.edge_unborn.len() && self.edge_unborn[e]
    }
    #[inline]
    pub fn is_tri_unborn(&self, t: usize) -> bool {
        t < self.tri_unborn.len() && self.tri_unborn[t]
    }
    pub fn forget_unborn(&mut self, e: usize) {
        if self.is_unborn(e) {
            self.edge_unborn[e] = false;
        }
    }
    pub fn forget_tri_unborn(&mut self, t: usize) {
        if self.is_tri_unborn(t) {
            self.tri_unborn[t] = false;
            self.note_gone(t);
        }
    }

    /// Треугольник выбыл из рабочего списка (погиб живой, забыт нерождённый) — `noteGone`: по списку упаковка по месту
    /// ведёт `deferred_dead_tris` и пометки `tri_settled` (задача «без пересборок мира», 28.11.2026).
    fn note_gone(&mut self, t: usize) {
        if self.triangles_gone == self.gone_triangles.len() {
            let cap = (self.triangles_gone * 2).max(16);
            self.gone_triangles.resize(cap, 0);
        }
        self.gone_triangles[self.triangles_gone] = t as i32;
        self.triangles_gone += 1;
    }

    pub fn revive(&mut self, e: usize) -> bool {
        if e >= self.edge_unborn.len() || !self.edge_unborn[e] {
            return false;
        }
        self.edge_unborn[e] = false;
        self.edge_dead[e] = false;
        if self.tri_use[e] == 0 {
            self.bare_edges += 1;
        }
        let (u, v) = (self.edge_u(e), self.edge_v(e));
        self.touch(u);
        self.touch(v);
        true
    }

    pub fn revive_triangle(&mut self, t: usize, body: &BodyDefinition) -> bool {
        if t >= self.tri_unborn.len() || !self.tri_unborn[t] {
            return false;
        }
        for k in 0..3 {
            let e = self.tri_edge[3 * t + k];
            if e >= 0 && self.edge_dead[e as usize] {
                return false;
            }
        }
        self.tri_unborn[t] = false;
        self.tri_alive[t] = true;
        self.triangle_revision += 1;
        self.live_triangle_count += 1;
        self.touch(body.tri_a[t]);
        self.touch(body.tri_b[t]);
        self.touch(body.tri_c[t]);
        for k in 0..3 {
            let e = self.tri_edge[3 * t + k];
            if e >= 0 {
                let eu = e as usize;
                let was = self.tri_use[eu];
                self.tri_use[eu] += 1;
                if was == 0 && !self.edge_dead[eu] {
                    self.bare_edges -= 1;
                }
            }
        }
        true
    }

    pub fn restore(&mut self, body: &BodyDefinition) {
        self.clear_dirty();
        self.edge_dead.fill(false);
        self.edge_unborn.fill(false);
        self.tri_unborn.fill(false);
        self.tri_alive.fill(true);
        self.triangle_revision += 1;
        self.inverted_ticks.fill(0);
        self.live_triangle_count = body.tri_count() as i32;
        self.triangles_gone = 0;
        self.tri_use.copy_from_slice(&self.use_init);
        self.bare_edges = 0;
        for e in 0..self.tri_use.len() {
            if self.tri_use[e] == 0 {
                self.bare_edges += 1;
            }
        }
    }

    pub fn kill(&mut self, e: usize, body: &BodyDefinition) -> bool {
        if self.edge_dead[e] {
            return false;
        }
        if self.tri_use[e] == 0 {
            self.bare_edges -= 1;
        }
        self.edge_dead[e] = true;
        let (u, v) = (self.edge_u(e), self.edge_v(e));
        self.touch(u);
        self.touch(v);
        for s in self.edge_tri_start[e]..self.edge_tri_start[e + 1] {
            let t = self.edge_tris[s as usize] as usize;
            self.kill_triangle(t, body);
        }
        true
    }

    pub fn kill_triangle(&mut self, t: usize, body: &BodyDefinition) -> bool {
        if !self.tri_alive[t] {
            return false;
        }
        self.tri_alive[t] = false;
        // Нерождённый (mark_unborn гасит ребро нового тела у неродившейся клетки) из рабочего списка не выбывает: клетка
        // родится, и он оживёт (compact_triangles его держит). В выбывшие его записывать нельзя: упаковка по месту
        // отметила бы его выброшенным, и перенумерация перед новым телом выбросила бы живой потом треугольник (Kotlin
        // 91491437, найдено повтором записи, когда упаковка после нового тела перестала быть полной).
        if !self.is_tri_unborn(t) {
            self.note_gone(t);
        }
        self.triangle_revision += 1;
        self.inverted_ticks[t] = 0;
        self.live_triangle_count -= 1;
        self.touch(body.tri_a[t]);
        self.touch(body.tri_b[t]);
        self.touch(body.tri_c[t]);
        for k in 0..3 {
            let e = self.tri_edge[3 * t + k];
            if e >= 0 {
                let eu = e as usize;
                self.tri_use[eu] -= 1;
                if self.tri_use[eu] == 0 && !self.edge_dead[eu] {
                    self.bare_edges += 1;
                }
            }
        }
        true
    }

    pub fn live_tri(&self, e: usize) -> i32 {
        for s in self.edge_tri_start[e]..self.edge_tri_start[e + 1] {
            let t = self.edge_tris[s as usize];
            if self.tri_alive[t as usize] {
                return t;
            }
        }
        -1
    }

    #[inline]
    pub fn edge_u(&self, e: usize) -> i32 {
        (self.edge_keys[e] as u64 >> 32) as i32
    }

    #[inline]
    pub fn edge_v(&self, e: usize) -> i32 {
        self.edge_keys[e] as i32
    }

    pub fn edge_of(&self, i: usize, j: i32) -> i32 {
        for s in self.vert_start[i]..self.vert_start[i + 1] {
            if self.vert_other[s as usize] == j {
                return self.vert_edge[s as usize];
            }
        }
        -1
    }

    /// УПЛОТНЕНИЕ МИРА НА МЕСТЕ (`compactFrom` Kotlin — кусками, 29.11.2026): рёбра, треугольники и строки вершин
    /// оставшихся тел сдвигаются кусками вниз (KeptRuns) в тех же массивах, номера частиц, рёбер и треугольников
    /// переводятся картами [p_new], [e_new], [t_new] (прежде частиц [old_n], треугольников [old_tri_count]), начала строк
    /// — по длинам прежних строк; рёбра связей описания — по [link_kept]. Итог тот же, что у прежнего поштучного
    /// заполнения новой топологии по описанию [body]: те же длины и
    /// значения, счётчики пересчитаны, учёт перемен с прошлой перестройки (`triangle_revision`, выбывшие треугольники,
    /// грязные вершины) — с нуля, как у новой. Прежний проход — с картой по каждому массиву в новые массивы — стоил на
    /// A21s (30k частиц) 25 мс, часть «топология» (замер 29.11 вечером). Места только уменьшаются (оставшиеся идут по
    /// порядку), поэтому сдвиг на месте ничего не затирает до чтения. Возвращает прежние начала строк вершин — их ждёт
    /// перенос поверхности (LocalSurface::compact_from).
    pub fn compact_in_place(
        &mut self,
        old_n: usize,
        old_tri_count: usize,
        body: &BodyDefinition,
        p_new: &[i32],
        e_new: &[i32],
        t_new: &[i32],
        link_kept: &[bool],
    ) -> Vec<i32> {
        let n = body.count();
        let tc = body.tri_count();

        // --- рёбра: ключ по новым номерам частиц, строка треугольников ребра — по прежним началам, значения кусками ---
        let er = KeptRuns::of_map(e_new, self.edge_count);
        let m = er.kept;
        let unborn_on = self.edge_unborn.len() >= self.edge_count;
        {
            let (keys, start, tris) = (&mut self.edge_keys, &mut self.edge_tri_start, &mut self.edge_tris);
            // Прежние начала [e] и [e + 1] читаются до записи места k + 1 ≤ e + 1 (при k = e значение то же).
            let mut dst = 0usize;
            for (f, t, l) in er.iter() {
                for j in 0..l {
                    let (e, k) = (f + j, t + j);
                    let old_key = keys[e];
                    let (u, v) = ((old_key as u64 >> 32) as i32, old_key as i32);
                    keys[k] = key(p_new[u as usize], p_new[v as usize]);
                    let (s0, s1) = (start[e] as usize, start[e + 1] as usize);
                    for s in s0..s1 {
                        tris[dst + (s - s0)] = t_new[tris[s] as usize];
                    }
                    dst += s1 - s0;
                    start[k + 1] = dst as i32;
                }
            }
            keys.truncate(m);
            start.truncate(m + 1);
            tris.truncate(dst);
        }
        er.move_in(&mut self.use_init);
        er.move_in(&mut self.tri_use);
        er.move_in(&mut self.edge_dead);
        self.use_init.truncate(m);
        self.tri_use.truncate(m);
        self.edge_dead.truncate(m);
        if unborn_on {
            er.move_in(&mut self.edge_unborn);
            self.edge_unborn.truncate(m);
        } else {
            self.edge_unborn.clear();
        }
        self.edge_count = m;

        // --- рёбра связей описания: по новым номерам рёбер ---
        {
            let le = &mut self.link_edge;
            let mut l = 0usize;
            for o in 0..link_kept.len() {
                if link_kept[o] {
                    le[l] = e_new[le[o] as usize];
                    l += 1;
                }
            }
            settle_tail(le, l, body.link_count());
        }

        // --- треугольники: три места на треугольник — углы покоя кусками, рёбра по новым номерам ---
        let tr = KeptRuns::of_map(t_new, old_tri_count);
        let tri_unborn_on = self.tri_unborn.len() >= old_tri_count;
        for (f, t, l) in tr.iter() {
            if f != t {
                self.rest_angles.copy_within(3 * f..3 * (f + l), 3 * t);
            }
            for j in 0..3 * l {
                let e = self.tri_edge[3 * f + j];
                self.tri_edge[3 * t + j] = if e < 0 { -1 } else { e_new[e as usize] };
            }
        }
        tr.move_in(&mut self.tri_alive);
        tr.move_in(&mut self.inverted_ticks);
        self.tri_edge.truncate(3 * tc);
        self.rest_angles.truncate(3 * tc);
        self.tri_alive.truncate(tc);
        self.inverted_ticks.truncate(tc);
        if tri_unborn_on {
            tr.move_in(&mut self.tri_unborn);
            self.tri_unborn.truncate(tc);
        } else {
            self.tri_unborn.clear();
        }

        // --- вершины: строки соседей и углов треугольников — по прежним началам, кусками вниз ---
        let vr = KeptRuns::of_map(p_new, old_n);
        let old_vs = std::mem::take(&mut self.vert_start);
        let mut vs = cap_vec(0i32, n + 1);
        {
            let (other, vedge) = (&mut self.vert_other, &mut self.vert_edge);
            let (vts, corners) = (&mut self.vertex_tri_start, &mut self.vertex_triangles);
            let (mut dst, mut cdst) = (0usize, 0usize);
            for (f, t, l) in vr.iter() {
                for j in 0..l {
                    let (i, k) = (f + j, t + j);
                    let (s0, s1) = (old_vs[i] as usize, old_vs[i + 1] as usize);
                    for s in s0..s1 {
                        other[dst + (s - s0)] = p_new[other[s] as usize];
                        vedge[dst + (s - s0)] = e_new[vedge[s] as usize];
                    }
                    dst += s1 - s0;
                    vs[k + 1] = dst as i32;
                    // Прежние начала углов [i] и [i + 1] — до записи места k + 1 ≤ i + 1, как у рёбер.
                    let (c0, c1) = (vts[i] as usize, vts[i + 1] as usize);
                    for s in c0..c1 {
                        let corner = corners[s];
                        corners[cdst + (s - c0)] = 3 * t_new[(corner / 3) as usize] + corner % 3;
                    }
                    cdst += c1 - c0;
                    vts[k + 1] = cdst as i32;
                }
            }
            other.truncate(dst);
            vedge.truncate(dst);
            corners.truncate(cdst);
            vts.truncate(n + 1);
        }
        self.vert_start = vs;

        self.live_triangle_count = 0;
        for k in 0..tc {
            if self.tri_alive[k] {
                self.live_triangle_count += 1;
            }
        }
        self.bare_edges = 0;
        for k in 0..m {
            if !self.edge_dead[k] && self.tri_use[k] == 0 {
                self.bare_edges += 1;
            }
        }
        self.dirty_vertices = cap_vec(0, n);
        self.dirty = cap_vec(false, n);
        self.dirty_count = 0;
        self.triangle_revision = 0;
        self.triangles_gone = 0;
        self.gone_triangles = Vec::new();
        old_vs
    }

    /// Состояние для снимка (`writeState`) в формате DataOutput.
    pub fn write_state(&self, out: &mut crate::snapshot::Out, body: &BodyDefinition) {
        out.booleans(&self.edge_dead[..self.edge_count]);
        out.ints(&self.tri_use[..self.edge_count]);
        out.booleans(&self.edge_unborn);
        out.booleans(&self.tri_alive[..body.tri_count()]);
        out.bytes(&self.inverted_ticks[..body.tri_count()]);
        out.booleans(&self.tri_unborn);
    }

    pub fn read_state(&mut self, input: &mut crate::snapshot::In, body: &BodyDefinition) {
        self.edge_dead = input.booleans(self.edge_count);
        self.tri_use = input.ints(self.edge_count);
        self.edge_unborn = input.booleans(0);
        self.tri_alive = input.booleans(body.tri_count());
        self.inverted_ticks = input.bytes(body.tri_count());
        self.tri_unborn = input.booleans(0);
        assert!(
            self.edge_dead.len() == self.edge_count && self.tri_alive.len() == body.tri_count(),
            "снимок не от этого описания"
        );
        self.live_triangle_count = 0;
        for t in 0..body.tri_count() {
            if self.tri_alive[t] {
                self.live_triangle_count += 1;
            }
        }
        self.bare_edges = 0;
        for e in 0..self.edge_count {
            if !self.edge_dead[e] && self.tri_use[e] == 0 {
                self.bare_edges += 1;
            }
        }
        self.clear_dirty();
    }
}

/// Угол грани при вершине [v] в позе покоя (`BakedTopology.angle`): всё во float, acos — StrictMath в double.
fn angle(body: &BodyDefinition, v: i32, p: i32, q: i32) -> f32 {
    let (v, p, q) = (v as usize, p as usize, q as usize);
    let ax = body.x[p] - body.x[v];
    let ay = body.y[p] - body.y[v];
    let bx = body.x[q] - body.x[v];
    let by = body.y[q] - body.y[v];
    let na = sqrtf(ax * ax + ay * ay);
    let nb = sqrtf(bx * bx + by * by);
    if na < 1e-12f32 || nb < 1e-12f32 {
        return 0.0;
    }
    strict_acos(coerce_inf((ax * bx + ay * by) / (na * nb), -1.0, 1.0) as f64) as f32
}
