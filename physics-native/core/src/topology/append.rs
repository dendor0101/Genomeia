//! Дописывание тела в живой мир и удаление тела — функции BodyState из `topology/BodyAppend.kt`, дословно (тот же
//! порядок пересборок, те же «копии с запасом» массивов: длина Vec здесь — длина массива Kotlin).
//!
//! Чего в Rust нет: `InternalMomentum` и `DistanceSweepOrder` (в тике игры не участвуют), `dbgSealMinR` (отладка).
//! `syncBoundaryArrays` — пустое место: в Rust читатели берут контур прямо из `local_boundary`. Ссылки касаний на
//! массивы хозяина (`noContact`, `group`, `organismOf`, `pressure`) в Rust — параметры (`ContactCtx`). Устаревшая
//! ссылка `lastInvMass` (длина массива до дописывания) с 29.11.2026 не нужна: её читала только `touchesStatic`, а
//! широкая фаза теперь перекладывает задетые вершины поштучно (касания: pending).

use crate::capacity::grow_particles;
use crate::contact_ctx;
use crate::contacts::{bake_rest_pairs, max_contact_radius};
use crate::damage::fracture::FractureOrientation;
use crate::definition::BodyDefinition;
use crate::jmath::sqrtf;
use crate::params::{CONTACT_SCALE, PROBE_ANGLE_EPS};
use crate::state::BodyState;
use crate::topology::components::LocalComponents;
use crate::topology::linked::LinkedPairs;

