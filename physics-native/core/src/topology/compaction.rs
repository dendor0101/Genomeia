//! Уплотнение мира — функции BodyState из `topology/WorldCompaction.kt`, дословно: удалённые частицы выбрасываются,
//! остальные сдвигаются вниз с сохранением порядка; рёбра, треугольники, мышцы, кости и организмы перенумеровываются
//! по картам; производное (поверхность, контур, касания, блоки) собирается заново, как при загрузке.
//!
//! Чего в Rust нет: отладочные массивы стенда (`dbgOnly`, `dbgSnap*`, `watchCell`, ловушка `trapCrash*`),
//! `InternalMomentum`, `DistanceSweepOrder`. Замер времени по частям (`lap`, `subLap`) — те же места, что у Kotlin.
//!
//! Массивы частиц, организмов и рабочие списки сдвигаются кусками на месте (KeptRuns, как у Kotlin с 29.11), а не
//! переписываются поштучно в новые массивы: итог тот же, длины те же (у списков — по описанию, хвост — нули).
//!
//! УПЛОТНЕНИЕ ПЕРЕНОСОМ (закон «всё локально», шаг 3, Kotlin d4809ac7…ef5e72e5, 30.11.2026): производное не собирается
//! заново, а переезжает — блоки решателя с раскраской (solver/block_transfer.rs), контур в порядке сборки с нуля
//! (LocalBoundaryConstraints::compact_from), множители, мягкость, волокно, граница и сухожилие — со своими записями,
//! компоненты организмов переживают уплотнение, общий список пределов — перенумерацией и отбором. Запись снимка
//! (`canonical`) — прежним путём полной сборки: «известная точка», как у прочитанного снимка.

use std::sync::Arc;

use crate::capacity::cap_vec;
use crate::contacts::{ContactTopology, RestPairs};
use crate::damage::fracture::FractureOrientation;
use crate::definition::BodyDefinition;
use crate::params::{CONTACT_SCALE, PROBE_ANGLE_EPS};
use crate::solver::block_transfer::CompactMaps;
use crate::solver::blocks::ConstraintBlocks;
use crate::state::BodyState;
use crate::topology::boundary::LocalBoundaryConstraints;
use crate::topology::components::LocalComponents;
use crate::topology::kept_runs::{settle_tail, settle_tail_with, KeptRuns};
use crate::topology::linked::LinkedPairs;
use crate::topology::surface::LocalSurface;

/// `numbering`: новые номера оставшихся подряд, -1 у выброшенных.
fn numbering(kept: &[bool]) -> Vec<i32> {
    let mut k = 0i32;
    kept.iter()
        .map(|&on| {
            if on {
                k += 1;
                k - 1
            } else {
                -1
            }
        })
        .collect()
}

/// `pick`: элементы [a] с номерами 0..min(count, a.len()) — на места `map[i]` массива длины [cap]. Массив — с запасом
/// ёмкости (crate::capacity): следующее новое тело дописывается в него без нового выделения.
fn pick<T: crate::capacity::Elem + Default>(a: &[T], map: &[i32], count: usize, cap: usize) -> Vec<T> {
    let mut r = cap_vec(T::default(), cap);
    for i in 0..count.min(a.len()) {
        let j = map[i];
        if j >= 0 {
            r[j as usize] = a[i];
        }
    }
    r
}

/// `p(a)` уплотнения: массив на частицу — оставшиеся частицы кусками на место ([runs], KeptRuns), длина n_new, ёмкость
/// прежняя (следующее тело дописывается без нового выделения); короче мира (ещё не заведён) — как есть. Итог тот же,
/// что у поштучного `pick` с картой частиц. Новые массивы, заполненные кусками (как у Kotlin), проверены 29.11 на A21s:
/// уплотнение 129.6 → 136.7 мс, шаг без событий после него 32.0 → 33.1 — хуже по обоим.
fn per_particle<T: Copy>(a: &mut Vec<T>, runs: &KeptRuns, n_old: usize, n_new: usize) {
    if a.len() < n_old {
        return;
    }
    runs.move_in(a);
    a.truncate(n_new);
}

/// То же для номеров: значение переводится картой [values] (отрицательные — как есть), как у поштучного `pick` номеров.
fn per_particle_ids(a: &mut Vec<i32>, runs: &KeptRuns, n_old: usize, n_new: usize, values: Option<&[i32]>) {
    if a.len() < n_old {
        return;
    }
    runs.move_in(a);
    a.truncate(n_new);
    if let Some(vals) = values {
        for v in a.iter_mut() {
            if *v >= 0 {
                *v = vals[*v as usize];
            }
        }
    }
}

/// Массив на организм (длина — по числу частиц, как при загрузке): оставшиеся организмы кусками на место ([runs] по
/// карте организмов), хвост до [n_new] — значение по умолчанию; итог тот же, что `pick(a, o_new, org_count, n_new)`.
fn per_organism<T: crate::capacity::Elem + Default>(a: &mut Vec<T>, runs: &KeptRuns, o_new: &[i32], org_count: usize, n_new: usize) {
    if a.len() < org_count {
        *a = pick(a, o_new, org_count, n_new);
        return;
    }
    runs.move_in(a);
    settle_tail(a, runs.kept, n_new);
}

