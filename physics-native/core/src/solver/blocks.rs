//! Блоки решателя — `solver/ConstraintBlocks.kt` и `solver/DenseBlockIndex.kt`.
//!
//! Частицы режутся на блоки по ~1000 подряд в пределах тела; ограничение, чьи концы в
//! одном блоке, решается в нём, иначе — в наборе шва своего тела. Чётные и нечётные блоки
//! независимы, поэтому их можно раздать воркерам без замков.

/// Блок пары частиц: свой, если оба конца в одном блоке, иначе шов тела.
#[inline]
pub fn block_of2(particle_block: &[i32], seam_bucket: &[i32], a: i32, b: i32) -> i32 {
    let pa = particle_block[a as usize];
    if pa == particle_block[b as usize] { pa } else { seam_bucket[pa as usize] }
}

#[inline]
pub fn block_of3(particle_block: &[i32], seam_bucket: &[i32], a: i32, b: i32, c: i32) -> i32 {
    let block = block_of2(particle_block, seam_bucket, a, b);
    if block == particle_block[c as usize] { block } else { seam_bucket[particle_block[a as usize] as usize] }
}

/// Список по блокам на двусвязных списках (`BlockIndex`).
#[derive(Clone, Debug)]
pub struct BlockIndex {
    pub head: Vec<i32>,
    pub tail: Vec<i32>,
    pub next: Vec<i32>,
    pub prev: Vec<i32>,
    pub owner: Vec<i32>,
    dense_items: Vec<Vec<i32>>,
    dense_dirty: Vec<bool>,
    pub dense_count: Vec<i32>,
    // ПОРЯДОК ПО ЦВЕТАМ (`BlockIndex.colorItems`, закон с 27.11, color_order.rs): номера блока по цветам, пересобираются
    // лениво после любой правки блока (те же места, что dense_dirty). Блок обходит один воркер — гонки нет.
    color_items: Vec<Vec<i32>>,
    pub color_count: Vec<i32>,
    color_stale: Vec<bool>,
    /// Набор, куда после сборки дописали номер меньше хвостового (`unsorted`; задача «без пересборок мира», 28.11.2026):
    /// полная сборка кладёт номера по возрастанию, и дописывание тела вместо неё выравнивает такие наборы
    /// ([Self::sort_unsorted]).
    unsorted: Vec<bool>,
    unsorted_list: Vec<i32>,
    unsorted_n: usize,
}

impl BlockIndex {
    pub fn new(capacity: usize, blocks: usize) -> BlockIndex {
        // Массивы по номеру записи — с запасом ёмкости (crate::capacity): новое тело после уплотнения или полной сборки
        // растит их без нового выделения и копии всех записей мира (01.12.2026, A21s 100k: часть «блоки» вызова нового
        // тела — 11 мс, почти всё — такие копии).
        use crate::capacity::cap_vec;
        BlockIndex {
            head: vec![-1; blocks],
            tail: vec![-1; blocks],
            next: cap_vec(-1, capacity),
            prev: cap_vec(-1, capacity),
            owner: cap_vec(-1, capacity),
            dense_items: vec![Vec::new(); blocks],
            dense_dirty: vec![true; blocks],
            dense_count: vec![0; blocks],
            color_items: vec![Vec::new(); blocks],
            color_count: vec![0; blocks],
            color_stale: vec![true; blocks],
            unsorted: vec![false; blocks],
            unsorted_list: vec![0; 16],
            unsorted_n: 0,
        }
    }

    fn mark_unsorted(&mut self, b: usize) {
        self.unsorted[b] = true;
        if self.unsorted_n == self.unsorted_list.len() {
            let cap = (self.unsorted_n * 2).max(16);
            self.unsorted_list.resize(cap, 0);
        }
        self.unsorted_list[self.unsorted_n] = b as i32;
        self.unsorted_n += 1;
    }

    /// `shiftBuckets`: наборы швов [old_seam, old_buckets) — на [delta] номеров дальше, всего наборов [new_buckets]
    /// (дописанное тело). Владельцы элементов сдвинутых наборов переписываются.
    pub fn shift_buckets(&mut self, old_seam: usize, old_buckets: usize, delta: usize, new_buckets: usize) {
        self.head.resize(new_buckets, -1);
        self.tail.resize(new_buckets, -1);
        self.dense_items.resize(new_buckets, Vec::new());
        self.dense_dirty.resize(new_buckets, true);
        self.dense_count.resize(new_buckets, 0);
        self.color_items.resize(new_buckets, Vec::new());
        self.color_count.resize(new_buckets, 0);
        self.color_stale.resize(new_buckets, true);
        self.unsorted.resize(new_buckets, false);
        if delta > 0 {
            for b in (old_seam..old_buckets).rev() {
                let nb = b + delta;
                self.head[nb] = self.head[b];
                self.tail[nb] = self.tail[b];
                self.dense_items[nb] = std::mem::take(&mut self.dense_items[b]);
                self.dense_dirty[nb] = self.dense_dirty[b];
                self.dense_count[nb] = self.dense_count[b];
                self.color_items[nb] = std::mem::take(&mut self.color_items[b]);
                self.color_count[nb] = self.color_count[b];
                self.color_stale[nb] = self.color_stale[b];
                self.unsorted[nb] = self.unsorted[b];
                self.head[b] = -1;
                self.tail[b] = -1;
                self.dense_dirty[b] = true;
                self.dense_count[b] = 0;
                self.color_count[b] = 0;
                self.color_stale[b] = true;
                self.unsorted[b] = false;
                let mut c = self.head[nb];
                while c >= 0 {
                    self.owner[c as usize] = nb as i32;
                    c = self.next[c as usize];
                }
            }
        }
        for k in 0..self.unsorted_n {
            if self.unsorted_list[k] as usize >= old_seam {
                self.unsorted_list[k] += delta as i32;
            }
        }
    }

    /// `sortUnsorted`: списки наборов, куда дописывали не по возрастанию, — по возрастанию номеров (как их кладёт полная
    /// сборка). Плотная копия и раскраска таких наборов — заново.
    pub fn sort_unsorted(&mut self) {
        let mut scratch: Vec<i32> = Vec::new();
        for k in 0..self.unsorted_n {
            let b = self.unsorted_list[k] as usize;
            if !self.unsorted[b] {
                continue;
            }
            self.unsorted[b] = false;
            scratch.clear();
            let mut c = self.head[b];
            while c >= 0 {
                scratch.push(c);
                c = self.next[c as usize];
            }
            scratch.sort_unstable();
            let mut p: i32 = -1;
            for &id in &scratch {
                self.prev[id as usize] = p;
                if p < 0 {
                    self.head[b] = id;
                } else {
                    self.next[p as usize] = id;
                }
                p = id;
            }
            if p >= 0 {
                self.next[p as usize] = -1;
                self.tail[b] = p;
            }
            self.dense_dirty[b] = true;
            self.color_stale[b] = true;
        }
        self.unsorted_n = 0;
    }