impl BodyState {
    /// `appendBody`: тело [def] — после прежних, без пересчёта прежних тел. [born] — какие клетки рождены (рост),
    /// [bone_on] — какие кости включены (мутация в кость).
    pub fn append_body(&mut self, def: &BodyDefinition, born: Option<&[bool]>, bone_on: Option<&[bool]>) {
        assert!(self.n > 0, "первое тело загружается load, дописывается — следующее");
        // Разбор времени по частям (dbg_append_ns, части DBG_APPEND_PARTS Kotlin) — только время, на логику не влияет.
        let mut lap_t = std::time::Instant::now();
        macro_rules! lap {
            ($k:expr) => {{
                let now = std::time::Instant::now();
                self.dbg_append_ns[$k] = now.duration_since(lap_t).as_nanos() as u64;
                lap_t = now;
            }};
        }
        // ЗАКОН НОВОГО ТЕЛА (01.12.2026, Kotlin 3327ab22; topology/deferred.rs): перенумерации перед новым телом нет —
        // мёртвые записи, отложенные упаковкой по месту, остаются на местах, тело дописывается за ними и пишет свои
        // значения по умолчанию (ниже). Часть разбора «перенумерация» (dbg_append_ns[0]) оставлена ради одинаковых номеров
        // частей у Kotlin и Rust — теперь она ~0.
        lap!(0);
        let n0 = self.n;
        let l0 = self.body.link_count();
        let t0 = self.body.tri_count();
        let bones0 = self.body.bone_clusters.len();
        let muscles0 = self.body.muscle_clusters.len();
        let lnk0 = self.lnk_count;
        let tri0 = self.tri_count;
        let con0 = self.con_count;
        // Описание мира — дописыванием на месте (append_def), без копии всего описания на каждое тело.
        self.body.append_def(def);
        self.n = self.body.count();
        let n = self.n;
        let lc = self.body.link_count();
        let tc = self.body.tri_count();
        lap!(1);

        // --- частицы ---
        self.grow_particle_arrays(n0);
        let mean_area = self.world_scale.expect("масштаб мира").mean_cell_area;
        for i in n0..n {
            self.px[i] = self.body.x[i];
            self.py[i] = self.body.y[i];
            let r = self.body.radius[i];
            let m = if mean_area > 0.0 { (r * r) / mean_area } else { 1.0 };
            self.rest_inv_mass[i] = if m > 1e-12f32 { 1.0f32 / m } else { 1.0 };
            self.inv_mass[i] = self.rest_inv_mass[i];
            self.match_weight[i] = 1.0;
            self.radius[i] = r;
            self.bone_of[i] = -1;
            self.bone_cluster_of[i] = -1;
            self.muscle_of[i] = -1;
        }
        if let Some(born) = born {
            assert!(born.len() == n - n0, "born — по клетке нового тела");
            for (k, &b) in born.iter().enumerate() {
                if !b {
                    let v = n0 + k;
                    self.cell_dead[v] = true;
                    self.cell_unborn[v] = true;
                    self.inv_mass[v] = 0.0;
                    self.match_weight[v] = 0.0;
                    self.prev_x[v] = self.px[v];
                    self.prev_y[v] = self.py[v];
                }
            }
        }
        lap!(2);

        // --- кости ---
        let mut new_bones: Vec<Vec<i32>> = Vec::new();
        for k in bones0..self.body.bone_clusters.len() {
            let ids = &self.body.bone_clusters[k];
            if ids.len() >= 3 {
                new_bones.push(ids.clone());
            } else {
                self.degenerate_bones += 1;
            }
        }
        let b0 = self.rigid_bones.len();
        for ids in new_bones {
            self.bone_rest_qx.push(vec![0.0; ids.len()]);
            self.bone_rest_qy.push(vec![0.0; ids.len()]);
            self.rigid_bones.push(ids);
        }
        let mut max_bone = self.bone_dx.len();
        for b in b0..self.rigid_bones.len() {
            let len = self.rigid_bones[b].len();
            for k in 0..len {
                let i = self.rigid_bones[b][k] as usize;
                self.bone_of[i] = b as i32;
                self.bone_cluster_of[i] = b as i32;
            }
            if len > max_bone {
                max_bone = len;
            }
        }
        if let Some(bone_on) = bone_on {
            assert!(bone_on.len() == n - n0, "boneOn — по клетке нового тела");
            for (k, &on) in bone_on.iter().enumerate() {
                if !on && self.bone_of[n0 + k] >= 0 {
                    self.bone_of[n0 + k] = -1;
                    self.match_weight[n0 + k] = 0.0;
                }
            }
        }
        for b in b0..self.rigid_bones.len() {
            self.rest_pose_of_born_bone(b);
        }
        if max_bone > self.bone_dx.len() {
            self.bone_dx = vec![0.0; max_bone];
            self.bone_dy = vec![0.0; max_bone];
        }

        // --- мышцы ---
        let m0 = muscles0;
        for m in m0..self.body.muscle_clusters.len() {
            for k in 0..self.body.muscle_clusters[m].len() {
                let i = self.body.muscle_clusters[m][k] as usize;
                self.muscle_of[i] = m as i32;
            }
        }
        self.grow_muscles(t0);
        let mc = self.body.muscle_clusters.len();
        self.muscle_activation.resize(mc, 0.0);
        self.muscle_scale_of.resize(mc, 0.0);
        self.muscle_scale_of[m0..mc].fill(1.0);
        self.muscle_target.resize(mc, 0.0);
        if self.muscle_activation_prev.len() == m0 {
            self.muscle_activation_prev.resize(mc, 0.0);
        }
        lap!(3);

        // --- топология ---
        self.baked.append(&self.body, n0, l0, t0);
        self.fracture = FractureOrientation::new(self.body.tri_count());
        lap!(4);
        let add_links = lc - l0;
        let lnk_cap = self.lnk_a.len() + add_links;
        self.lnk_a.resize(lnk_cap, 0);
        self.lnk_b.resize(lnk_cap, 0);
        self.lnk_edge.resize(lnk_cap, 0);
        for k in 0..add_links {
            self.lnk_a[lnk0 + k] = self.body.link_a[l0 + k];
            self.lnk_b[lnk0 + k] = self.body.link_b[l0 + k];
            self.lnk_edge[lnk0 + k] = self.baked.link_edge[l0 + k];
        }
        self.lnk_count = lnk0 + add_links;
        let add_tris = tc - t0;
        let tri_cap = self.tri_a.len() + add_tris;
        self.tri_a.resize(tri_cap, 0);
        self.tri_b.resize(tri_cap, 0);
        self.tri_c.resize(tri_cap, 0);
        self.tri_rest_area2.resize(tri_cap, 0.0);
        self.tri_id.resize(tri_cap, 0);
        self.tri_muscle.resize(tri_cap, 0);
        self.tri_inverted.resize(tri_cap, false);
        self.tri_cell_scale.resize(tri_cap, 0.0);
        self.tri_cell_scale[tri0..tri_cap].fill(1.0);
        self.tri_softness.resize(tri_cap, 0.0);
        self.tri_softness[tri0..tri_cap].fill(1.0);
        if !self.tri_hold.is_empty() {
            let cap = self.tri_hold.len().max(tri_cap);
            self.tri_hold.resize(cap, 0);
        }
        for k in 0..add_tris {
            let t = tri0 + k;
            self.tri_a[t] = self.body.tri_a[t0 + k];
            self.tri_b[t] = self.body.tri_b[t0 + k];
            self.tri_c[t] = self.body.tri_c[t0 + k];
            self.tri_rest_area2[t] = self.body.tri_rest_area2[t0 + k];
            self.tri_id[t] = (t0 + k) as i32;
            self.tri_muscle[t] = self.muscle_of_tri(self.tri_a[t], self.tri_b[t], self.tri_c[t]);
        }
        self.tri_count = tri0 + add_tris;
        // Выдержка пластики треугольников нового тела — 0 (закон нового тела 01.12.2026; прежде — от прежних хозяев мест).
        if self.tri_hold.len() > tri0 {
            let end = self.tri_count.min(self.tri_hold.len());
            self.tri_hold[tri0..end].fill(0);
        }

        // --- рабочие связи ---
        let con_cap = self.con_a.len() + add_links;
        self.con_a.resize(con_cap, 0);
        self.con_b.resize(con_cap, 0);
        self.con_rest.resize(con_cap, 0.0);
        self.con_muscle.resize(con_cap, 0);
        self.con_edge.resize(con_cap, 0);
        self.con_cell_scale.resize(con_cap, 0.0);
        self.con_cell_scale[con0..con_cap].fill(1.0);
        self.con_softness.resize(con_cap, 0.0);
        self.con_softness[con0..con_cap].fill(1.0);
        let mut c = con0;
        for k in lnk0..self.lnk_count {
            let i = self.lnk_a[k];
            let j = self.lnk_b[k];
            let (iu, ju) = (i as usize, j as usize);
            if self.bone_of[iu] != -1 && self.bone_of[iu] == self.bone_of[ju] {
                continue;
            }
            let dx = self.body.x[iu] - self.body.x[ju];
            let dy = self.body.y[iu] - self.body.y[ju];
            self.con_a[c] = i;
            self.con_b[c] = j;
            self.con_rest[c] = sqrtf(dx * dx + dy * dy);
            self.con_edge[c] = self.lnk_edge[k];
            self.con_muscle[c] = self.muscle_of_pair(i, j);
            c += 1;
        }
        self.con_count = c;
        self.link_torn.resize(con_cap, false);
        self.con_dead.resize(con_cap, false);
        self.con_boundary.resize(con_cap, false);
        self.con_tendon.resize(con_cap, false);
        if !self.con_hold.is_empty() {
            let cap = self.con_hold.len().max(con_cap);
            self.con_hold.resize(cap, 0);
        }
        // ЗНАЧЕНИЯ ПО УМОЛЧАНИЮ (закон нового тела 01.12.2026, Kotlin 3327ab22): выдержка пластики 0, возраст и цель
        // дорастания 0, волокно 1 («не посчитано», как у места, заведённого ensure_fiber_size). Короткие массивы (окно — по
        // числу связей описания) — в пределах своей длины: за ней запись и так читается со значением по умолчанию.
        fn fill_live<T: Copy>(a: &mut [T], from: usize, to: usize, v: T) {
            if a.len() > from {
                let end = to.min(a.len());
                a[from..end].fill(v);
            }
        }
        let cc = self.con_count;
        fill_live(&mut self.con_hold, con0, cc, 0);
        fill_live(&mut self.con_grow_age, con0, cc, 0);
        fill_live(&mut self.con_grow_target, con0, cc, 0.0);
        fill_live(&mut self.con_fiber_c2, con0, cc, 1.0);
        // copyOf(edgeCount) с -1 в новых: прежняя длина не больше edgeCount (рёбра только дописываются).
        self.con_of_edge.resize(self.baked.edge_count, -1);
        self.con_next_for_edge.resize(con_cap, 0);
        self.boundary_link_limits.grow(con_cap);
        for k in con0..self.con_count {
            let e = self.con_edge[k] as usize;
            self.con_dead[k] = false;
            self.link_torn[k] = false;
            self.con_next_for_edge[k] = self.con_of_edge[e];
            self.con_of_edge[e] = k as i32;
            self.con_boundary[k] = self.baked.tri_use[e] <= 1;
            self.con_tendon[k] = (self.muscle_of[self.con_a[k] as usize] >= 0) != (self.muscle_of[self.con_b[k] as usize] >= 0);
            if self.con_boundary[k] {
                self.boundary_link_limits.add(k as i32);
            }
        }
        lap!(5);

        // --- организмы и сон ---
        let org0 = self.organism_count;
        self.append_organisms(n0);
        self.sleep.append(n, &self.organism_of, n0, org0, self.organism_count);
        if born.is_some() {
            self.mark_unborn_edges(n0);
        }

        // --- свободные и зонды ---
        for i in n0..n {
            self.is_free[i] = true;
        }
        for k in lnk0..self.lnk_count {
            self.is_free[self.lnk_a[k] as usize] = false;
            self.is_free[self.lnk_b[k] as usize] = false;
        }
        // Kotlin: `2.0f * Math.PI - PROBE_ANGLE_EPS` — double, сравнение во double (как build_probes).
        let full = 2.0f64 * std::f64::consts::PI - PROBE_ANGLE_EPS as f64;
        // Углы — из топологии нового тела (rest_angles: 3 · номер треугольника описания + вершина), а не acos второй раз
        // (Kotlin 541f2639, 01.12.2026): та же формула и те же входы, что у angle_at, порядок сложения прежний — биты те же.
        for t in tri0..self.tri_count {
            let a = self.tri_a[t] as usize;
            let b = self.tri_b[t] as usize;
            let cc = self.tri_c[t] as usize;
            let corner = 3 * self.tri_id[t] as usize;
            self.probe_angle[a] += self.baked.rest_angle(corner);
            self.probe_angle[b] += self.baked.rest_angle(corner + 1);
            self.probe_angle[cc] += self.baked.rest_angle(corner + 2);
        }
        for i in n0..n {
            self.probe[i] = self.is_free[i] || (self.probe_angle[i] as f64) < full;
        }
        lap!(6);

        // --- пары покоя нового тела (в номерах тела) ---
        let add_n = n - n0;
        // Признак временного ребра — прежний из указателя и рёбра нового тела (без прохода по всем связям мира).
        let masked = self.temp_edge_mask_after_append(l0);
        let mut permanent = 0usize;
        for k in 0..add_links {
            if !self.body.is_temp_link(l0 + k) {
                permanent += 1;
            }
        }
        let mut local_a = vec![0i32; permanent];
        let mut local_b = vec![0i32; permanent];
        {
            let mut m = 0usize;
            for k in 0..add_links {
                if !self.body.is_temp_link(l0 + k) {
                    local_a[m] = self.body.link_a[l0 + k] - n0 as i32;
                    local_b[m] = self.body.link_b[l0 + k] - n0 as i32;
                    m += 1;
                }
            }
        }
        let local_x: Vec<f32> = (0..add_n).map(|it| self.body.x[n0 + it]).collect();
        let local_y: Vec<f32> = (0..add_n).map(|it| self.body.y[n0 + it]).collect();
        let local_r: Vec<f32> = (0..add_n).map(|it| self.radius[n0 + it]).collect();
        let mut lcount = 0usize;
        let mut local_con_a = vec![0i32; self.con_count - con0];
        let mut local_con_b = vec![0i32; self.con_count - con0];
        for k in con0..self.con_count {
            if masked && self.temp_edge[self.con_edge[k] as usize] {
                continue;
            }
            local_con_a[lcount] = self.con_a[k] - n0 as i32;
            local_con_b[lcount] = self.con_b[k] - n0 as i32;
            lcount += 1;
        }
        let local_linked = LinkedPairs::from(&local_con_a, &local_con_b, lcount);
        let max_r = max_contact_radius(
            add_n,
            &local_a,
            &local_b,
            permanent,
            &local_r,
            CONTACT_SCALE,
            &local_x,
            &local_y,
            self.cfg.contacts.contact_seal,
        );
        let add_pairs = bake_rest_pairs(add_n, &max_r, &local_x, &local_y, &local_linked);
        // Пары когда-либо связанных — сброс, как при уплотнении-переносе (шаг 3е; при новом теле — Kotlin 3b257b7e,
        // 01.12.2026): нужны только для запекания пар покоя, когда их нет (сборка касаний с нуля), а после первой сборки
        // касаний пары покоя есть всегда — новое тело запекает свои выше. Каноническая точка считает их заново.
        self.ever_linked = None;
        lap!(7);

        // --- поверхность и контур: только новые вершины ---
        // Где начинаются изгибы, створки и места контура нового тела (дописывание блоков, append_constraint_blocks).
        let (bend0, flap0, edge0) = (self.local_boundary.bend.count, self.local_boundary.flap.count, self.local_boundary.count);
        self.local_boundary.detach_blocks();
        self.local_surface.grow(n, &self.baked);
        self.local_boundary.grow(n, &self.baked);
        for v in n0..n {
            self.surface_update(v);
            self.boundary_update_vertex(v);
        }
        if born.is_some() {
            self.baked.clear_dirty();
        }
        lap!(8);
        // Заново, а не ростом: свежий нулевой массив в Rust почти бесплатен (память отдаётся лениво), а рост с
        // копированием — нет (замер 29.11 на A21s: «компоненты» 0.03 мс заново против 0.36 ростом).
        self.local_components = LocalComponents::new(n, self.organism_count as i32);
        lap!(9);

        // --- касания ---
        {
            // Своя ссылка на пары покоя — отпустить: тогда касания дописывают их на месте, без копии всех пар мира.
            self.rest_pairs = None;
            let ct = self.contacts.as_mut().expect("касания мира");
            ct.grow(n);
            let rest = ct.append_rest_pairs(&add_pairs, n0);
            self.rest_pairs = Some(rest);
        }
        {
            let ct = self.contacts.as_mut().unwrap();
            ct.attach_surface_grow(&self.local_surface, &self.baked.vert_start, n0);
        }
        let fresh: Vec<i32> = (n0..n).map(|v| v as i32).collect();
        if let Some(ct) = self.contacts.as_mut() {
            let ctx = contact_ctx!(self);
            ct.update_surface(&self.local_surface, &fresh, add_n, &ctx);
        }
        lap!(10);
        // Нули на всю длину, как у новых массивов прежде, но в прежнем выделении с запасом (без свежих страниц на весь мир).
        if self.contact_pressure.len() != n {
            self.contact_pressure.clear();
            grow_particles(&mut self.contact_pressure, n, 0.0);
        }
        if self.contact_pressure_n.len() != n {
            self.contact_pressure_n.clear();
            grow_particles(&mut self.contact_pressure_n, n, 0);
        }
        lap!(11);

        // --- блоки решателя: по новому телу (append_constraint_blocks), всегда ---
        // До нового закона (29.11.2026, «всё локально», Kotlin 91491437) при погибших с прошлой упаковки блоки собирались
        // заново на весь мир (полная сборка клала их записи в блоки снова, как у прежней раскладки), а ближайшая упаковка
        // шла полной, чтобы их снять. Погибших в блоках нет и так: их вынимают в момент гибели.
        if self.constraint_blocks.is_some() {
            self.append_constraint_blocks(n0, con0, tri0, b0, bend0, flap0, edge0);
            // Черновики воркеров — по числу наборов (швы сдвинулись), как после сборки.
            self.parallel = crate::solver::parallel::ParallelState::default();
        } else {
            self.initialize_constraint_blocks();
        }
        lap!(12);
        self.rebuild_temp_retire();
        self.structure_version = self.structure_version.wrapping_add(1);
        lap!(13);
        let _ = lap_t;
    }

