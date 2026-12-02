//! Отдача кости в пределе длины — `solver/BoneKicks.kt` на Rust (закон с 01.12.2026, находка 44, вариант А).
//!
//! Предел у связи «кость — мягкая клетка» кость не мнёт: поправку берёт мягкая клетка, а её импульс с обратным знаком
//! копится на клетке кости (`bone_kick_x/y`, масса × сдвиг). После последнего прохода пределов подшага каждая задетая
//! кость получает его как твёрдое тело: сдвиг на ΣJ/M и поворот на Στ/I вокруг центра масс (поворот вторым порядком:
//! sin ≈ θ, cos − 1 ≈ −θ²/2). Копить на клетке, а не на кости: кость у границы блока набирает отдачу в блоках одной
//! чётности на разных воркерах, у клетки же порядок слагаемых один при любом числе воркеров — биты одни.
//!
//! Задетые кости отмечает список своего потока (`BoneKickSink`): мир, черновик воркера, тень острова. Приложение
//! обходит все списки; кость из двух списков во второй раз видит нулевую отдачу и ничего не пишет. Арифметика и
//! порядок — как в Kotlin, побитово.

use crate::params::SPIN_MIN_ARM;
use crate::state::BodyState;

/// `BoneKickSink`: кости с отдачей у одного потока — без повторов, в порядке первой отдачи. Пишет только свой поток.
pub struct BoneKickSink {
    stamp: Vec<i32>,
    pass: i32,
    pub items: Vec<i32>,
    pub count: usize,
    /// Отдач с последнего слияния в `bone_kick_hits`.
    pub kicks: i64,
}

impl Default for BoneKickSink {
    fn default() -> Self {
        BoneKickSink { stamp: Vec::new(), pass: 1, items: Vec::with_capacity(16), count: 0, kicks: 0 }
    }
}

impl BoneKickSink {
    #[inline]
    pub fn note(&mut self, b: usize) {
        self.kicks += 1;
        if b >= self.stamp.len() {
            let len = (b + 1).max(self.stamp.len() * 2).max(64);
            self.stamp.resize(len, 0);
        }
        if self.stamp[b] == self.pass {
            return;
        }
        self.stamp[b] = self.pass;
        if self.count < self.items.len() {
            self.items[self.count] = b as i32;
        } else {
            self.items.push(b as i32);
        }
        self.count += 1;
    }

    pub fn clear(&mut self) {
        self.count = 0;
        self.pass = self.pass.wrapping_add(1);
    }
}

/// Массивы приложения отдачи — поля состояния, взятые раздельно (список потока при этом свой).
struct KickArrays<'a> {
    rigid_bones: &'a [Vec<i32>],
    px: &'a mut [f32],
    py: &'a mut [f32],
    inv: &'a [f32],
    bone_of: &'a [i32],
    kx: &'a mut [f32],
    ky: &'a mut [f32],
    link_scale: f32,
    hits: i64,
    bones: i64,
    cells: i64,
}

