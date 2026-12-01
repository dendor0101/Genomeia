//! БЛОКИ РЕШАТЕЛЯ ПРИ УПЛОТНЕНИИ — ПЕРЕНОСОМ (`solver/BlockTransfer.kt`, задача «без пересборок мира», шаг 3,
//! 30.11.2026). Закон «всё локально» (решение автора 29.11): уплотнение — перенумерация, а не сборка заново. Полная
//! сборка (initialize_constraint_blocks) обходила граф мира ради кусков тел, клала каждую связь и треугольник в набор по
//! блокам их частиц (случайные чтения по миру) и сбрасывала раскраску всех наборов — в следующем шаге она считалась
//! заново.
//!
//! Почему перенос даёт раскладку полной сборки. Удаляются тела целиком, а тело лежит в мире подряд (дописывается в конец,
//! уплотнение порядок хранит). Кусок тела из нескольких клеток (связная часть запечённого графа, `baked_bodies`) всегда
//! начинает свой блок и режется по CONSTRAINT_BLOCK_SIZE с начала своего прогона, а подряд идущие одиночки (частицы без
//! рёбер) делят общий блок. Поэтому у оставшихся тел блоки кусков из нескольких клеток — те же частицы и те же разрезы,
//! со сдвигом номеров; меняются только блоки одиночек. Разбиение нового мира считается правилом сборки
//! (ConstraintBlocks::new), а куски — без обхода графа: у частицы с рёбрами кусок — прогон её прежнего блока
//! (body_run_of, свой на кусок), у одиночки — свой. Ограничений у одиночек нет, поэтому записи переезжают из прежнего
//! набора в набор с новым номером, номера — по картам уплотнения, порядок — прежний.
//!
//! Отличие от полной сборки — только там, где она нормализовала историю: связи, выключенные по ходу, из блоков вынуты при
//! выключении, а сборка клала все записи списка. Перенос оставляет живой мир как есть (BlockTransferOracleTest Kotlin).
//!
//! РАСКРАСКА ПЕРЕНОСИТСЯ: раскраска набора (color_order.rs) — функция порядка его записей и общих у них частиц, а не самих
//! номеров. Перенос — если набор был раскрашен (не правился с раскраски), получил записи ровно одного прежнего набора и
//! ни одной не потерял. Изгибы, створки и места контура — по контуру, который переезжает в порядке сборки с нуля
//! (LocalBoundaryConstraints::compact_from): их наборы — правилом сборки по новым номерам мест.

use crate::params::CONSTRAINT_BLOCK_SIZE;
use crate::solver::blocks::{ConstraintBlocks, DenseBlockIndex};
use crate::solver::bones::BoneWallHits;
use crate::state::BodyState;

/// Карты уплотнения для переноса (`CompactMaps`): номера в мире до уплотнения → после; −1 — выброшен.
pub struct CompactMaps<'a> {
    /// Новый номер частицы; частиц до уплотнения — [n_old].
    pub p_new: &'a [i32],
    pub n_old: usize,
    /// Новый номер связи рабочего списка и треугольника рабочего списка.
    pub con_new: &'a [i32],
    pub tri_new: &'a [i32],
    /// Новый номер кости.
    pub b_new: &'a [i32],
    /// Новый номер ребра топологии (контур, LocalBoundaryConstraints::compact_from).
    pub e_new: &'a [i32],
}