    #[inline]
    pub fn color_stale(&self, block: usize) -> bool {
        self.color_stale[block]
    }

    /// Номера блока по цветам (их `color_count[block]`; дальше — старые записи).
    #[inline]
    pub fn color_items(&self, block: usize) -> &[i32] {
        &self.color_items[block]
    }

    /// `coloredBends`/`coloredFlaps`: раскрасить плотный список блока ([particles] — частицы ограничения). Место —
    /// `colorTarget`: растёт вдвое против нужного, старые записи затираются.
    pub fn color_block(&mut self, block: usize, mask: &mut [u64], particles: impl Fn(i32, &mut [i32; 4]) -> usize) {
        let t0 = crate::lap::now_ns();
        self.dense(block);
        let m = self.dense_count[block] as usize;
        if self.color_items[block].len() < m {
            self.color_items[block] = vec![0; m * 2];
        }
        let live =
            crate::solver::color_order::color_order(&self.dense_items[block], 0, m, &mut self.color_items[block], 0, mask, particles);
        self.color_count[block] = live;
        self.color_stale[block] = false;
        crate::solver::color_order::note_color_time(t0);
    }

    /// Плотная копия блока: пересобирается, только если список менялся.
    pub fn dense(&mut self, block: usize) -> &[i32] {
        if self.dense_dirty[block] {
            let mut size = 0usize;
            let mut c = self.head[block];
            while c >= 0 {
                size += 1;
                c = self.next[c as usize];
            }
            if self.dense_items[block].len() < size {
                self.dense_items[block] = vec![0; size * 2];
            }
            let items = &mut self.dense_items[block];
            let mut k = 0;
            c = self.head[block];
            while c >= 0 {
                items[k] = c;
                k += 1;
                c = self.next[c as usize];
            }
            self.dense_count[block] = size as i32;
            self.dense_dirty[block] = false;
        }
        &self.dense_items[block][..self.dense_count[block] as usize]
    }

    /// Плотный список блока — на время обхода, во время которого события меняют только связный список (Kotlin читает
    /// тот же массив без копии). Вернуть — [put_dense].
    pub fn take_dense(&mut self, block: usize) -> Vec<i32> {
        std::mem::take(&mut self.dense_items[block])
    }

    pub fn put_dense(&mut self, block: usize, items: Vec<i32>) {
        if self.dense_items[block].is_empty() {
            self.dense_items[block] = items;
        }
    }

    pub fn clear(&mut self) {
        self.head.fill(-1);
        self.tail.fill(-1);
        self.owner.fill(-1);
        self.dense_dirty.fill(true);
        self.color_stale.fill(true);
        self.unsorted.fill(false);
        self.unsorted_n = 0;
    }

    pub fn add(&mut self, id: i32, block: i32) {
        let idu = id as usize;
        if idu >= self.owner.len() {
            self.grow(idu + 1);
        }
        if self.owner[idu] >= 0 {
            return;
        }
        let b = block as usize;
        let last = self.tail[b];
        if last >= 0 && id < last && !self.unsorted[b] {
            self.mark_unsorted(b);
        }
        self.owner[idu] = block;
        self.next[idu] = -1;
        self.prev[idu] = self.tail[b];
        self.dense_dirty[b] = true;
        self.color_stale[b] = true;
        if self.tail[b] < 0 {
            self.head[b] = id;
        } else {
            let t = self.tail[b] as usize;
            self.next[t] = id;
        }
        self.tail[b] = id;
    }

    pub fn remove(&mut self, id: i32) {
        let idu = id as usize;
        if idu >= self.owner.len() {
            return;
        }
        let block = self.owner[idu];
        if block < 0 {
            return;
        }
        let b = block as usize;
        self.dense_dirty[b] = true;
        self.color_stale[b] = true;
        let p = self.prev[idu];
        let q = self.next[idu];
        if p < 0 {
            self.head[b] = q;
        } else {
            self.next[p as usize] = q;
        }
        if q < 0 {
            self.tail[b] = p;
        } else {
            self.prev[q as usize] = p;
        }
        self.owner[idu] = -1;
    }

    pub fn move_item(&mut self, from: i32, to: i32) {
        if from == to {
            return;
        }
        self.remove(to);
        let (fu, tu) = (from as usize, to as usize);
        // Номер за длиной массива в индекс не добавляли (как в remove): переносить нечего. Перенумерация зовёт перенос для
        // всех связей подряд, а индекс пределов растёт, только когда в него кладут номер больше длины (01.12.2026: с
        // ростом в полтора раза вместо двух это стало видно на малом мире — RustPackingTailParityTest).
        if fu >= self.owner.len() {
            return;
        }
        let block = self.owner[fu];
        if block < 0 {
            return;
        }
        let b = block as usize;
        self.dense_dirty[b] = true;
        self.color_stale[b] = true;
        self.owner[tu] = block;
        self.prev[tu] = self.prev[fu];
        self.next[tu] = self.next[fu];
        if self.prev[tu] < 0 {
            self.head[b] = to;
        } else {
            let p = self.prev[tu] as usize;
            self.next[p] = to;
        }
        if self.next[tu] < 0 {
            self.tail[b] = to;
        } else {
            let q = self.next[tu] as usize;
            self.prev[q] = to;
        }
        self.owner[fu] = -1;
        // Новый номер на старом месте может встать не по возрастанию (место контура, перенесённое на удалённое).
        let (p, q) = (self.prev[tu], self.next[tu]);
        if ((p >= 0 && p > to) || (q >= 0 && q < to)) && !self.unsorted[b] {
            self.mark_unsorted(b);
        }
    }

    fn grow(&mut self, need: usize) {
        let old = self.owner.len();
        // Длина — в полтора раза (crate::capacity::grown), как запас ёмкости массивов: рост укладывается в выделенное.
        let size = need.max(crate::capacity::grown(old));
        self.owner.resize(size, -1);
        self.next.resize(size, 0);
        self.prev.resize(size, 0);
    }
}