/// `BodyDefinition.keep`: описание без удалённых частиц, связей, треугольников, костей и мышц — на месте, в массивах
/// прежнего описания [d] (оно больше не нужно): частицы — кусками [pruns], связи и треугольники — кусками по
/// [link_kept] и [tri_kept] с новыми номерами частиц, ёмкость прежняя (новое тело дописывается без копии всего,
/// append_def). Прежде — новое описание сбором по спискам оставшихся; итог тот же (длины, значения, порядок).
fn keep_definition(
    mut d: BodyDefinition,
    removed: &[bool],
    pruns: &KeptRuns,
    p_new: &[i32],
    n_new: usize,
    link_kept: &[bool],
    tri_kept: &[bool],
    muscle_kept: &[bool],
) -> BodyDefinition {
    let links: Vec<usize> = if d.has_temp_links() { (0..d.link_count()).filter(|&l| link_kept[l]).collect() } else { Vec::new() };
    let remap = |c: &Vec<i32>| -> Vec<i32> { c.iter().map(|&v| p_new[v as usize]).collect() };
    let bones: Vec<Vec<i32>> = d.bone_clusters.iter().filter(|c| !c.is_empty() && !removed[c[0] as usize]).map(remap).collect();
    let muscles: Vec<Vec<i32>> = (0..d.muscle_clusters.len()).filter(|&m| muscle_kept[m]).map(|m| remap(&d.muscle_clusters[m])).collect();
    let mut retire_start: Vec<i32> = Vec::new();
    let mut retire_cells: Vec<i32> = Vec::new();
    if d.has_temp_links() {
        retire_start = vec![0; links.len() + 1];
        let mut cells: Vec<i32> = Vec::new();
        for (k, &l) in links.iter().enumerate() {
            for s in d.link_retire_start[l]..d.link_retire_start[l + 1] {
                let s = s as usize;
                let c = p_new[d.link_retire_cells[2 * s] as usize];
                let p0 = d.link_retire_cells[2 * s + 1];
                let p = if p0 < 0 { -1 } else { p_new[p0 as usize] };
                if c >= 0 && (p0 < 0 || p >= 0) {
                    cells.push(c);
                    cells.push(p);
                }
            }
            retire_start[k + 1] = (cells.len() / 2) as i32;
        }
        retire_cells = cells;
        if retire_cells.is_empty() {
            retire_start = Vec::new();
        }
    }
    // Частицы, связи, треугольники — кусками на месте (KeptRuns).
    for a in [&mut d.x, &mut d.y, &mut d.radius] {
        pruns.move_in(a);
        a.truncate(n_new);
    }
    for a in [&mut d.is_bone, &mut d.is_muscle] {
        pruns.move_in(a);
        a.truncate(n_new);
    }
    let lr = KeptRuns::of_pred(link_kept.len(), |l| link_kept[l]);
    for a in [&mut d.link_a, &mut d.link_b] {
        lr.move_mapped(a, p_new);
        a.truncate(lr.kept);
    }
    let tr = KeptRuns::of_pred(tri_kept.len(), |t| tri_kept[t]);
    for a in [&mut d.tri_a, &mut d.tri_b, &mut d.tri_c] {
        tr.move_mapped(a, p_new);
        a.truncate(tr.kept);
    }
    tr.move_in(&mut d.tri_rest_area2);
    d.tri_rest_area2.truncate(tr.kept);
    BodyDefinition {
        bone_clusters: bones,
        muscle_clusters: muscles,
        link_retire_start: retire_start,
        link_retire_cells: retire_cells,
        ..d
    }
}

/// `RestPairs.keep` НА МЕСТЕ (шаг 3д «без пересборок мира», Kotlin 92423685, 30.11.2026): пары сдвигаются вниз в тех же
/// массивах — место пары только уменьшается, а проход идёт по возрастанию, поэтому каждое место прочитано до записи;
/// длины — по оставшимся, как у [keep_rest_pairs]. Новыми заводились пять массивов на все пары мира (~6 на частицу).
fn keep_rest_pairs_in_place(rp: &mut RestPairs, p_new: &[i32], n_new: usize) {
    let n_old = rp.start.len() - 1;
    let total_old = rp.other.len();
    let mut s_new = vec![-1i32; total_old];
    let mut st = vec![0i32; n_new + 1];
    let mut total = 0i32;
    for i in 0..n_old {
        let j = p_new[i];
        if j < 0 {
            continue;
        }
        for s in rp.start[i]..rp.start[i + 1] {
            let s = s as usize;
            if p_new[rp.other[s] as usize] >= 0 {
                s_new[s] = total;
                total += 1;
            }
        }
        st[j as usize + 1] = total;
    }
    for s in 0..total_old {
        let k = s_new[s];
        if k < 0 {
            continue;
        }
        let k = k as usize;
        rp.other[k] = p_new[rp.other[s] as usize];
        rp.mirror[k] = s_new[rp.mirror[s] as usize];
        rp.d2[k] = rp.d2[s];
        rp.dist[k] = rp.dist[s];
        rp.ever[k] = rp.ever[s];
    }
    let total = total as usize;
    rp.other.truncate(total);
    rp.mirror.truncate(total);
    rp.d2.truncate(total);
    rp.dist.truncate(total);
    rp.ever.truncate(total);
    rp.start.truncate(n_new + 1);
    rp.start.copy_from_slice(&st);
}