impl BodyState {
    /// `transferConstraintBlocks`: блоки мира после уплотнения — переносом из прежних [old] (в прежних номерах) по [maps].
    pub fn transfer_constraint_blocks(&mut self, old: &ConstraintBlocks, maps: &CompactMaps) {
        // Разбор времени по частям (dbg_block_transfer_ns; места lap и имена DBG_BLOCK_TRANSFER_PARTS Kotlin: куски и
        // разбиение, наборы, связи, площади, пределы и раздача, раскраска, кости, контур с бодрствующими и «один поток») —
        // только время, на логику не влияет.
        let mut lap_t = crate::lap::now_ns();
        macro_rules! lap {
            ($k:expr) => {{
                let now = crate::lap::now_ns();
                self.dbg_block_transfer_ns[$k] = now.wrapping_sub(lap_t);
                lap_t = now;
            }};
        }
        if self.wall_hits.capacity != self.rigid_bones.len() {
            self.wall_hits = BoneWallHits::new(self.rigid_bones.len());
        }
        let n = self.n;
        let (p_new, n_old) = (maps.p_new, maps.n_old);
        // Куски нового мира — номера по первой частице, как у обхода baked_bodies.
        let mut piece = vec![0i32; n];
        let mut run_piece = vec![-1i32; old.body_runs];
        let mut labels = 0i32;
        {
            let vs = &self.baked.vert_start;
            for i in 0..n_old {
                let j = p_new[i];
                if j < 0 {
                    continue;
                }
                let j = j as usize;
                if vs[j + 1] == vs[j] {
                    piece[j] = labels;
                    labels += 1;
                    continue;
                }
                let r = old.body_run_of[old.particle_block[i] as usize] as usize;
                if run_piece[r] < 0 {
                    run_piece[r] = labels;
                    labels += 1;
                }
                piece[j] = run_piece[r];
            }
        }
        let mut layout =
            ConstraintBlocks::new(n, &piece, CONSTRAINT_BLOCK_SIZE, self.con_a.len(), self.tri_a.len(), self.rigid_bones.len());
        lap!(0);

        // Набор нового мира для прежнего: блок куска из нескольких клеток — его блок, набор швов — набор швов его куска.
        // Блоки одиночек и удалённых — −1 (ограничений одиночек нет; кость одиночки ставится правилом сборки ниже).
        let mut map = vec![-1i32; old.buckets];
        {
            let vs = &self.baked.vert_start;
            for ob in 0..old.block_count {
                let j0 = p_new[old.first_particle[ob] as usize];
                if j0 < 0 {
                    continue;
                }
                let j0 = j0 as usize;
                if vs[j0 + 1] == vs[j0] {
                    continue;
                }
                let nb = layout.particle_block[j0];
                map[ob] = nb;
                map[old.seam_bucket[ob] as usize] = layout.seam_bucket[nb as usize];
            }
        }
        lap!(1);

        let colors_on = self.cfg.color_order_on;
        let buckets = layout.buckets;
        let link_src = move_dense(&old.links, &mut layout.links, &map, maps.con_new, buckets, colors_on);
        lap!(2);
        let area_src = move_dense(&old.areas, &mut layout.areas, &map, maps.tri_new, buckets, colors_on);
        for t in 0..self.tri_count {
            layout.triangle_slot[self.tri_id[t] as usize] = t as i32;
        }
        lap!(3);
        // Пределы контура — по прежним наборам; добавленные по ходу не по порядку выравнивает сортировка, как у сборки.
        let con_new = maps.con_new;
        for ob in 0..old.buckets {
            let nb = map[ob];
            if nb < 0 {
                continue;
            }
            let mut c = old.limits.head[ob];
            while c >= 0 {
                let cu = c as usize;
                let c2 = if cu < con_new.len() { con_new[cu] } else { -1 };
                if c2 >= 0 {
                    layout.limits.add(c2, nb);
                }
                c = old.limits.next[cu];
            }
        }
        layout.limits.sort_unsorted();
        layout.build_dispatch_order();
        lap!(4);
        if colors_on {
            layout.enable_colors(n);
            for nb in 0..buckets {
                let lo = link_src[nb];
                if lo >= 0 {
                    let lo = lo as usize;
                    let (from, m) = (old.links.start[lo] as usize, old.links.color_count[lo] as usize);
                    layout.links.adopt_colors(nb, &old.links.color_items, from, m, con_new);
                }
                let ao = area_src[nb];
                if ao >= 0 {
                    let ao = ao as usize;
                    let (from, m) = (old.areas.start[ao] as usize, old.areas.color_count[ao] as usize);
                    layout.areas.adopt_colors(nb, &old.areas.color_items, from, m, maps.tri_new);
                }
            }
        }
        lap!(5);
        // Кости: по прежним наборам; у одиночки (её блок мог склеиться с соседним) — правилом сборки.
        for ob in 0..old.buckets {
            let mut b = old.bones.head[ob];
            while b >= 0 {
                let b2 = maps.b_new[b as usize];
                if b2 >= 0 {
                    let nb = map[ob];
                    if nb >= 0 {
                        layout.bones.add(b2, nb);
                    } else {
                        self.place_bone_in_blocks(b2 as usize, &mut layout);
                    }
                }
                b = old.bones.next[b as usize];
            }
        }
        layout.bones.sort_unsorted();
        lap!(6);
        // Контур перенесён в порядке сборки с нуля (rebuild_derived) — его наборы как у сборки.
        let bend = &self.local_boundary.bend;
        for c in 0..bend.count {
            let block = layout.block_of(bend.a[c], bend.b[c]);
            layout.bends.add(c as i32, block);
        }
        for i in 0..n {
            if !self.sleep.is_asleep(self.organism_of[i]) {
                let b = layout.particle_block[i] as usize;
                layout.awake[b] += 1;
            }
        }
        let flap = &self.local_boundary.flap;
        for c in 0..flap.count {
            let block = layout.block_of3(flap.a[c], flap.b[c], flap.owner[c]);
            layout.flaps.add(c as i32, block);
        }
        for k in 0..self.local_boundary.count {
            let block = self.local_boundary.block_of_slot(k, &layout.particle_block, &layout.seam_bucket);
            layout.edges.add(k as i32, block);
        }
        self.local_boundary.attached = true;
        // «В один поток» — свойство куска (его блоков и рёбер), а блоки куска те же со сдвигом номеров: переносится.
        for ob in 0..old.block_count {
            let nb = map[ob];
            if nb >= 0 && old.serial_block[ob] {
                layout.serial_block[nb as usize] = true;
            }
        }
        layout.serial_blocks = layout.serial_block[..layout.block_count].iter().filter(|&&s| s).count() as i32;
        self.constraint_blocks = Some(layout);
        // Черновики воркеров — по размерам этой топологии: собрать заново.
        self.parallel = crate::solver::parallel::ParallelState::default();
        lap!(7);
        let _ = lap_t;
    }
}