/// Плотный список по блокам (`DenseBlockIndex`): связи и треугольники подряд по блоку.
#[derive(Clone, Debug)]
pub struct DenseBlockIndex {
    pub start: Vec<i32>,
    pub count: Vec<i32>,
    pub live_count: Vec<i32>,
    pub items: Vec<i32>,
    pub owner: Vec<i32>,
    position: Vec<i32>,
    dirty: Vec<bool>,
    dirty_blocks: Vec<i32>,
    dirty_count: usize,
    // ПОРЯДОК ПО ЦВЕТАМ (`DenseBlockIndex.colorItems`, закон с 27.11, color_order.rs): живые номера блока, переложенные
    // по цветам, — в той же раскладке, что items (сегмент блока с start[b]), их число — color_count[b]. Пересобираются
    // лениво, при первом обходе после правки блока; блок обходит один воркер — гонки нет. Без цветов массив пустой.
    pub color_items: Vec<i32>,
    pub color_count: Vec<i32>,
    color_stale: Vec<bool>,
    /// Порядок по цветам включён ([enable_colors]) — отдельным признаком, а не непустым [color_items] (`colorsOn`,
    /// Kotlin 6ea8be49): у набора без единого элемента (первое тело мира — верёвка, треугольников нет) массив пуст и при
    /// включённом порядке, и тело с треугольниками, дописанное потом, оставалось без места под раскраску — решатель
    /// падал на первом тике. Полная сборка заводила место заново на каждом теле.
    pub colors_on: bool,
    /// Конец занятой части [items] (`itemsEnd`): за ним — место под сегменты дописанных наборов. ДОПИСЫВАНИЕ (задача
    /// «без пересборок мира», 28.11.2026): новое тело получает свои наборы, их сегменты ложатся в конец [items]
    /// ([append_segments]); сегменты старых наборов не трогаются. Сегменты наборов не обязаны лежать подряд в порядке
    /// номеров набора — обход читает набор от start[b]. Наборы швов сдвигаются на число новых блоков
    /// ([shift_buckets]), как их номера при полной сборке.
    items_end: i32,
}

impl DenseBlockIndex {
    pub fn new(capacity: usize, blocks: usize) -> DenseBlockIndex {
        // По номеру записи — с запасом ёмкости, как у BlockIndex::new.
        use crate::capacity::cap_vec;
        DenseBlockIndex {
            start: vec![0; blocks],
            count: vec![0; blocks],
            live_count: vec![0; blocks],
            items: cap_vec(0, capacity),
            owner: cap_vec(-1, capacity),
            position: cap_vec(-1, capacity),
            dirty: vec![false; blocks],
            dirty_blocks: vec![0; blocks],
            dirty_count: 0,
            color_items: Vec::new(),
            color_count: vec![0; blocks],
            color_stale: vec![true; blocks],
            colors_on: false,
            items_end: 0,
        }
    }

    /// `shiftBuckets`: наборы швов [old_seam, old_buckets) — на [delta] номеров дальше (перед ними встали новые
    /// блоки), всего наборов — [new_buckets]; новые наборы пусты. Владельцы элементов швов переписываются: O(элементов
    /// швов).
    pub fn shift_buckets(&mut self, old_seam: usize, old_buckets: usize, delta: usize, new_buckets: usize) {
        self.start.resize(new_buckets, 0);
        self.count.resize(new_buckets, 0);
        self.live_count.resize(new_buckets, 0);
        self.color_count.resize(new_buckets, 0);
        self.dirty.resize(new_buckets, false);
        self.color_stale.resize(new_buckets, true);
        // Сверху вниз: место b + delta уже освобождено ходом прежнего набора, поэтому перекрытие безопасно.
        if delta > 0 {
            for b in (old_seam..old_buckets).rev() {
                let nb = b + delta;
                self.start[nb] = self.start[b];
                self.count[nb] = self.count[b];
                self.live_count[nb] = self.live_count[b];
                self.color_count[nb] = self.color_count[b];
                self.dirty[nb] = self.dirty[b];
                self.color_stale[nb] = self.color_stale[b];
                self.start[b] = 0;
                self.count[b] = 0;
                self.live_count[b] = 0;
                self.color_count[b] = 0;
                self.dirty[b] = false;
                self.color_stale[b] = true;
                let from = self.start[nb] as usize;
                let to = from + self.count[nb] as usize;
                for slot in from..to {
                    let id = self.items[slot];
                    if id >= 0 {
                        self.owner[id as usize] = nb as i32;
                    }
                }
            }
        }
        // Новые наборы швов в хвосте — пустые, раскраска с нуля.
        for b in old_buckets + delta..new_buckets {
            self.color_stale[b] = true;
        }
        if self.dirty_blocks.len() < new_buckets {
            self.dirty_blocks.resize(new_buckets, 0);
        }
        for k in 0..self.dirty_count {
            if self.dirty_blocks[k] as usize >= old_seam {
                self.dirty_blocks[k] += delta as i32;
            }
        }
    }

    /// `growItems`: ёмкость по номерам элементов до [capacity].
    pub fn grow_items(&mut self, capacity: usize) {
        if self.owner.len() >= capacity {
            return;
        }
        self.owner.resize(capacity, -1);
        self.position.resize(capacity, -1);
        if self.items.len() < capacity {
            self.items.resize(capacity, 0);
        }
        if self.colors_on && self.color_items.len() < self.items.len() {
            self.color_items.resize(self.items.len(), 0);
        }
    }

    /// `appendSegments`: сегменты элементов [from_id, to_id) — все они в новых наборах (owner задан add): новые блоки
    /// [block_from, block_to) и новые наборы швов [seam_from, seam_to). Сегменты — в конец занятой части, элементы в
    /// порядке номеров: так их положила бы полная сборка внутри набора.
    pub fn append_segments(&mut self, from_id: usize, to_id: usize, block_from: usize, block_to: usize, seam_from: usize, seam_to: usize) {
        for id in from_id..to_id {
            let b = self.owner[id];
            if b >= 0 {
                self.count[b as usize] += 1;
            }
        }
        let mut offset = self.items_end;
        for b in (block_from..block_to).chain(seam_from..seam_to) {
            self.start[b] = offset;
            offset += self.count[b];
            self.count[b] = 0;
        }
        if offset as usize > self.items.len() {
            let cap = (offset as usize).max(crate::capacity::grown(self.items.len()));
            self.items.resize(cap, 0);
        }
        if self.colors_on && self.color_items.len() < self.items.len() {
            self.color_items.resize(self.items.len(), 0);
        }
        self.items_end = offset;
        for id in from_id..to_id {
            let b = self.owner[id];
            if b < 0 {
                continue;
            }
            let bu = b as usize;
            let dst = (self.start[bu] + self.count[bu]) as usize;
            self.count[bu] += 1;
            self.items[dst] = id as i32;
            self.position[id] = dst as i32;
        }
        for b in (block_from..block_to).chain(seam_from..seam_to) {
            self.live_count[b] = self.count[b];
            self.color_stale[b] = true;
        }
    }