/// `RestPairs.keep`: пары покоя без удалённых частиц, в новых номерах.
fn keep_rest_pairs(rp: &RestPairs, p_new: &[i32], n_new: usize) -> RestPairs {
    let n_old = rp.start.len() - 1;
    let mut s_new = vec![-1i32; rp.other.len()];
    let mut st = cap_vec(0i32, n_new + 1);
    let mut total = 0i32;
    for i in 0..n_old {
        let j = p_new[i];
        if j < 0 {
            continue;
        }
        for s in rp.start[i]..rp.start[i + 1] {
            let s = s as usize;
            if p_new[rp.other[s] as usize] >= 0 {
                s_new[s] = total;
                total += 1;
            }
        }
        st[j as usize + 1] = total;
    }
    let total = total as usize;
    // С запасом ёмкости: пары покоя нового тела дописываются на месте (append_rest_pairs).
    let mut o = cap_vec(0i32, total);
    let mut mi = cap_vec(0i32, total);
    let mut dd = cap_vec(0.0f32, total);
    let mut di = cap_vec(0.0f32, total);
    let mut ev = cap_vec(false, total);
    for s in 0..rp.other.len() {
        let k = s_new[s];
        if k < 0 {
            continue;
        }
        let k = k as usize;
        o[k] = p_new[rp.other[s] as usize];
        mi[k] = s_new[rp.mirror[s] as usize];
        dd[k] = rp.d2[s];
        di[k] = rp.dist[s];
        ev[k] = rp.ever[s];
    }
    RestPairs { start: st, other: o, mirror: mi, d2: dd, dist: di, ever: ev }
}