    /// `growParticleArrays`: массивы на частицу — с копированием прежних (copyOf(n)).
    fn grow_particle_arrays(&mut self, n0: usize) {
        let n = self.n;
        grow_particles(&mut self.cell_dead, n, false);
        grow_particles(&mut self.cell_unborn, n, false);
        grow_particles(&mut self.cell_scale, n, 0.0);
        self.cell_scale[n0..n].fill(1.0);
        grow_particles(&mut self.cell_scale_target, n, 0.0);
        self.cell_scale_target[n0..n].fill(1.0);
        grow_particles(&mut self.cell_softness, n, 0.0);
        self.cell_softness[n0..n].fill(1.0);
        grow_particles(&mut self.cell_fiber_x, n, 0.0);
        grow_particles(&mut self.cell_fiber_y, n, 0.0);
        grow_particles(&mut self.cell_no_contact, n, false);
        grow_particles(&mut self.cell_group, n, 0);
        grow_particles(&mut self.cell_grip, n, 0.0);
        grow_particles(&mut self.cell_home_compliance, n, 0.0);
        grow_particles(&mut self.cell_home_x, n, 0.0);
        grow_particles(&mut self.cell_home_y, n, 0.0);
        grow_particles(&mut self.drag_scale, n, 0.0);
        self.drag_scale[n0..n].fill(1.0);
        grow_particles(&mut self.px, n, 0.0);
        grow_particles(&mut self.py, n, 0.0);
        grow_particles(&mut self.prev_x, n, 0.0);
        grow_particles(&mut self.prev_y, n, 0.0);
        grow_particles(&mut self.vx, n, 0.0);
        grow_particles(&mut self.vy, n, 0.0);
        grow_particles(&mut self.inv_mass, n, 0.0);
        grow_particles(&mut self.rest_inv_mass, n, 0.0);
        grow_particles(&mut self.match_weight, n, 0.0);
        grow_particles(&mut self.in_contact, n, false);
        grow_particles(&mut self.bone_of, n, 0);
        grow_particles(&mut self.bone_cluster_of, n, 0);
        grow_particles(&mut self.muscle_of, n, 0);
        grow_particles(&mut self.radius, n, 0.0);
        grow_particles(&mut self.is_free, n, false);
        grow_particles(&mut self.probe, n, false);
        grow_particles(&mut self.probe_angle, n, 0.0);
        grow_particles(&mut self.crushed_cell, n, false);
        if self.trap_ticks.len() == n0 {
            grow_particles(&mut self.trap_ticks, n, 0);
        }
        if self.trap_org.len() == n0 {
            grow_particles(&mut self.trap_org, n, -1);
        }
        if self.fold_ticks.len() == n0 {
            grow_particles(&mut self.fold_ticks, n, 0);
        }
        if self.sleep_anchor_x.len() >= n0 {
            grow_particles(&mut self.sleep_anchor_x, n, 0.0);
            grow_particles(&mut self.sleep_anchor_y, n, 0.0);
            grow_particles(&mut self.org_sleep_drift2, n, 0.0);
        }
        grow_particles(&mut self.organism_of, n, 0);
        // Очередь обхода — черновик (пишется до чтения): с запасом и без копии прежней (01.12.2026: рост с копией после
        // уплотнения — A21s 100k +0.3 мс к вызову).
        crate::capacity::fit_scratch(&mut self.org_queue, n, 0);
        if self.org_prev.len() >= n0 {
            grow_particles(&mut self.org_prev, n, 0);
            grow_particles(&mut self.org_seed, n, 0);
        }
        grow_particles(&mut self.organism_size, n, 0);
        grow_particles(&mut self.organism_mass, n, 0.0);
        grow_particles(&mut self.flow_vx, n, 0.0);
        grow_particles(&mut self.flow_vy, n, 0.0);
        grow_particles(&mut self.com_acc_x, n, 0.0);
        grow_particles(&mut self.com_acc_y, n, 0.0);
        if self.org_flow_x.len() >= n0 {
            grow_particles(&mut self.org_flow_x, n, 0.0);
            grow_particles(&mut self.org_flow_y, n, 0.0);
        }
    }