    /// `enableColors`: место под порядок по цветам. Только при сборке раскладки, в одном потоке.
    pub fn enable_colors(&mut self) {
        self.colors_on = true;
        if self.color_items.len() != self.items.len() {
            self.color_items = crate::capacity::cap_vec(0, self.items.len());
        }
        self.color_stale.fill(true);
    }

    #[inline]
    pub fn color_stale(&self, block: usize) -> bool {
        self.color_stale[block]
    }

    /// `adoptColors`: раскраска набора [block], перенесённая при уплотнении мира (block_transfer.rs): [m] номеров [src] с
    /// [src_from], переведённых картой [map]. Только после [Self::finish_build] и [Self::enable_colors], когда набор — ровно
    /// эти номера по этой карте в том же порядке: раскраска — функция порядка набора и общих частиц, перенумерация её не
    /// меняет.
    pub fn adopt_colors(&mut self, block: usize, src: &[i32], src_from: usize, m: usize, map: &[i32]) {
        let from = self.start[block] as usize;
        let dst = &mut self.color_items[from..from + m];
        let src = &src[src_from..src_from + m];
        for k in 0..m {
            dst[k] = map[src[k] as usize];
        }
        self.color_count[block] = m as i32;
        self.color_stale[block] = false;
    }

    /// `coloredLinks`/`coloredAreas`: раскрасить сегмент блока ([particles] — частицы ограничения).
    pub fn color_block(&mut self, block: usize, mask: &mut [u64], particles: impl Fn(i32, &mut [i32; 4]) -> usize) {
        let t0 = crate::lap::now_ns();
        let from = self.start[block] as usize;
        let m = self.count[block] as usize;
        let live = crate::solver::color_order::color_order(&self.items, from, m, &mut self.color_items, from, mask, particles);
        self.color_count[block] = live;
        self.color_stale[block] = false;
        crate::solver::color_order::note_color_time(t0);
    }

    pub fn clear(&mut self) {
        self.owner.fill(-1);
        self.position.fill(-1);
        self.count.fill(0);
        self.live_count.fill(0);
        self.dirty.fill(false);
        self.dirty_count = 0;
        self.color_stale.fill(true);
        self.items_end = 0;
    }

    #[inline]
    pub fn add(&mut self, id: i32, block: i32) {
        self.owner[id as usize] = block;
    }

    pub fn finish_build(&mut self) {
        self.count.fill(0);
        for &b in &self.owner {
            if b >= 0 {
                self.count[b as usize] += 1;
            }
        }
        let mut offset = 0;
        for b in 0..self.count.len() {
            self.start[b] = offset;
            offset += self.count[b];
            self.count[b] = 0;
        }
        self.items_end = offset;
        for slot in 0..self.owner.len() {
            let id = slot;
            let b = self.owner[id];
            if b < 0 {
                continue;
            }
            let b = b as usize;
            let dst = (self.start[b] + self.count[b]) as usize;
            self.count[b] += 1;
            self.items[dst] = id as i32;
            self.position[id] = dst as i32;
        }
        self.live_count.copy_from_slice(&self.count);
        self.color_stale.fill(true);
    }

    pub fn remove(&mut self, id: i32) {
        let idu = id as usize;
        let b = self.owner[idu];
        if b < 0 {
            return;
        }
        let bu = b as usize;
        let pos = self.position[idu] as usize;
        self.items[pos] = -1;
        self.position[idu] = -1;
        self.owner[idu] = -1;
        self.live_count[bu] -= 1;
        self.color_stale[bu] = true;
        if !self.dirty[bu] {
            self.dirty[bu] = true;
            self.dirty_blocks[self.dirty_count] = b;
            self.dirty_count += 1;
        }
    }

    pub fn move_item(&mut self, from: i32, to: i32) {
        if from == to {
            return;
        }
        self.remove(to);
        let (fu, tu) = (from as usize, to as usize);
        let b = self.owner[fu];
        if b < 0 {
            return;
        }
        let slot = self.position[fu];
        self.items[slot as usize] = to;
        self.owner[tu] = b;
        self.position[tu] = slot;
        self.owner[fu] = -1;
        self.position[fu] = -1;
        self.color_stale[b as usize] = true;
    }

    pub fn pack_dirty(&mut self) {
        for k in 0..self.dirty_count {
            let b = self.dirty_blocks[k] as usize;
            let begin = self.start[b];
            let end = begin + self.count[b];
            let mut write = begin;
            for read in begin..end {
                let id = self.items[read as usize];
                if id >= 0 {
                    self.items[write as usize] = id;
                    self.position[id as usize] = write;
                    write += 1;
                }
            }
            self.count[b] = write - self.start[b];
            self.dirty[b] = false;
        }
        self.dirty_count = 0;
    }
}