impl BodyState {
    /// `compactWorld`: выбросить частицы [removed] (по частице мира) и всё, что на них держится. [canonical] — производное
    /// полной сборкой, как при загрузке снимка (запись снимка); иначе (удаление тел, закон «всё локально» с 30.11.2026)
    /// оно переезжает (solver/block_transfer.rs).
    pub fn compact_world(&mut self, removed: &[bool], canonical: bool) {
        // Разбор времени по частям (dbg_compact_ns, dbg_compact_sub_ns; те же места, что lap и subLap у Kotlin) — только
        // время, на логику не влияет.
        self.dbg_lap_t = crate::lap::now_ns();
        if self.tears_pending {
            self.rebuild_timed();
        }
        self.split_dirty_bones();
        // Блоки — в прежних номерах до самого переноса (oldBlocks Kotlin): дальше их никто не правит, номера списков уже
        // новые. Запись снимка собирает их заново.
        let old_blocks: Option<ConstraintBlocks> = self.constraint_blocks.take().filter(|_| !canonical);
        self.compact_lap(0);
        let n_old = self.n;
        assert!(removed.len() >= n_old, "removed — по частице мира");
        let old = std::mem::take(&mut self.body);
        // Связей прежнего описания: у Kotlin описание мира до конца рабочих списков ещё прежнее (ensureFiberSize).
        let old_link_count = old.link_count();
        let mut p_new = vec![0i32; n_old];
        let mut n_new = 0usize;
        for i in 0..n_old {
            p_new[i] = if removed[i] {
                -1
            } else {
                n_new += 1;
                (n_new - 1) as i32
            };
        }
        let link_kept: Vec<bool> = (0..old.link_count()).map(|l| !removed[old.link_a[l] as usize]).collect();
        let tri_kept: Vec<bool> = (0..old.tri_count()).map(|t| !removed[old.tri_a[t] as usize]).collect();
        let t_new = numbering(&tri_kept);
        let edge_kept: Vec<bool> = (0..self.baked.edge_count).map(|e| !removed[self.baked.edge_u(e) as usize]).collect();
        let e_new = numbering(&edge_kept);
        let muscle_kept: Vec<bool> =
            old.muscle_clusters.iter().map(|c| !c.is_empty() && !removed[c[0] as usize]).collect();
        let m_new = numbering(&muscle_kept);
        let bone_kept: Vec<bool> = self.rigid_bones.iter().map(|c| !c.is_empty() && !removed[c[0] as usize]).collect();
        let b_new = numbering(&bone_kept);
        let org_count = self.organism_count;
        let mut org_kept = vec![true; org_count];
        for i in 0..n_old {
            if removed[i] {
                let o = self.organism_of[i];
                if o >= 0 && (o as usize) < org_count {
                    org_kept[o as usize] = false;
                }
            }
        }
        let o_new = numbering(&org_kept);
        let org_new_count = o_new.iter().filter(|&&v| v >= 0).count();
        // Куски оставшихся частиц — одни на описание и массивы на частицу.
        let pruns = KeptRuns::of_map(&p_new, n_old);
        let (old_tri_count, old_muscles) = (old.tri_count(), old.muscle_clusters.len());
        let def = keep_definition(old, removed, &pruns, &p_new, n_new, &link_kept, &tri_kept, &muscle_kept);
        self.compact_lap(1);
        self.sub_lap(None);

        // --- массивы на частицу: кусками на месте (KeptRuns) ---
        let (pn, no, nn) = (&pruns, n_old, n_new);
        per_particle(&mut self.cell_dead, pn, no, nn);
        per_particle(&mut self.cell_unborn, pn, no, nn);
        per_particle(&mut self.cell_scale, pn, no, nn);
        per_particle(&mut self.cell_scale_target, pn, no, nn);
        per_particle(&mut self.drag_scale, pn, no, nn);
        // Действующие множители клеток (производное шага мышц) — с клетками, точно по n, как их держит
        // recompute_cell_scales; источник — сосед того же тела, номер переводится. Закон «всё локально» (30.11.2026):
        // уплотнение множители не пересчитывает; запись снимка (canonical) пересчитывает, как прежде. Массивы не по числу
        // частиц — мир ждёт полного пересчёта (новое тело до шага, advance_cell_scales): ждёт и дальше — пустые, а не
        // прежние, длина которых могла бы случайно совпасть с новым n.
        if !canonical {
            if self.cell_scale_eff.len() == n_old && self.cell_scale_src.len() == n_old {
                per_particle(&mut self.cell_scale_eff, pn, no, nn);
                per_particle_ids(&mut self.cell_scale_src, pn, no, nn, Some(&p_new));
            } else {
                self.cell_scale_eff = Vec::new();
                self.cell_scale_src = Vec::new();
            }
        }
        per_particle(&mut self.cell_softness, pn, no, nn);
        per_particle(&mut self.cell_no_contact, pn, no, nn);
        per_particle_ids(&mut self.cell_group, pn, no, nn, None);
        per_particle(&mut self.cell_fiber_x, pn, no, nn);
        per_particle(&mut self.cell_fiber_y, pn, no, nn);
        per_particle(&mut self.cell_grip, pn, no, nn);
        self.grips_dirty = true;
        per_particle(&mut self.cell_home_compliance, pn, no, nn);
        per_particle(&mut self.cell_home_x, pn, no, nn);
        per_particle(&mut self.cell_home_y, pn, no, nn);
        per_particle(&mut self.px, pn, no, nn);
        per_particle(&mut self.py, pn, no, nn);
        per_particle(&mut self.prev_x, pn, no, nn);
        per_particle(&mut self.prev_y, pn, no, nn);
        per_particle(&mut self.vx, pn, no, nn);
        per_particle(&mut self.vy, pn, no, nn);
        per_particle(&mut self.inv_mass, pn, no, nn);
        per_particle(&mut self.rest_inv_mass, pn, no, nn);
        per_particle(&mut self.match_weight, pn, no, nn);
        per_particle(&mut self.in_contact, pn, no, nn);
        per_particle(&mut self.radius, pn, no, nn);
        per_particle(&mut self.is_free, pn, no, nn);
        per_particle(&mut self.probe, pn, no, nn);
        per_particle(&mut self.probe_angle, pn, no, nn);
        per_particle(&mut self.crushed_cell, pn, no, nn);
        per_particle_ids(&mut self.bone_of, pn, no, nn, Some(&b_new));
        per_particle_ids(&mut self.bone_cluster_of, pn, no, nn, Some(&b_new));
        per_particle_ids(&mut self.muscle_of, pn, no, nn, Some(&m_new));
        per_particle_ids(&mut self.organism_of, pn, no, nn, Some(&o_new));
        per_particle_ids(&mut self.trap_ticks, pn, no, nn, None);
        per_particle_ids(&mut self.trap_org, pn, no, nn, Some(&o_new));
        per_particle_ids(&mut self.fold_ticks, pn, no, nn, None);
        per_particle(&mut self.sleep_anchor_x, pn, no, nn);
        per_particle(&mut self.sleep_anchor_y, pn, no, nn);
        per_particle(&mut self.tick_jitter_x, pn, no, nn);
        per_particle(&mut self.tick_jitter_y, pn, no, nn);
        per_particle(&mut self.contact_pressure, pn, no, nn);
        per_particle_ids(&mut self.contact_pressure_n, pn, no, nn, None);
        self.org_queue = vec![0; n_new];
        if self.drag_id >= 0 {
            self.drag_id = p_new[self.drag_id as usize];
        }
        self.remap_joints(&p_new);

        // --- организмы ---
        let oruns = KeptRuns::of_map(&o_new, org_count);
        per_organism(&mut self.organism_size, &oruns, &o_new, org_count, n_new);
        per_organism(&mut self.organism_mass, &oruns, &o_new, org_count, n_new);
        per_organism(&mut self.flow_vx, &oruns, &o_new, org_count, n_new);
        per_organism(&mut self.flow_vy, &oruns, &o_new, org_count, n_new);
        if self.org_sleep_drift2.len() >= org_count {
            per_organism(&mut self.org_sleep_drift2, &oruns, &o_new, org_count, n_new);
        }
        self.com_acc_x = cap_vec(0.0, n_new);
        self.com_acc_y = cap_vec(0.0, n_new);
        if !self.org_prev.is_empty() {
            self.org_prev = cap_vec(0, n_new);
            self.org_seed = cap_vec(0, n_new);
        }
        if !self.org_flow_x.is_empty() {
            self.org_flow_x = cap_vec(0.0, n_new);
            self.org_flow_y = cap_vec(0.0, n_new);
        }
        self.organism_count = org_new_count;

        // --- кости и мышцы ---
        let mut bones: Vec<Vec<i32>> = Vec::new();
        let mut qx: Vec<Vec<f32>> = Vec::new();
        let mut qy: Vec<Vec<f32>> = Vec::new();
        for b in 0..self.rigid_bones.len() {
            if bone_kept[b] {
                bones.push(self.rigid_bones[b].iter().map(|&v| p_new[v as usize]).collect());
                qx.push(std::mem::take(&mut self.bone_rest_qx[b]));
                qy.push(std::mem::take(&mut self.bone_rest_qy[b]));
            }
        }
        self.rigid_bones = bones;
        self.bone_rest_qx = qx;
        self.bone_rest_qy = qy;
        self.degenerate_bones = def.bone_clusters.iter().filter(|c| c.len() < 3).count() as i32;
        let mc = old_muscles;
        let mc_new = def.muscle_clusters.len();
        self.muscle_activation = pick(&self.muscle_activation, &m_new, mc, mc_new);
        self.muscle_target = pick(&self.muscle_target, &m_new, mc, mc_new);
        let short = self.muscle_scale_of.len() < mc;
        self.muscle_scale_of = pick(&self.muscle_scale_of, &m_new, mc, mc_new);
        if short {
            self.muscle_scale_of.fill(1.0);
        }
        if self.muscle_activation_prev.len() >= mc {
            self.muscle_activation_prev = pick(&self.muscle_activation_prev, &m_new, mc, mc_new);
        }

        // --- связи, рабочие связи, треугольники ---
        self.sub_lap(Some(0));
        self.compact_links(&p_new, &e_new, def.link_count());
        let (con_old, tri_old) = (self.con_count, self.tri_count);
        let con_runs = self.compact_constraints(&p_new, &e_new, &m_new, def.link_count(), old_link_count, old_tri_count);
        let tri_runs = self.compact_triangle_list(&p_new, &t_new, &m_new, def.tri_count());
        // Карты номеров рабочих списков — для переноса блоков (CompactMaps.conNew/triNew Kotlin).
        let (con_new, tri_new) =
            if old_blocks.is_some() { (con_runs.map_into(con_old), tri_runs.map_into(tri_old)) } else { (Vec::new(), Vec::new()) };
        // Мёртвые записи, оставленные упаковкой по месту, выброшены фильтрами выше: списки — как после полной упаковки.
        // Пометки link_torn и tri_inverted переехали значениями; их списки — по ним (rebuild_after_tear).
        self.clear_deferred_packing();
        self.collect_torn_marks();
        if !self.tri_grow_target.is_empty() {
            let count = old_tri_count.min(self.tri_grow_target.len());
            self.tri_grow_target = pick(&self.tri_grow_target, &t_new, count, def.tri_count());
        }
        // Волокно треугольников — по постоянному номеру: номера переводятся сдвигом вниз на месте (номера только
        // уменьшаются), хвост — «без волокна», как у ещё не посчитанных (закон «всё локально», 30.11.2026; канонический
        // путь пересчитает). Длина прежняя — как у Kotlin.
        if !canonical && !self.tri_fiber_by_id.is_empty() {
            let a = &mut self.tri_fiber_by_id;
            let m0 = a.len().min(old_tri_count);
            for id in 0..m0 {
                let t2 = t_new[id];
                if t2 >= 0 {
                    a[t2 as usize] = a[id];
                }
            }
            let from = def.tri_count().min(a.len());
            if from < m0 {
                a[from..m0].fill(false);
            }
        }
        let mut m = 0usize;
        for k in 0..self.grow_edge_n {
            let e = e_new[self.grow_edges[k] as usize];
            if e >= 0 {
                self.grow_edges[m] = e;
                m += 1;
            }
        }
        self.grow_edge_n = m;
        m = 0;
        for k in 0..self.grow_tri_n {
            let t = t_new[self.grow_tris[k] as usize];
            if t >= 0 {
                self.grow_tris[m] = t;
                m += 1;
            }
        }
        self.grow_tri_n = m;
        let (ge, gt) = (self.grow_edge_n, self.grow_tri_n);
        self.grow_edges[ge..].fill(0);
        self.grow_tris[gt..].fill(0);
        self.tear_queue_n = 0;
        self.tear_queue_quiet = 0;
        self.tear_queue.fill(0);
        self.sub_lap(Some(1));
        self.compact_lap(2);

        // --- топология, пары покоя, сон ---
        self.n = n_new;
        // Топология — на месте, кусками (BakedTopology::compact_in_place); прежние начала строк вершин — для поверхности.
        let old_vert_start = self.baked.compact_in_place(n_old, old_tri_count, &def, &p_new, &e_new, &t_new, &link_kept);
        self.body = def;
        self.compact_lap(3);
        if let Some(mut rp) = self.rest_pairs.take() {
            // НА МЕСТЕ (шаг 3д, Kotlin 92423685): ссылку касаний на пары отпустить — тогда пары сдвигаются в своих массивах
            // (Arc::get_mut), без новых массивов на все пары мира; держит ли их ещё кто-то — копия, как прежде. Касания
            // получат их заново в reconfigure: «те же пары» там решает Arc::ptr_eq, и после уплотнения это не те же —
            // полный пересчёт состояний пар, как и с новым Arc прежде (у Kotlin — новый объект RestPairs на тех же массивах).
            if let Some(ct) = self.contacts.as_mut() {
                ct.release_rest_pairs();
            }
            match Arc::get_mut(&mut rp) {
                Some(r) => keep_rest_pairs_in_place(r, &p_new, n_new),
                None => rp = Arc::new(keep_rest_pairs(&rp, &p_new, n_new)),
            }
            self.rest_pairs = Some(rp);
        }
        self.sleep.compact(&o_new, org_count, &p_new, self.n);
        let old_surface = std::mem::take(&mut self.local_surface);
        let transfer = old_blocks.map(|blocks| {
            let maps = CompactMaps { p_new: &p_new, n_old, con_new: &con_new, tri_new: &tri_new, b_new: &b_new, e_new: &e_new };
            (blocks, maps)
        });
        self.rebuild_derived(Some((old_surface, &old_vert_start, &p_new)), transfer);
    }