    /// `appendOrganisms`: компоненты нового тела — новыми номерами после прежних.
    fn append_organisms(&mut self, n0: usize) {
        let n = self.n;
        self.organism_of[n0..n].fill(-1);
        let mut comp = self.organism_count;
        for s in n0..n {
            if self.organism_of[s] != -1 {
                continue;
            }
            let mut head = 0usize;
            let mut tail = 0usize;
            self.organism_of[s] = comp as i32;
            self.org_queue[tail] = s as i32;
            tail += 1;
            while head < tail {
                let v = self.org_queue[head] as usize;
                head += 1;
                for k in self.baked.vert_start[v]..self.baked.vert_start[v + 1] {
                    let k = k as usize;
                    if self.baked.edge_dead[self.baked.vert_edge[k] as usize] {
                        continue;
                    }
                    let u = self.baked.vert_other[k] as usize;
                    if self.organism_of[u] == -1 {
                        self.organism_of[u] = comp as i32;
                        self.org_queue[tail] = u as i32;
                        tail += 1;
                    }
                }
            }
            self.organism_size[comp] = 0;
            self.organism_mass[comp] = 0.0;
            self.flow_vx[comp] = 0.0;
            self.flow_vy[comp] = 0.0;
            self.com_acc_x[comp] = 0.0;
            self.com_acc_y[comp] = 0.0;
            comp += 1;
        }
        for i in n0..n {
            if !self.cell_dead[i] {
                self.organism_size[self.organism_of[i] as usize] += 1;
            }
        }
        for i in n0..n {
            if !self.cell_dead[i] && self.rest_inv_mass[i] > 0.0 {
                self.organism_mass[self.organism_of[i] as usize] += 1.0f32 / self.rest_inv_mass[i];
            }
        }
        self.organism_count = comp;
    }