impl KickArrays<'_> {
    /// `applyBoneKicksOf`.
    fn apply_sink(&mut self, sink: &mut BoneKickSink) {
        if sink.kicks == 0 {
            return;
        }
        self.hits += sink.kicks;
        sink.kicks = 0;
        for x in 0..sink.count {
            self.apply_bone(sink.items[x] as usize);
        }
        sink.clear();
    }

    /// `applyBoneKick`: кость [b] получает накопленную на её клетках отдачу — сдвиг центра масс на ΣJ/M и поворот на
    /// Στ/I. Двигаются только подвижные клетки кости (обратная масса больше нуля, кость включена); гасится отдача всех.
    fn apply_bone(&mut self, b: usize) {
        let rigid = self.rigid_bones;
        let ids = &rigid[b];
        if ids.is_empty() {
            return;
        }
        let bi = b as i32;
        let px = &mut *self.px;
        let py = &mut *self.py;
        let inv = self.inv;
        let bo = self.bone_of;
        let kx = &mut *self.kx;
        let ky = &mut *self.ky;
        let ox = px[ids[0] as usize];
        let oy = py[ids[0] as usize];
        let mut m = 0.0f32;
        let mut mx = 0.0f32;
        let mut my = 0.0f32;
        let mut mr2 = 0.0f32;
        let mut jx = 0.0f32;
        let mut jy = 0.0f32;
        let mut tq = 0.0f32;
        for &i in ids.iter() {
            let i = i as usize;
            let rx = px[i] - ox;
            let ry = py[i] - oy;
            let kxi = kx[i];
            let kyi = ky[i];
            if kxi != 0.0 || kyi != 0.0 {
                kx[i] = 0.0;
                ky[i] = 0.0;
                jx += kxi;
                jy += kyi;
                tq += rx * kyi - ry * kxi;
            }
            let w = inv[i];
            if w <= 0.0 || bo[i] != bi {
                continue;
            }
            let mi = 1.0f32 / w;
            m += mi;
            mx += mi * rx;
            my += mi * ry;
            mr2 += mi * (rx * rx + ry * ry);
        }
        // Второй раз из другого списка — отдача уже приложена; кость без подвижных клеток стоит на опоре.
        if m <= 0.0 || (jx == 0.0 && jy == 0.0 && tq == 0.0) {
            return;
        }
        let cx = mx / m;
        let cy = my / m;
        let inertia = mr2 - m * (cx * cx + cy * cy);
        let torque = tq - (cx * jy - cy * jx);
        let tx = jx / m;
        let ty = jy / m;
        let arm = SPIN_MIN_ARM * self.link_scale;
        let angle = if inertia > m * (arm * arm) { torque / inertia } else { 0.0 };
        let sin = angle;
        let cos_minus_one = -0.5f32 * angle * angle;
        let mut moved = 0i64;
        for &i in ids.iter() {
            let i = i as usize;
            let w = inv[i];
            if w <= 0.0 || bo[i] != bi {
                continue;
            }
            let rx = px[i] - ox - cx;
            let ry = py[i] - oy - cy;
            px[i] += tx + cos_minus_one * rx - sin * ry;
            py[i] += ty + sin * rx + cos_minus_one * ry;
            moved += 1;
        }
        self.bones += 1;
        self.cells += moved;
    }
}

impl BodyState {
    /// `ensureBoneKicks`: накопители по числу частиц — до островов и подшагов, в потоке мира (тени делят буфер).
    pub fn ensure_bone_kicks(&mut self) {
        if self.bone_kick_x.len() >= self.n {
            return;
        }
        self.bone_kick_x = vec![0.0; self.n];
        self.bone_kick_y = vec![0.0; self.n];
    }

    /// `applyBoneKicks`: отдача предела — задетым костям, как твёрдым телам. После последнего прохода пределов
    /// подшага, до касаний: список мира (или тени), затем черновики воркеров по порядку.
    pub fn apply_bone_kicks(&mut self) {
        let BodyState {
            bone_kick_sink, parallel, rigid_bones, px, py, inv_mass, bone_of, bone_kick_x, bone_kick_y, link_scale, ..
        } = self;
        let mut a = KickArrays {
            rigid_bones,
            px,
            py,
            inv: inv_mass,
            bone_of,
            kx: bone_kick_x,
            ky: bone_kick_y,
            link_scale: *link_scale,
            hits: 0,
            bones: 0,
            cells: 0,
        };
        a.apply_sink(bone_kick_sink);
        for s in parallel.scratch.iter_mut() {
            a.apply_sink(&mut s.bone_kicks);
        }
        let (hits, bones, cells) = (a.hits, a.bones, a.cells);
        self.bone_kick_hits += hits;
        self.bone_kick_bones += bones;
        self.bone_kick_cells += cells;
    }

    /// `dropBoneKicks`: откат острова — отдача, накопленная тенью до события, гаснет (остров пойдёт с миром заново).
    pub fn drop_bone_kicks(&mut self) {
        let BodyState { bone_kick_sink, rigid_bones, bone_kick_x, bone_kick_y, .. } = self;
        for x in 0..bone_kick_sink.count {
            for &i in rigid_bones[bone_kick_sink.items[x] as usize].iter() {
                bone_kick_x[i as usize] = 0.0;
                bone_kick_y[i as usize] = 0.0;
            }
        }
        bone_kick_sink.kicks = 0;
        bone_kick_sink.clear();
    }
}