    /// `rebuildDerived`: производное заново — по картам уплотнения ([from]: прежняя поверхность, vertStart прежней
    /// топологии, карта частиц) или с нуля (снимок). [transfer] — блоки решателя до уплотнения и карты: производное
    /// переносом (закон «всё локально», solver/block_transfer.rs; поверхность — та же, на месте); None — полной сборкой.
    pub fn rebuild_derived(&mut self, from: Option<(LocalSurface, &[i32], &[i32])>, transfer: Option<(ConstraintBlocks, CompactMaps)>) {
        // Части уплотнения 4–7 — только из уплотнения (у Kotlin lap передаёт compactWorld), подчасти — всегда.
        let laps = from.is_some();
        self.sub_lap(None);
        self.fracture = FractureOrientation::new(self.body.tri_count());
        self.con_of_edge = cap_vec(-1, self.baked.edge_count);
        self.con_next_for_edge = cap_vec(0, self.con_a.len());
        for c in 0..self.con_count {
            let e = self.con_edge[c] as usize;
            self.con_next_for_edge[c] = self.con_of_edge[e];
            self.con_of_edge[e] = c as i32;
        }
        // Когда-либо связанные пары — функция описания (все связи без внутрикостных и временных). ПРИ ПЕРЕНОСЕ — СБРОС
        // (шаг 3е «без пересборок мира», Kotlin 3587dd47, 30.11.2026): они нужны только для запекания пар покоя, когда тех
        // нет (сборка касаний с нуля, runtime.rs), а после первой сборки касаний пары покоя есть всегда — новое тело
        // запекает свои по своим связям, уплотнение и снимок их переносят. Сброшенные посчитает тот, кому понадобятся
        // (permanent_linked_pairs, если None); дописывание тела к None ничего не прибавляет. Каноническая точка (запись и
        // чтение снимка) считает их, если они были или касания есть.
        self.ever_linked = if transfer.is_some() {
            None
        } else if self.ever_linked.is_some() || self.contacts.is_some() {
            Some(self.ever_linked_of())
        } else {
            None
        };
        self.dead_count = 0;
        for i in 0..self.n {
            if self.cell_dead[i] && !self.cell_unborn[i] {
                self.dead_count += 1;
            }
        }
        self.sub_lap(Some(2));
        let n = self.n;
        match (from, transfer.as_ref()) {
            (Some((mut surface, old_start, p_new)), Some((_, maps))) => {
                // Перенос (закон «всё локально», шаг 3д): та же поверхность, строки — вниз на месте (compact_in_place).
                surface.compact_in_place(old_start, &self.baked.vert_start, p_new, maps.n_old, n, self.baked.vert_other.len());
                self.local_surface = surface;
            }
            (Some((old_surface, old_start, p_new)), None) => {
                self.local_surface = LocalSurface::new(n, &self.baked, CONTACT_SCALE, self.cfg.contacts.contact_seal,
                    PROBE_ANGLE_EPS, self.probe_on);
                self.local_surface.compact_from(&old_surface, old_start, &self.baked.vert_start, p_new);
            }
            (None, _) => {
                self.local_surface = LocalSurface::new(n, &self.baked, CONTACT_SCALE, self.cfg.contacts.contact_seal,
                    PROBE_ANGLE_EPS, self.probe_on);
                for v in 0..n {
                    self.surface_update(v);
                }
            }
        }
        self.sub_lap(Some(3));
        match transfer.as_ref() {
            Some((_, maps)) => {
                // Уплотнение по закону «всё локально» — контур переезжает в порядке сборки с нуля.
                self.local_boundary.compact_from(self.baked.edge_count, n, maps.p_new, maps.n_old, maps.e_new);
            }
            None => {
                self.local_boundary = LocalBoundaryConstraints::new(n, &self.baked);
                for v in 0..n {
                    let mut surface = false;
                    for s in self.baked.vert_start[v]..self.baked.vert_start[v + 1] {
                        let e = self.baked.vert_edge[s as usize] as usize;
                        if !self.baked.edge_dead[e] && self.baked.tri_use[e] <= 1 {
                            surface = true;
                            break;
                        }
                    }
                    if surface {
                        self.boundary_update_vertex(v);
                    }
                }
            }
        }
        self.baked.clear_dirty();
        self.sub_lap(Some(4));
        if laps {
            self.compact_lap(4);
        }
        match transfer.as_ref() {
            None => {
                self.local_components = LocalComponents::new(n, self.organism_count as i32);
                for c in 0..self.con_count {
                    let e = self.con_edge[c] as usize;
                    self.con_boundary[c] = !self.baked.edge_dead[e] && self.baked.tri_use[e] <= 1;
                    self.con_tendon[c] =
                        (self.muscle_of[self.con_a[c] as usize] >= 0) != (self.muscle_of[self.con_b[c] as usize] >= 0);
                }
                self.rebuild_boundary_link_limits();
            }
            Some((_, maps)) => {
                // Перенос (закон «всё локально», 30.11.2026): массивы организмов сдвинуты на месте — компоненты те же;
                // граница и сухожилие переехали со связями (compact_constraints); общий список пределов контура —
                // перенумерацией и отбором с сортировкой (normalize): ровно то, что дала бы пересборка, без прохода по
                // всем связям мира.
                self.local_components.compact_to(n, self.organism_count as i32);
                self.boundary_link_limits.remap(maps.con_new);
                let (dead, boundary, con_a, organism_of, sleep) =
                    (&self.con_dead, &self.con_boundary, &self.con_a, &self.organism_of, &self.sleep);
                self.boundary_link_limits.normalize(|c| {
                    let c = c as usize;
                    !dead[c] && boundary[c] && !sleep.is_asleep(organism_of[con_a[c] as usize])
                });
            }
        }
        if laps {
            self.compact_lap(5);
        }
        if self.contacts.is_some() {
            let rest = self.rest_pairs.clone().expect("пары покоя мира");
            let topo = ContactTopology {
                con_a: &self.con_a,
                con_b: &self.con_b,
                con_count: self.con_count,
                bound_a: &self.local_boundary.a,
                bound_b: &self.local_boundary.b,
                bound_count: self.local_boundary.count,
                bound_opp: &self.local_boundary.opposite,
                rest_x: &self.body.x,
                rest_y: &self.body.y,
                isolated: Some(if self.probe_on { &self.probe } else { &self.is_free }),
                dead: Some(&self.cell_dead),
                radius: &self.radius,
            };
            let ct = self.contacts.as_mut().unwrap();
            ct.resize(n);
            // При переносе строки контура клеток тут же заменит поверхность — их не строим (Kotlin fromSurface).
            if transfer.is_some() {
                ct.reconfigure_from_surface(&topo, &rest);
            } else {
                ct.reconfigure(&topo, &rest);
            }
            ct.attach_surface(&self.local_surface, &self.baked.vert_start);
        }
        self.apply_no_contact();
        if laps {
            self.compact_lap(6);
        }
        self.sub_lap(None);
        // Множители связей и треугольников — по нынешним множителям клеток (загрузка и запись снимка — «известная
        // точка»). При переносе (закон «всё локально», 30.11.2026) они уже переехали со своими записями
        // (compact_constraints, compact_triangle_list), действующие множители клеток — с клетками: пересчёта нет (между
        // тиками это те же значения — кольца ведут их по месту, плавность к концу тика пуста).
        if transfer.is_none() {
            self.con_cell_scale = cap_vec(1.0, self.con_a.len());
            self.tri_cell_scale = cap_vec(1.0, self.tri_a.len());
            self.con_softness = cap_vec(1.0, self.con_a.len());
            self.tri_softness = cap_vec(1.0, self.tri_a.len());
            self.recompute_cell_scales();
        }
        self.sub_lap(Some(5));
        self.constraint_blocks = None;
        match transfer {
            Some((old, maps)) => self.transfer_constraint_blocks(&old, &maps),
            None => self.initialize_constraint_blocks(),
        }
        self.sub_lap(Some(6));
        self.rebuild_temp_retire();
        self.structure_version = self.structure_version.wrapping_add(1);
        self.sub_lap(Some(7));
        if laps {
            self.compact_lap(7);
        }
    }

