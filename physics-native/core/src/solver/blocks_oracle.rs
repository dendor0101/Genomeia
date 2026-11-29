//! ДОПИСЫВАНИЕ БЛОКОВ = ПОЛНАЯ СБОРКА (`BlockAppendOracleTest.kt`, задача «без пересборок мира», 28.11.2026): раскладка,
//! которую ведёт [BodyState::append_constraint_blocks], против [BodyState::initialize_constraint_blocks] на том же
//! состоянии. Только для тестов (операция 151 обвязки): блоки частиц, наборы швов, прогоны, «в один поток»,
//! бодрствующие, места треугольников и состав с порядком каждого набора.

use crate::solver::blocks::{BlockIndex, ConstraintBlocks, DenseBlockIndex};
use crate::state::BodyState;

impl BodyState {
    /// Первое расхождение раскладки по месту с полной сборкой или None. Раскладка по месту остаётся на месте; черновики
    /// воркеров сбрасываются, как после сборки.
    pub fn blocks_mismatch_full(&mut self) -> Option<String> {
        let inc = self.constraint_blocks.take()?;
        self.initialize_constraint_blocks();
        let full = self.constraint_blocks.take().expect("полная сборка");
        self.constraint_blocks = Some(inc);
        self.local_boundary.attached = true;
        self.parallel = crate::solver::parallel::ParallelState::default();
        let a = self.constraint_blocks.as_ref().unwrap();
        if let Some(bad) = self.serial_mismatch(a, "по месту").or_else(|| self.serial_mismatch(&full, "полная")) {
            return Some(bad);
        }
        self.compare_layouts(&full, a)
    }

    /// Флаги «в один поток» раскладки [l] против полного просмотра соседей в двух связях от каждой частицы — того, что
    /// считала проверка до сокращения узких прогонов (`SerialBlocksTest`, Kotlin c149460a).
    fn serial_mismatch(&self, l: &ConstraintBlocks, which: &str) -> Option<String> {
        let (start, other, block) = (&self.baked.vert_start, &self.baked.vert_other, &l.particle_block);
        let mut unsafe_run = vec![false; l.body_runs];
        for i in 0..self.n {
            let bi = block[i];
            let mut far = false;
            for s in start[i]..start[i + 1] {
                let j = other[s as usize] as usize;
                if (block[j] - bi).abs() > 1 {
                    far = true;
                }
                for t in start[j]..start[j + 1] {
                    if (block[other[t as usize] as usize] - bi).abs() > 1 {
                        far = true;
                    }
                }
            }
            if far {
                unsafe_run[l.body_run_of[bi as usize] as usize] = true;
            }
        }
        let mut serial = 0;
        for b in 0..l.block_count {
            let want = unsafe_run[l.body_run_of[b] as usize];
            if l.serial_block[b] != want {
                return Some(format!("{which}: блок {b} «в один поток» {} при полном просмотре {want}", l.serial_block[b]));
            }
            if want {
                serial += 1;
            }
        }
        if l.serial_blocks != serial {
            return Some(format!("{which}: блоков в один поток {} при полном просмотре {serial}", l.serial_blocks));
        }
        None
    }

    fn compare_layouts(&self, f: &ConstraintBlocks, a: &ConstraintBlocks) -> Option<String> {
        macro_rules! same {
            ($what:expr, $x:expr, $y:expr) => {
                if $x != $y {
                    return Some(format!("{}: полная {:?}, по месту {:?}", $what, $x, $y));
                }
            };
        }
        same!("блоков", f.block_count, a.block_count);
        same!("первый шов", f.seam, a.seam);
        same!("наборов", f.buckets, a.buckets);
        for i in 0..self.n {
            same!(format!("блок частицы {i}"), f.particle_block[i], a.particle_block[i]);
        }
        for b in 0..=f.block_count {
            same!(format!("первая частица блока {b}"), f.first_particle[b], a.first_particle[b]);
        }
        for b in 0..f.block_count {
            same!(format!("шов блока {b}"), f.seam_bucket[b], a.seam_bucket[b]);
            same!(format!("прогон блока {b}"), f.body_run_of[b], a.body_run_of[b]);
            same!(format!("один поток блока {b}"), f.serial_block[b], a.serial_block[b]);
            same!(format!("бодрствующих в блоке {b}"), f.awake[b], a.awake[b]);
        }
        same!("блоков в один поток", f.serial_blocks, a.serial_blocks);
        // Сверяются только живые записи (Kotlin 91491437): погибших с прошлой упаковки полная сборка кладёт в блоки снова,
        // а дописывание — нет (их вынимают при гибели; новый закон 29.11.2026 дописывает блоки и при них). Решатель
        // погибших пропускает.
        let live_con = |c: i32| !self.con_dead[c as usize];
        let live_tri = |t: i32| self.baked.tri_alive[self.tri_id[t as usize] as usize];
        let all = |_: i32| true;
        for b in 0..f.buckets {
            same!(format!("связи набора {b}"), dense(&f.links, b, &live_con), dense(&a.links, b, &live_con));
            same!(format!("площади набора {b}"), dense(&f.areas, b, &live_tri), dense(&a.areas, b, &live_tri));
            same!(format!("пределы набора {b}"), linked(&f.limits, b, &live_con), linked(&a.limits, b, &live_con));
            same!(format!("кости набора {b}"), linked(&f.bones, b, &all), linked(&a.bones, b, &all));
            same!(format!("изгибы набора {b}"), linked(&f.bends, b, &all), linked(&a.bends, b, &all));
            same!(format!("створки набора {b}"), linked(&f.flaps, b, &all), linked(&a.flaps, b, &all));
            same!(format!("места контура набора {b}"), linked(&f.edges, b, &all), linked(&a.edges, b, &all));
        }
        for t in 0..self.tri_count {
            let id = self.tri_id[t] as usize;
            if self.baked.tri_alive[id] {
                same!(format!("место треугольника {id}"), f.triangle_slot[id], a.triangle_slot[id]);
            }
        }
        None
    }
}

/// Живые номера набора [b] плотного индекса (и [live]) — в порядке обхода.
fn dense(d: &DenseBlockIndex, b: usize, live: &dyn Fn(i32) -> bool) -> Vec<i32> {
    let from = d.start[b] as usize;
    let to = from + d.count[b] as usize;
    d.items[from..to].iter().copied().filter(|&id| id >= 0 && live(id)).collect()
}

/// Номера набора [b] связного индекса (с [live]) — в порядке списка.
fn linked(index: &BlockIndex, b: usize, live: &dyn Fn(i32) -> bool) -> Vec<i32> {
    let mut r = Vec::new();
    let mut c = index.head[b];
    while c >= 0 {
        if live(c) {
            r.push(c);
        }
        c = index.next[c as usize];
    }
    r
}