/// Раскладка блоков и списки ограничений по ним (`ConstraintBlocks`).
#[derive(Clone, Debug)]
pub struct ConstraintBlocks {
    pub particle_block: Vec<i32>,
    pub first_particle: Vec<i32>,
    pub block_count: usize,
    pub seam: usize,
    pub buckets: usize,
    pub seam_bucket: Vec<i32>,
    pub body_run_of: Vec<i32>,
    pub body_runs: usize,
    pub serial_block: Vec<bool>,
    pub serial_blocks: i32,
    pub links: DenseBlockIndex,
    pub areas: DenseBlockIndex,
    pub limits: BlockIndex,
    pub bones: BlockIndex,
    pub bends: BlockIndex,
    pub flaps: BlockIndex,
    pub edges: BlockIndex,
    pub triangle_slot: Vec<i32>,
    limit_queue: Vec<i32>,
    active_limit_block: i32,
    queue_size: usize,
    pub dispatch_order: [Vec<i32>; 2],
    pub awake: Vec<i32>,
    pub near_items: Vec<Vec<i32>>,
    pub near_count: Vec<i32>,
    // Общий проход пределов по наборам: края, открытые разрывом в проходе, — в его хвост (находка 42).
    limit_pass_on: bool,
    limit_pass_id: i32,
    limit_pass_mark: Vec<i32>,
    pub pass_added: Vec<i32>,
    pub pass_added_n: usize,
    /// ОБЛАСТЬ ТИКА (острова, `docs/physics/islands.md`): область набора — [SCOPE_WORLD] мир, k ≥ 0 остров k; и
    /// область, которую сейчас обходят стадии ([SCOPE_ALL] — все наборы, как без островов). Наборы чужой области
    /// стадии пропускают, как спящий блок. Без островов все наборы — мира, обход прежний.
    pub bucket_scope: Vec<i32>,
    pub scope: i32,
    /// Вид острова (`islandView`, solver/islands.rs): блоки и швы острова по возрастанию — обход «по всем наборам» у
    /// вида идёт по ним (тот же порядок, что отбор [active] по всем наборам, без прохода по чужим).
    pub island_view: bool,
    pub island_blocks: Vec<i32>,
    pub island_seams: Vec<i32>,
    /// Порядок по цветам (`colorMask`, закон с 27.11, color_order.rs): занятые цвета частицы при раскраске набора, по
    /// биту на цвет; между раскрасками — нули. Наборы, которые раскрашиваются одновременно (блоки одной чётности, швы
    /// разных тел, острова), частиц не делят, поэтому массив общий (и у тени острова — тот же). Без цветов пустой.
    pub color_mask: Vec<u64>,
    // --- ПРОДОЛЖЕНИЕ РАЗБИЕНИЯ (дописывание тела, задача «без пересборок мира», 28.11.2026) ---
    // Состояние разбиения на последней частице: append_particles продолжает тот же цикл на дописанных частицах, и
    // выходит то же, что дала бы полная сборка — номера кусков и блоков идут подряд, прежние частицы блоков не меняют.
    block_size: i32,
    /// Частиц в последнем блоке.
    tail_size: i32,
    /// Кусок (`bakedBodies`) последней частицы и одиночка ли он.
    tail_body: i32,
    tail_single: bool,
    /// Кусков всего: дописанные получают номера дальше.
    pub body_labels: i32,
    /// Наборов швов, выданных телам из нескольких блоков (первый совпадает с общим seam).
    seam_sets: usize,
    /// Первый набор швов, куда могут лечь связи дописанного тела ([append_particles]): дальше — только новые.
    pub appended_seam_from: usize,
}

/// `shifted` (appendParticles): значения по наборам при дописывании тела — блоки [0, old_seam) на месте, швы
/// [old_seam, old_buckets) на [delta] дальше, остальное (новые блоки и новые наборы швов) — [fill].
fn shift_per_bucket(a: &mut Vec<i32>, old_seam: usize, old_buckets: usize, delta: usize, new_buckets: usize, fill: i32) {
    let mut r = vec![fill; new_buckets];
    r[..old_seam].copy_from_slice(&a[..old_seam]);
    r[old_seam + delta..old_buckets + delta].copy_from_slice(&a[old_seam..old_buckets]);
    *a = r;
}

/// Номер области: мир (всё, кроме островов) и все наборы сразу (`TickScope.kt`).
pub const SCOPE_WORLD: i32 = -1;
pub const SCOPE_ALL: i32 = -2;

/// Свои части вида острова (`islandView`): очередь пределов блока, края прохода, блоки и швы острова. Живут в
/// комплекте воркера между тиками; на время тика — внутри побитовой копии раскладки мира.
#[derive(Default)]
pub struct LayoutOwn {
    limit_queue: Vec<i32>,
    pass_added: Vec<i32>,
    island_blocks: Vec<i32>,
    island_seams: Vec<i32>,
}

impl ConstraintBlocks {
    /// Вид острова поверх побитовой копии раскладки мира: свои части — из [own], остальное — общие массивы мира
    /// (остров пишет только свои наборы).
    ///
    /// # Safety
    /// `self` — побитовая копия раскладки мира: её Vec принадлежат миру. Прежние значения своих полей не
    /// освобождаются (ptr::write); копию нельзя освобождать — только вернуть свои части [remove_island_own].
    pub unsafe fn install_island_own(&mut self, own: &mut LayoutOwn) {
        unsafe {
            std::ptr::write(&mut self.limit_queue, std::mem::take(&mut own.limit_queue));
            std::ptr::write(&mut self.pass_added, std::mem::take(&mut own.pass_added));
            std::ptr::write(&mut self.island_blocks, std::mem::take(&mut own.island_blocks));
            std::ptr::write(&mut self.island_seams, std::mem::take(&mut own.island_seams));
        }
        if self.limit_queue.is_empty() {
            self.limit_queue = vec![0; 64];
        }
        if self.pass_added.is_empty() {
            self.pass_added = vec![0; 16];
        }
        self.island_view = true;
        self.reset_pass_state();
    }

    /// Свои части вида — обратно в [own]; после этого копию не трогать.
    ///
    /// # Safety
    /// Только после [install_island_own] на той же копии.
    pub unsafe fn remove_island_own(&mut self, own: &mut LayoutOwn) {
        unsafe {
            own.limit_queue = std::ptr::read(&self.limit_queue);
            own.pass_added = std::ptr::read(&self.pass_added);
            own.island_blocks = std::ptr::read(&self.island_blocks);
            own.island_seams = std::ptr::read(&self.island_seams);
        }
    }

    /// `setIsland`: вид обходит остров [k] — его блоки и швы (по возрастанию); проходы — с нуля.
    pub fn set_island(&mut self, k: i32, blocks: &[i32], seams: &[i32]) {
        self.scope = k;
        self.island_blocks.clear();
        self.island_blocks.extend_from_slice(blocks);
        self.island_seams.clear();
        self.island_seams.extend_from_slice(seams);
        self.reset_pass_state();
    }
}

/// Курсор обхода наборов текущей области (`forActive`, `forActiveBlocks`): обход по номеру курсора, а не замыканием —
/// стадия между шагами обхода берёт состояние целиком.
#[derive(Clone, Copy, Debug)]
pub struct BucketWalk {
    from: usize,
    to: usize,
    /// Только блоки этой чётности (`forActiveBlocks`); usize::MAX — наборы [from, to).
    parity: usize,
    k: usize,
    seams: bool,
}

impl ConstraintBlocks {
    /// `enableColors`: порядок по цветам на мире из [n] частиц. Только при сборке раскладки, в одном потоке.
    pub fn enable_colors(&mut self, n: usize) {
        if self.color_mask.len() != n {
            self.color_mask = crate::capacity::cap_vec(0, n);
        }
        self.links.enable_colors();
        self.areas.enable_colors();
    }