    /// Отметка части [k] уплотнения (`lap` у compactWorld Kotlin): только разбор времени.
    #[inline]
    fn compact_lap(&mut self, k: usize) {
        let now = crate::lap::now_ns();
        self.dbg_compact_ns[k] = now.wrapping_sub(self.dbg_lap_t);
        self.dbg_lap_t = now;
    }

    /// Отметка подчасти [k] уплотнения (`subLap` Kotlin); `None` — начать отсчёт. Только разбор времени.
    #[inline]
    fn sub_lap(&mut self, k: Option<usize>) {
        let now = crate::lap::now_ns();
        if let Some(k) = k {
            self.dbg_compact_sub_ns[k] = now.wrapping_sub(self.dbg_sub_t);
        }
        self.dbg_sub_t = now;
    }

    /// `everLinkedOf`: пары, связанные в описании, — кроме внутрикостных и временных связей роста.
    pub fn ever_linked_of(&self) -> LinkedPairs {
        let d = &self.body;
        let mut a = vec![0i32; d.link_count()];
        let mut b = vec![0i32; d.link_count()];
        let mut m = 0usize;
        for l in 0..d.link_count() {
            let i = d.link_a[l];
            let j = d.link_b[l];
            let (iu, ju) = (i as usize, j as usize);
            if self.bone_of[iu] != -1 && self.bone_of[iu] == self.bone_of[ju] {
                continue;
            }
            if d.is_temp_link(l) {
                continue;
            }
            a[m] = i;
            b[m] = j;
            m += 1;
        }
        LinkedPairs::from(&a, &b, m)
    }