    /// `removeBody`: гибель тела на месте, без пересчёта мира; частицы остаются до уплотнения.
    pub fn remove_body(&mut self, first: usize, count: usize) {
        let end = first + count;
        if self.drag_id >= first as i32 && self.drag_id < end as i32 {
            self.match_weight[self.drag_id as usize] = 1.0;
            self.drag_id = -1;
        }
        for v in first..end {
            if self.cell_dead[v] {
                continue;
            }
            self.cell_dead[v] = true;
            self.dead_count += 1;
            self.vx[v] = 0.0;
            self.vy[v] = 0.0;
            self.inv_mass[v] = 0.0;
            LocalComponents::remove_cell(v, &self.organism_of, &mut self.organism_size, &mut self.organism_mass, &self.rest_inv_mass);
        }
        for v in first..end {
            self.cell_unborn[v] = false;
            let mut s = self.baked.vert_start[v];
            while s < self.baked.vert_start[v + 1] {
                let e = self.baked.vert_edge[s as usize] as usize;
                s += 1;
                if self.baked.is_unborn(e) {
                    self.retire_unborn_edge(e, false);
                    continue;
                }
                self.kill_edge(e, false, false);
            }
        }
        if let Some(ct) = self.contacts.as_mut() {
            for v in first..end {
                ct.drop_from_contacts(v);
            }
        }
        self.refresh_surface();
        // Клетка без связей выходит из касаний сама, как в kill_incident_edges: refresh_surface пересчитывает только концы
        // погашенных рёбер, а одинокая (зигота до деления) оставалась мёртвой «неподвижной» вершиной, убивавшей всё, что её
        // коснётся (отчёт 61e470b2df3a, 07.12.2026). Подробно — BodyAppend.kt, removeBody.
        for v in first..end {
            if !self.local_surface.active[v] {
                continue;
            }
            self.surface_update(v);
            if let Some(ct) = self.contacts.as_mut() {
                let ctx = contact_ctx!(self);
                let one = [v as i32];
                ct.update_surface(&self.local_surface, &one, 1, &ctx);
            }
        }
        self.structure_version = self.structure_version.wrapping_add(1);
    }
}