    /// `forActive`: наборы [from, to) по возрастанию, которые обходит текущая область.
    pub fn walk(&self, from: usize, to: usize) -> BucketWalk {
        BucketWalk { from, to, parity: usize::MAX, k: if self.island_view { 0 } else { from }, seams: false }
    }

    /// `forActiveBlocks`: блоки чётности [parity] по возрастанию, которые обходит текущая область.
    pub fn walk_blocks(&self, parity: usize) -> BucketWalk {
        BucketWalk { from: 0, to: self.block_count, parity, k: if self.island_view { 0 } else { parity }, seams: false }
    }

    /// Следующий набор обхода [w] или None.
    pub fn next_active(&self, w: &mut BucketWalk) -> Option<usize> {
        if !self.island_view {
            let step = if w.parity == usize::MAX { 1 } else { 2 };
            while w.k < w.to {
                let b = w.k;
                w.k += step;
                if self.active(b) {
                    return Some(b);
                }
            }
            return None;
        }
        // Вид острова: его блоки, потом (кроме обхода блоков) его швы — каждый список по возрастанию.
        if !w.seams {
            while w.k < self.island_blocks.len() {
                let b = self.island_blocks[w.k] as usize;
                w.k += 1;
                let fits = if w.parity == usize::MAX { b >= w.from && b < w.to } else { (b & 1) == w.parity };
                if fits && self.active(b) {
                    return Some(b);
                }
            }
            if w.parity != usize::MAX {
                return None;
            }
            w.seams = true;
            w.k = 0;
        }
        while w.k < self.island_seams.len() {
            let s = self.island_seams[w.k] as usize;
            w.k += 1;
            if s >= w.from && s < w.to && self.active(s) {
                return Some(s);
            }
        }
        None
    }
    pub fn new(
        n: usize,
        body_of: &[i32],
        block_size: i32,
        link_capacity: usize,
        triangle_capacity: usize,
        bone_count: usize,
    ) -> ConstraintBlocks {
        // По частице и по треугольнику — с запасом ёмкости (crate::capacity): новое тело растит их без копии всех.
        let mut particle_block = crate::capacity::cap_vec(0i32, n);
        let mut max_body = -1;
        for i in 0..n {
            if body_of[i] > max_body {
                max_body = body_of[i];
            }
        }
        let mut body_size = vec![0i32; (max_body + 1) as usize];
        for i in 0..n {
            if body_of[i] >= 0 {
                body_size[body_of[i] as usize] += 1;
            }
        }
        let mut block: i32 = -1;
        let mut size = block_size;
        let mut body: i32 = -1;
        let mut prev_single = false;
        for i in 0..n {
            let o = body_of[i];
            let single = o >= 0 && body_size[o as usize] == 1;
            if size == block_size || (o != body && !(single && prev_single)) {
                block += 1;
                size = 0;
            }
            body = o;
            prev_single = single;
            particle_block[i] = block;
            size += 1;
        }
        let (tail_size, tail_body, tail_single, body_labels) = (size, body, prev_single, max_body + 1);
        let block_count = (block + 1) as usize;
        let seam = block_count;
        let mut first_particle = vec![0i32; block_count + 1];
        for i in (0..n).rev() {
            first_particle[particle_block[i] as usize] = i as i32;
        }
        first_particle[block_count] = n as i32;
        // НАБОР ШВОВ — НА ТЕЛО, А НЕ НА ПРОГОН ПОДРЯД ИДУЩИХ БЛОКОВ (25.11.2026, находка 42): у генома из нескольких
        // несвязанных кусков частицы тела лежат вперемешку, и прогонов у него несколько — их швы шли бы в разные
        // наборы, а наборы швов идут по воркерам параллельно. Частицы без тела (-1) — в общем первом наборе.
        let mut seam_bucket = vec![0i32; block_count];
        let mut body_run_of = vec![0i32; block_count];
        let mut org_blocks = vec![0i32; (max_body + 2) as usize];
        for b in 0..block_count {
            org_blocks[(body_of[first_particle[b] as usize] + 1) as usize] += 1;
        }
        let mut org_seam = vec![-1i32; (max_body + 2) as usize];
        let mut org_run = vec![-1i32; (max_body + 2) as usize];
        let mut seams = 0usize;
        let mut runs = 0i32;
        for b in 0..block_count {
            let o = (body_of[first_particle[b] as usize] + 1) as usize;
            if org_run[o] < 0 {
                org_run[o] = runs;
                runs += 1;
                org_seam[o] = if o > 0 && org_blocks[o] > 1 {
                    let s = (seam + seams) as i32;
                    seams += 1;
                    s
                } else {
                    seam as i32
                };
            }
            seam_bucket[b] = org_seam[o];
            body_run_of[b] = org_run[o];
        }
        let buckets = seam + seams.max(1);
        ConstraintBlocks {
            particle_block,
            first_particle,
            block_count,
            seam,
            buckets,
            seam_bucket,
            body_run_of,
            body_runs: runs as usize,
            serial_block: vec![false; block_count],
            serial_blocks: 0,
            links: DenseBlockIndex::new(link_capacity, buckets),
            limits: BlockIndex::new(link_capacity, buckets),
            areas: DenseBlockIndex::new(triangle_capacity, buckets),
            bones: BlockIndex::new(bone_count, buckets),
            bends: BlockIndex::new(n.max(16), buckets),
            flaps: BlockIndex::new(n.max(16), buckets),
            edges: BlockIndex::new(n.max(16), buckets),
            triangle_slot: crate::capacity::cap_vec(-1, triangle_capacity),
            limit_queue: vec![0; link_capacity],
            active_limit_block: -1,
            queue_size: 0,
            dispatch_order: [Vec::new(), Vec::new()],
            awake: vec![0; block_count + 1],
            near_items: vec![Vec::new(); buckets],
            near_count: vec![0; buckets],
            limit_pass_on: false,
            limit_pass_id: 0,
            limit_pass_mark: Vec::new(),
            pass_added: vec![0; 16],
            pass_added_n: 0,
            bucket_scope: vec![SCOPE_WORLD; buckets],
            scope: SCOPE_WORLD,
            island_view: false,
            island_blocks: Vec::new(),
            island_seams: Vec::new(),
            color_mask: Vec::new(),
            block_size,
            tail_size,
            tail_body,
            tail_single,
            body_labels,
            seam_sets: seams,
            appended_seam_from: 0,
        }
    }