    /// Связи рабочего списка оставшихся тел в прежнем порядке, с новыми номерами частиц и рёбер — кусками на месте
    /// (KeptRuns, как compactLinks Kotlin); длина — [cap] (связи описания), хвост — нули, как у нового массива.
    fn compact_links(&mut self, p_new: &[i32], e_new: &[i32], cap: usize) {
        // Запись погибшего ребра, оставленная упаковкой по месту, — вон, как при полной (rebuild_after_tear).
        let runs = {
            let (la, le) = (&self.lnk_a, &self.lnk_edge);
            KeptRuns::of_pred(self.lnk_count, |k| p_new[la[k] as usize] >= 0 && self.kept_edge(le[k] as usize))
        };
        runs.move_mapped(&mut self.lnk_a, p_new);
        runs.move_mapped(&mut self.lnk_b, p_new);
        runs.move_mapped(&mut self.lnk_edge, e_new);
        let m = runs.kept;
        settle_tail(&mut self.lnk_a, m, cap);
        settle_tail(&mut self.lnk_b, m, cap);
        settle_tail(&mut self.lnk_edge, m, cap);
        self.lnk_count = m;
    }

    /// Связи решателя оставшихся тел: длина покоя, смерть, разрыв, мышца и ребро едут с ними кусками на месте
    /// (compactConstraints Kotlin). Выдержка пластики и дорастание — новые массивы длины [cap] (их длина — поведение:
    /// окно коротких массивов), значения за прежней длиной — нули, как прежде. С закона «всё локально» (30.11.2026) с
    /// ними едут и множитель мышцы, мягкость, волокно, граница и сухожилие. [old_links], [old_tris] — связей и
    /// треугольников прежнего описания (длины волокна, ensureFiberSize Kotlin). Куски — для переноса блоков.
    fn compact_constraints(&mut self, p_new: &[i32], e_new: &[i32], m_new: &[i32], cap: usize, old_links: usize, old_tris: usize) -> KeptRuns {
        let count = self.con_count;
        let runs = {
            let (ca, ce) = (&self.con_a, &self.con_edge);
            KeptRuns::of_pred(self.con_count, |c| p_new[ca[c] as usize] >= 0 && self.kept_edge(ce[c] as usize))
        };
        if !self.con_hold.is_empty() {
            let mut h = cap_vec(0i8, cap);
            runs.copy_into(&self.con_hold, &mut h);
            self.con_hold = h;
        }
        if !self.con_grow_target.is_empty() {
            let mut g = cap_vec(0.0f32, cap);
            runs.copy_into(&self.con_grow_target, &mut g);
            self.con_grow_target = g;
        }
        if !self.con_grow_age.is_empty() {
            let mut g = cap_vec(0i8, cap);
            runs.copy_into(&self.con_grow_age, &mut g);
            self.con_grow_age = g;
        }
        runs.move_in(&mut self.con_rest);
        runs.move_in(&mut self.con_dead);
        runs.move_in(&mut self.link_torn);
        // Множитель мышцы, мягкость и волокно связи — с ней (закон «всё локально», 30.11.2026; в каноническом пути —
        // записи снимка — их потом пересчитывает rebuild_derived). Волокно — по числу связей прежнего описания, как
        // ensureFiberSize Kotlin (у него описание здесь ещё прежнее; у Rust оно уже вынуто — длины переданы явно); длина
        // волокна после уплотнения — прежняя (окно коротких массивов, deferred.rs).
        if self.con_cell_scale.len() >= count {
            runs.move_in(&mut self.con_cell_scale);
        }
        if self.con_softness.len() >= count {
            runs.move_in(&mut self.con_softness);
        }
        if self.fibers_on {
            if self.con_fiber_c2.len() < old_links {
                self.con_fiber_c2.resize(old_links, 1.0);
            }
            if self.tri_fiber_by_id.len() < old_tris {
                self.tri_fiber_by_id.resize(old_tris, false);
            }
            runs.move_in(&mut self.con_fiber_c2);
        }
        runs.move_mapped(&mut self.con_a, p_new);
        runs.move_mapped(&mut self.con_b, p_new);
        runs.move_mapped_keep_negative(&mut self.con_muscle, m_new);
        runs.move_mapped(&mut self.con_edge, e_new);
        let m = runs.kept;
        settle_tail(&mut self.con_a, m, cap);
        settle_tail(&mut self.con_b, m, cap);
        settle_tail(&mut self.con_rest, m, cap);
        settle_tail(&mut self.con_muscle, m, cap);
        settle_tail(&mut self.con_edge, m, cap);
        settle_tail(&mut self.con_dead, m, cap);
        settle_tail(&mut self.link_torn, m, cap);
        settle_tail_with(&mut self.con_cell_scale, m, cap, 1.0);
        settle_tail_with(&mut self.con_softness, m, cap, 1.0);
        // Граница и сухожилие связи — с ней (закон «всё локально», 30.11.2026): границу ведёт по месту
        // update_boundary_link_limit, сухожилие — свойство её концов. В каноническом пути их потом считает заново
        // rebuild_derived; хвост — нули, как у новых массивов прежде.
        if self.con_boundary.len() >= count {
            runs.move_in(&mut self.con_boundary);
        }
        if self.con_tendon.len() >= count {
            runs.move_in(&mut self.con_tendon);
        }
        settle_tail(&mut self.con_boundary, m, cap);
        settle_tail(&mut self.con_tendon, m, cap);
        self.con_count = m;
        runs
    }

