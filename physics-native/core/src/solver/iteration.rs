//! Обход блоков — `solver/BlockedIteration.kt`: сборка раскладки блоков по запечённым телам и итерация подшага
//! (блоки по чётности, затем наборы швов, затем предел длины, если швы есть). Путь одного потока.

use crate::params::CONSTRAINT_BLOCK_SIZE;
use crate::solver::blocks::ConstraintBlocks;
use crate::solver::bones::BoneWallHits;
use crate::state::BodyState;

impl BodyState {
    /// `bakedBodies`: связные части запечённого графа по ВСЕМ рёбрам (и порванным, и нерождённым).
    fn baked_bodies(&self) -> Vec<i32> {
        let n = self.n;
        let mut body = vec![-1i32; n];
        let mut queue = vec![0i32; n];
        let start = &self.baked.vert_start;
        let other = &self.baked.vert_other;
        let mut count = 0i32;
        for s in 0..n {
            if body[s] >= 0 {
                continue;
            }
            let mut head = 0usize;
            let mut tail = 0usize;
            body[s] = count;
            queue[tail] = s as i32;
            tail += 1;
            while head < tail {
                let v = queue[head] as usize;
                head += 1;
                for k in start[v]..start[v + 1] {
                    let u = other[k as usize] as usize;
                    if body[u] < 0 {
                        body[u] = count;
                        queue[tail] = u as i32;
                        tail += 1;
                    }
                }
            }
            count += 1;
        }
        body
    }