    /// `appendParticles`: ДОПИСАТЬ ЧАСТИЦЫ [n0, n) (тело в конце мира; задача «без пересборок мира», 28.11.2026) —
    /// тем же циклом разбиения, что в [new], с того места, где он остановился: блоки, их первые частицы, наборы швов
    /// и прогоны тел. [body_of] — куски дописанных частиц (`bakedBodies`) по месту i − n0, номера с [body_labels];
    /// [labels_end] — конец номеров. Старые блоки не меняются (последний может вырасти, если и он, и новые —
    /// одиночки); наборы швов сдвигаются на число новых блоков во всех индексах. Возвращает прежнее число блоков.
    pub fn append_particles(&mut self, n0: usize, n: usize, body_of: &[i32], labels_end: i32) -> usize {
        let base = self.body_labels;
        let labels = (labels_end - base) as usize;
        let mut body_size = vec![0i32; labels];
        for i in n0..n {
            body_size[(body_of[i - n0] - base) as usize] += 1;
        }
        if self.particle_block.len() < n {
            let cap = n.max(crate::capacity::grown(self.particle_block.len()));
            self.particle_block.resize(cap, 0);
        }
        let (old_blocks, old_seam, old_buckets) = (self.block_count, self.seam, self.buckets);
        let mut block = old_blocks as i32 - 1;
        let (mut size, mut body, mut prev_single) = (self.tail_size, self.tail_body, self.tail_single);
        for i in n0..n {
            let o = body_of[i - n0];
            let single = body_size[(o - base) as usize] == 1;
            if size == self.block_size || (o != body && !(single && prev_single)) {
                block += 1;
                size = 0;
            }
            body = o;
            prev_single = single;
            self.particle_block[i] = block;
            size += 1;
        }
        self.tail_size = size;
        self.tail_body = body;
        self.tail_single = prev_single;
        self.body_labels = labels_end;
        let new_blocks = (block + 1) as usize;
        let delta = new_blocks - old_blocks;
        self.first_particle.resize(new_blocks + 1, 0);
        for i in (n0..n).rev() {
            let b = self.particle_block[i];
            if b as usize >= old_blocks {
                self.first_particle[b as usize] = i as i32;
            }
        }
        self.first_particle[new_blocks] = n as i32;
        // Наборы швов и прогоны новых блоков; номера наборов швов старых блоков — на delta дальше.
        let new_seam = new_blocks;
        self.seam_bucket.resize(new_blocks, 0);
        self.body_run_of.resize(new_blocks, 0);
        for b in 0..old_blocks {
            self.seam_bucket[b] += delta as i32;
        }
        let mut org_blocks = vec![0i32; labels];
        for b in old_blocks..new_blocks {
            org_blocks[(body_of[self.first_particle[b] as usize - n0] - base) as usize] += 1;
        }
        let mut org_seam = vec![-1i32; labels];
        let mut org_run = vec![-1i32; labels];
        // Первое тело из нескольких блоков в мире получает общий набор seam (так нумерует и new): его сегмент до
        // этого пуст, и раскладывать его можно как новый.
        self.appended_seam_from = if self.seam_sets == 0 { new_seam } else { old_buckets + delta };
        for b in old_blocks..new_blocks {
            let o = (body_of[self.first_particle[b] as usize - n0] - base) as usize;
            if org_run[o] < 0 {
                org_run[o] = self.body_runs as i32;
                self.body_runs += 1;
                org_seam[o] = if org_blocks[o] > 1 {
                    let s = (new_seam + self.seam_sets) as i32;
                    self.seam_sets += 1;
                    s
                } else {
                    new_seam as i32
                };
            }
            self.seam_bucket[b] = org_seam[o];
            self.body_run_of[b] = org_run[o];
        }
        self.serial_block.resize(new_blocks, false);
        let new_buckets = new_seam + self.seam_sets.max(1);
        self.block_count = new_blocks;
        self.seam = new_seam;
        self.buckets = new_buckets;
        self.links.shift_buckets(old_seam, old_buckets, delta, new_buckets);
        self.areas.shift_buckets(old_seam, old_buckets, delta, new_buckets);
        self.limits.shift_buckets(old_seam, old_buckets, delta, new_buckets);
        self.bones.shift_buckets(old_seam, old_buckets, delta, new_buckets);
        self.bends.shift_buckets(old_seam, old_buckets, delta, new_buckets);
        self.flaps.shift_buckets(old_seam, old_buckets, delta, new_buckets);
        self.edges.shift_buckets(old_seam, old_buckets, delta, new_buckets);
        // По наборам: сдвиг швов, новые — пустые.
        shift_per_bucket(&mut self.bucket_scope, old_seam, old_buckets, delta, new_buckets, SCOPE_WORLD);
        shift_per_bucket(&mut self.near_count, old_seam, old_buckets, delta, new_buckets, 0);
        {
            let mut items: Vec<Vec<i32>> = Vec::with_capacity(new_buckets);
            let mut old = std::mem::take(&mut self.near_items);
            for b in 0..new_buckets {
                if b < old_seam {
                    items.push(std::mem::take(&mut old[b]));
                } else if b >= old_seam + delta && b < old_buckets + delta {
                    items.push(std::mem::take(&mut old[b - delta]));
                } else {
                    items.push(Vec::new());
                }
            }
            self.near_items = items;
        }
        self.awake.resize(new_blocks + 1, 0);
        for b in old_blocks..=new_blocks {
            self.awake[b] = 0;
        }
        old_blocks
    }

    /// `growColorMask`: порядок по цветам — маска частиц на мир из [n] частиц (дописывание; раскраска прежних наборов
    /// остаётся).
    pub fn grow_color_mask(&mut self, n: usize) {
        if !self.color_mask.is_empty() && self.color_mask.len() < n {
            self.color_mask.resize(n, 0);
        }
    }

    /// `growTriangleSlots`: ёмкость triangle_slot по номерам треугольников описания (дописывание).
    pub fn grow_triangle_slots(&mut self, capacity: usize) {
        if self.triangle_slot.len() < capacity {
            self.triangle_slot.resize(capacity, -1);
        }
    }

    /// `clearNear`: список у порога набора [bucket] пуст, как после сборки (`near_count.fill(0)` в
    /// initialize_constraint_blocks).
    pub fn clear_near(&mut self, bucket: usize) {
        self.near_count[bucket] = 0;
    }