    /// Треугольники рабочего списка оставшихся тел: площадь покоя, инверсия и мышца едут с ними кусками на месте
    /// (compactTriangleList Kotlin); выдержка пластики — новый массив длины [cap], как прежде. С закона «всё локально»
    /// (30.11.2026) с ними едут множитель мышцы и мягкость. Куски — для переноса блоков.
    fn compact_triangle_list(&mut self, p_new: &[i32], t_new: &[i32], m_new: &[i32], cap: usize) -> KeptRuns {
        let count = self.tri_count;
        let runs = {
            let (ta, ids) = (&self.tri_a, &self.tri_id);
            KeptRuns::of_pred(self.tri_count, |t| p_new[ta[t] as usize] >= 0 && self.kept_triangle(ids[t] as usize))
        };
        if !self.tri_hold.is_empty() {
            let mut h = cap_vec(0i8, cap);
            runs.copy_into(&self.tri_hold, &mut h);
            self.tri_hold = h;
        }
        runs.move_in(&mut self.tri_rest_area2);
        runs.move_in(&mut self.tri_inverted);
        // Множитель мышцы и мягкость треугольника — с ним (как у связей в compact_constraints).
        if self.tri_cell_scale.len() >= count {
            runs.move_in(&mut self.tri_cell_scale);
        }
        if self.tri_softness.len() >= count {
            runs.move_in(&mut self.tri_softness);
        }
        runs.move_mapped(&mut self.tri_a, p_new);
        runs.move_mapped(&mut self.tri_b, p_new);
        runs.move_mapped(&mut self.tri_c, p_new);
        runs.move_mapped(&mut self.tri_id, t_new);
        runs.move_mapped_keep_negative(&mut self.tri_muscle, m_new);
        let m = runs.kept;
        settle_tail(&mut self.tri_a, m, cap);
        settle_tail(&mut self.tri_b, m, cap);
        settle_tail(&mut self.tri_c, m, cap);
        settle_tail(&mut self.tri_rest_area2, m, cap);
        settle_tail(&mut self.tri_id, m, cap);
        settle_tail(&mut self.tri_muscle, m, cap);
        settle_tail(&mut self.tri_inverted, m, cap);
        settle_tail_with(&mut self.tri_cell_scale, m, cap, 1.0);
        settle_tail_with(&mut self.tri_softness, m, cap, 1.0);
        self.tri_count = m;
        runs
    }
}