/// `moveDense`: записи плотного индекса [from] — в [to] по карте наборов [map] и номеров [ids], в порядке прежних наборов;
/// раскладка — finish_build (наборы подряд, внутри — по номерам). Возвращает для каждого нового набора прежний, чью
/// раскраску можно перенести, или −1.
fn move_dense(from: &DenseBlockIndex, to: &mut DenseBlockIndex, map: &[i32], ids: &[i32], buckets: usize, colors_on: bool) -> Vec<i32> {
    let mut src = vec![-1i32; buckets];
    let items = &from.items;
    for ob in 0..map.len() {
        let nb = map[ob];
        if nb < 0 {
            continue;
        }
        let s0 = from.start[ob] as usize;
        let s1 = s0 + from.count[ob] as usize;
        let (mut kept, mut lost, mut last, mut ordered) = (0i32, false, -1i32, true);
        for &c in &items[s0..s1] {
            if c < 0 {
                continue;
            }
            let cu = c as usize;
            let c2 = if cu < ids.len() { ids[cu] } else { -1 };
            if c2 < 0 {
                lost = true;
                continue;
            }
            to.add(c2, nb);
            kept += 1;
            if c2 <= last {
                ordered = false;
            }
            last = c2;
        }
        if kept == 0 {
            continue;
        }
        let whole = colors_on && from.colors_on && !lost && ordered && !from.color_stale(ob) && from.color_count[ob] == kept;
        let nbu = nb as usize;
        src[nbu] = if src[nbu] == -1 && whole { ob as i32 } else { -2 };
    }
    to.finish_build();
    for v in src.iter_mut() {
        if *v < 0 {
            *v = -1;
        }
    }
    src
}