    /// `initializeConstraintBlocks`: раскладка блоков (заводится один раз) и все списки ограничений по ней.
    pub fn initialize_constraint_blocks(&mut self) {
        // Разбор времени по частям (dbg_block_build_ns, части DBG_BLOCK_BUILD_PARTS Kotlin) — только время, на логику не
        // влияет.
        let mut lap_t = crate::lap::now_ns();
        macro_rules! lap {
            ($k:expr) => {{
                let now = crate::lap::now_ns();
                self.dbg_block_build_ns[$k] = now.wrapping_sub(lap_t);
                lap_t = now;
            }};
        }
        if self.wall_hits.capacity != self.rigid_bones.len() {
            self.wall_hits = BoneWallHits::new(self.rigid_bones.len());
        }
        if self.constraint_blocks.is_none() {
            let bodies = self.baked_bodies();
            self.constraint_blocks = Some(ConstraintBlocks::new(
                self.n,
                &bodies,
                CONSTRAINT_BLOCK_SIZE,
                self.con_a.len(),
                self.tri_a.len(),
                self.rigid_bones.len(),
            ));
        }
        let mut layout = self.constraint_blocks.take().unwrap();
        lap!(0);
        layout.links.clear();
        layout.limits.clear();
        layout.areas.clear();
        layout.bones.clear();
        layout.bends.clear();
        layout.flaps.clear();
        layout.edges.clear();
        layout.triangle_slot.fill(-1);
        lap!(1);
        for c in 0..self.con_count {
            let block = layout.block_of(self.con_a[c], self.con_b[c]);
            layout.links.add(c as i32, block);
            if self.con_boundary[c] && !self.con_dead[c] {
                layout.add_limit(c as i32, self.con_a[c], self.con_b[c]);
            }
        }
        lap!(2);
        for t in 0..self.tri_count {
            let block = layout.block_of3(self.tri_a[t], self.tri_b[t], self.tri_c[t]);
            layout.areas.add(t as i32, block);
            layout.triangle_slot[self.tri_id[t] as usize] = t as i32;
        }
        lap!(3);
        layout.near_count.fill(0);
        layout.links.finish_build();
        layout.areas.finish_build();
        layout.build_dispatch_order();
        // Порядок по цветам (закон с 27.11, color_order.rs): место под раскраску; сами цвета — при первом обходе набора.
        if self.cfg.color_order_on {
            layout.enable_colors(self.n);
        }
        lap!(4);
        for b in 0..self.rigid_bones.len() {
            self.place_bone_in_blocks(b, &mut layout);
        }
        lap!(5);
        let bend = &self.local_boundary.bend;
        for c in 0..bend.count {
            let block = layout.block_of(bend.a[c], bend.b[c]);
            layout.bends.add(c as i32, block);
        }
        layout.awake.fill(0);
        for i in 0..self.n {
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
        self.constraint_blocks = Some(layout);
        lap!(6);
        self.compute_serial_blocks();
        lap!(7);
        let _ = lap_t;
        // Черновики воркеров — по размерам этой топологии: собрать заново.
        self.parallel = crate::solver::parallel::ParallelState::default();
    }

    /// `appendConstraintBlocks`: ДОПИСАТЬ ТЕЛО В БЛОКИ (задача «без пересборок мира», 28.11.2026) — то же, что
    /// [initialize_constraint_blocks] на мире с дописанным телом, но по самому телу. Тело — частицы [n0, n), связи
    /// [con0, con_count), треугольники [tri0, tri_count), кости [bones0, …), изгибы [bend0, …), створки [flap0, …),
    /// места контура [edge0, …): все его записи — в новых блоках и наборах швов, прежние наборы не меняются. Отличие
    /// полной сборки, которое приходится повторить: она кладёт списки всех наборов по возрастанию номеров, а по ходу
    /// тика края контура, изгибы и кости дописываются в хвост, — такие наборы выравниваются (`sort_unsorted`).
    /// Раскраска прежних наборов остаётся: она зависит только от состава набора, а он тот же.
    ///
    /// С нового закона (29.11.2026, Kotlin 91491437) — всегда, и при погибших с прошлой упаковки: в блоках их нет
    /// (вынимаются при гибели), а полная сборка, что прежде шла в этом случае, клала их записи снова ради прежней раскладки.
    #[allow(clippy::too_many_arguments)]
    pub fn append_constraint_blocks(&mut self, n0: usize, con0: usize, tri0: usize, bones0: usize, bend0: usize, flap0: usize, edge0: usize) {
        if self.wall_hits.capacity != self.rigid_bones.len() {
            self.wall_hits = BoneWallHits::new(self.rigid_bones.len());
        }
        let mut layout = self.constraint_blocks.take().expect("раскладка блоков мира");
        // Куски (bakedBodies) дописанных частиц: обход запечённого графа внутри тела, номера после прежних.
        let n = self.n;
        let count = n - n0;
        let mut label = vec![-1i32; count];
        let mut queue = vec![0i32; count];
        let mut next = layout.body_labels;
        {
            let start = &self.baked.vert_start;
            let other = &self.baked.vert_other;
            for s in n0..n {
                if label[s - n0] >= 0 {
                    continue;
                }
                let (mut head, mut tail) = (0usize, 0usize);
                label[s - n0] = next;
                queue[tail] = s as i32;
                tail += 1;
                while head < tail {
                    let v = queue[head] as usize;
                    head += 1;
                    for k in start[v]..start[v + 1] {
                        let u = other[k as usize] as usize;
                        if label[u - n0] < 0 {
                            label[u - n0] = next;
                            queue[tail] = u as i32;
                            tail += 1;
                        }
                    }
                }
                next += 1;
            }
        }
        let old_blocks = layout.append_particles(n0, n, &label, next);
        let seam_from = layout.appended_seam_from;
        layout.links.grow_items(self.con_a.len());
        layout.areas.grow_items(self.tri_a.len());
        layout.grow_triangle_slots(self.tri_a.len());
        for c in con0..self.con_count {
            let block = layout.block_of(self.con_a[c], self.con_b[c]);
            layout.links.add(c as i32, block);
            if self.con_boundary[c] && !self.con_dead[c] {
                layout.add_limit(c as i32, self.con_a[c], self.con_b[c]);
            }
        }
        for t in tri0..self.tri_count {
            let block = layout.block_of3(self.tri_a[t], self.tri_b[t], self.tri_c[t]);
            layout.areas.add(t as i32, block);
            layout.triangle_slot[self.tri_id[t] as usize] = t as i32;
        }
        let (block_count, buckets) = (layout.block_count, layout.buckets);
        layout.links.append_segments(con0, self.con_count, old_blocks, block_count, seam_from, buckets);
        layout.areas.append_segments(tri0, self.tri_count, old_blocks, block_count, seam_from, buckets);
        // Списки у порога новых наборов пусты, как после сборки (add_limit складывает туда новые края).
        for b in (old_blocks..block_count).chain(seam_from..buckets) {
            layout.clear_near(b);
        }
        for b in bones0..self.rigid_bones.len() {
            self.place_bone_in_blocks(b, &mut layout);
        }
        let bend = &self.local_boundary.bend;
        for c in bend0..bend.count {
            let block = layout.block_of(bend.a[c], bend.b[c]);
            layout.bends.add(c as i32, block);
        }
        let flap = &self.local_boundary.flap;
        for c in flap0..flap.count {
            let block = layout.block_of3(flap.a[c], flap.b[c], flap.owner[c]);
            layout.flaps.add(c as i32, block);
        }
        for k in edge0..self.local_boundary.count {
            let block = self.local_boundary.block_of_slot(k, &layout.particle_block, &layout.seam_bucket);
            layout.edges.add(k as i32, block);
        }
        self.local_boundary.attached = true;
        // Списки прежних наборов, куда по ходу дописывали не по порядку, — по возрастанию, как кладёт их полная сборка.
        layout.limits.sort_unsorted();
        layout.bones.sort_unsorted();
        layout.bends.sort_unsorted();
        layout.flaps.sort_unsorted();
        layout.edges.sort_unsorted();
        for i in n0..n {
            if !self.sleep.is_asleep(self.organism_of[i]) {
                let b = layout.particle_block[i] as usize;
                layout.awake[b] += 1;
            }
        }
        self.constraint_blocks = Some(layout);
        self.compute_serial_blocks_from(old_blocks, n0);
        let layout = self.constraint_blocks.as_mut().unwrap();
        layout.build_dispatch_order();
        // Порядок по цветам включили после сборки — место под раскраску заводится, как при сборке (красится лениво).
        if self.cfg.color_order_on {
            if layout.color_mask.is_empty() || !layout.links.colors_on || !layout.areas.colors_on {
                layout.enable_colors(n);
            } else {
                layout.grow_color_mask(n);
            }
        }
    }
}