    /// `active`: обходит ли текущая область набор [b] — блок бодрствующий и своей области, шов — своей области.
    #[inline]
    pub fn active(&self, b: usize) -> bool {
        if b < self.seam && self.awake[b] == 0 {
            return false;
        }
        let sc = self.scope;
        sc == SCOPE_ALL || self.bucket_scope[b] == sc
    }

    /// Очередь блока и общий проход пределов — как перед первым проходом (`resetPassState`: вид острова и откат).
    pub fn reset_pass_state(&mut self) {
        self.active_limit_block = -1;
        self.queue_size = 0;
        self.limit_pass_on = false;
        self.pass_added_n = 0;
    }

    /// `boneBucket`: набор, в котором проецируется кость из частиц [ids] — её блок, а набор швов тела, если кость
    /// лежит в нескольких блоках или до её частицы на две связи запечённого графа достаёт другой блок.
    pub fn bone_bucket(&self, ids: &[i32], vert_start: &[i32], vert_other: &[i32]) -> i32 {
        let home = self.particle_block[ids[0] as usize];
        for &i in ids {
            if self.particle_block[i as usize] != home || self.near_other_block(i, home, vert_start, vert_other) {
                return self.seam_bucket[home as usize];
            }
        }
        home
    }

    fn near_other_block(&self, i: i32, block: i32, start: &[i32], other: &[i32]) -> bool {
        let i = i as usize;
        for k in start[i]..start[i + 1] {
            let u = other[k as usize] as usize;
            if self.particle_block[u] != block {
                return true;
            }
            for q in start[u]..start[u + 1] {
                if self.particle_block[other[q as usize] as usize] != block {
                    return true;
                }
            }
        }
        false
    }

    pub fn begin_limit_pass(&mut self) {
        self.limit_pass_on = true;
        self.limit_pass_id += 1;
        self.pass_added_n = 0;
    }

    pub fn end_limit_pass(&mut self) {
        self.limit_pass_on = false;
    }

    /// Край [c] открыт разрывом этого прохода: наборы его пропускают, его проверит хвост прохода.
    #[inline]
    pub fn added_in_pass(&self, c: i32) -> bool {
        (c as usize) < self.limit_pass_mark.len() && self.limit_pass_mark[c as usize] == self.limit_pass_id
    }

    fn note_pass_added(&mut self, c: i32) {
        let cu = c as usize;
        if cu >= self.limit_pass_mark.len() {
            let cap = (cu + 1).max(self.limit_pass_mark.len() * 2).max(64);
            self.limit_pass_mark.resize(cap, 0);
        }
        self.limit_pass_mark[cu] = self.limit_pass_id;
        if self.pass_added_n == self.pass_added.len() {
            let cap = self.pass_added_n * 2;
            self.pass_added.resize(cap, 0);
        }
        self.pass_added[self.pass_added_n] = c;
        self.pass_added_n += 1;
    }

    /// Очередь пределов блока; растёт по месту (`queuePush`).
    fn queue_push(&mut self, c: i32) {
        if self.queue_size == self.limit_queue.len() {
            let cap = 64.max(self.queue_size * 2);
            self.limit_queue.resize(cap, 0);
        }
        self.limit_queue[self.queue_size] = c;
        self.queue_size += 1;
    }

    pub fn build_dispatch_order(&mut self) {
        for parity in 0..2usize {
            let count = (self.block_count + 1 - parity) / 2;
            let mut keys: Vec<i64> = (0..count)
                .map(|k| {
                    let block = parity + 2 * k;
                    let weight = self.first_particle[block + 1] - self.first_particle[block]
                        + self.links.live_count[block]
                        + self.areas.live_count[block];
                    (((i32::MAX - weight) as i64) << 32) | block as i64
                })
                .collect();
            keys.sort_unstable();
            self.dispatch_order[parity] = keys.iter().map(|&k| k as i32).collect();
        }
    }

    pub fn has_seams(&self) -> bool {
        for s in self.seam..self.buckets {
            if self.links.live_count[s] > 0
                || self.areas.live_count[s] > 0
                || self.limits.head[s] >= 0
                || self.bones.head[s] >= 0
                || self.bends.head[s] >= 0
                || self.flaps.head[s] >= 0
            {
                return true;
            }
        }
        false
    }

    #[inline]
    pub fn block_of(&self, a: i32, b: i32) -> i32 {
        block_of2(&self.particle_block, &self.seam_bucket, a, b)
    }

    #[inline]
    pub fn block_of3(&self, a: i32, b: i32, c: i32) -> i32 {
        block_of3(&self.particle_block, &self.seam_bucket, a, b, c)
    }

    pub fn add_near(&mut self, bucket: usize, c: i32) {
        let n = self.near_count[bucket] as usize;
        if n == self.near_items[bucket].len() {
            let cap = 16.max(n * 2);
            self.near_items[bucket].resize(cap, 0);
        }
        self.near_items[bucket][n] = c;
        self.near_count[bucket] = (n + 1) as i32;
    }

    pub fn add_limit(&mut self, c: i32, a: i32, b: i32) {
        if self.limits.owner.len() > c as usize && self.limits.owner[c as usize] >= 0 {
            return;
        }
        let block = self.block_of(a, b);
        self.limits.add(c, block);
        if self.limit_pass_on {
            self.note_pass_added(c);
        }
        if self.active_limit_block == block {
            self.queue_push(c);
        } else {
            self.add_near(block as usize, c);
        }
    }

    pub fn begin_limits(&mut self, block: usize) {
        self.active_limit_block = block as i32;
        self.queue_size = 0;
        let mut c = self.limits.head[block];
        while c >= 0 {
            self.queue_push(c);
            c = self.limits.next[c as usize];
        }
    }

    #[inline]
    pub fn limit_count(&self) -> usize {
        self.queue_size
    }
    #[inline]
    pub fn limit_at(&self, slot: usize) -> i32 {
        self.limit_queue[slot]
    }
    #[inline]
    pub fn end_limits(&mut self) {
        self.active_limit_block = -1;
    }

    pub fn remove_triangle(&mut self, id: usize) {
        let slot = self.triangle_slot[id];
        if slot >= 0 {
            self.areas.remove(slot);
            self.triangle_slot[id] = -1;
        }
    }

    pub fn move_triangle(&mut self, from: i32, to: i32, id: usize) {
        self.areas.move_item(from, to);
        self.triangle_slot[id] = to;
    }

    pub fn move_constraint(&mut self, from: i32, to: i32) {
        self.links.move_item(from, to);
        self.limits.move_item(from, to);
    }
}
