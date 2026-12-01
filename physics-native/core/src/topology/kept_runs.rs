//! КУСКИ ОСТАВШИХСЯ ЗАПИСЕЙ ПОДРЯД (`KeptRuns` в WorldCompaction.kt; уплотнение мира, 29.11.2026). Записи
//! [from[k], from[k] + len[k]) встают на [to[k], …), по порядку и без зазоров, всего [kept]. Места только уменьшаются
//! (to ≤ from), куски идут по возрастанию, поэтому сдвиг на месте ничего не затирает до чтения.
//!
//! Зачем: поштучный проход уплотнения по ~45 массивам частиц и трём рабочим спискам с картами номеров стоил у Rust на
//! A21s (30k частиц) 38 мс — часть «массивы и списки» (замер 29.11 вечером на горячем телефоне; у Kotlin с кусками —
//! 18). Удалённые тела — целые, поэтому кусков мало: значения без номеров едут `copy_within` (memmove), номера
//! переводятся коротким проходом по одному массиву с картой, а новых массивов и отказов свежих страниц нет вовсе.
//! Итог тот же, что у поштучного прохода: запись встаёт на то же место с тем же значением, отбор читает номера до
//! перевода.

#[derive(Default)]
pub struct KeptRuns {
    from: Vec<usize>,
    to: Vec<usize>,
    len: Vec<usize>,
    /// Всего оставшихся записей.
    pub kept: usize,
}

impl KeptRuns {
    fn add(&mut self, f: usize, l: usize) {
        self.from.push(f);
        self.to.push(self.kept);
        self.len.push(l);
        self.kept += l;
    }

    /// Куски записей 0..count, у которых [keep] — подряд.
    pub fn of_pred(count: usize, mut keep: impl FnMut(usize) -> bool) -> KeptRuns {
        let mut r = KeptRuns::default();
        let mut k = 0usize;
        while k < count {
            if !keep(k) {
                k += 1;
                continue;
            }
            let f = k;
            while k < count && keep(k) {
                k += 1;
            }
            r.add(f, k - f);
        }
        r
    }

    /// Куски по карте нумерации [map] (оставшимся — номера по порядку, выброшенным −1) на [0, size).
    pub fn of_map(map: &[i32], size: usize) -> KeptRuns {
        let map = &map[..size];
        KeptRuns::of_pred(size, |i| map[i] >= 0)
    }

    /// Куски по порядку: (прежнее начало, новое начало, длина).
    pub fn iter(&self) -> impl Iterator<Item = (usize, usize, usize)> + '_ {
        (0..self.from.len()).map(move |k| (self.from[k], self.to[k], self.len[k]))
    }

    /// Массив — кусками вниз, на месте; хвост за [kept] не трогается.
    pub fn move_in<T: Copy>(&self, a: &mut [T]) {
        for k in 0..self.from.len() {
            let (f, t, l) = (self.from[k], self.to[k], self.len[k]);
            if f != t {
                a.copy_within(f..f + l, t);
            }
        }
    }

    /// Номера в значениях — по карте [map], записи — на новые места (на месте: место t + j ≤ f + j уже прочитано).
    pub fn move_mapped(&self, a: &mut [i32], map: &[i32]) {
        for k in 0..self.from.len() {
            let (f, t, l) = (self.from[k], self.to[k], self.len[k]);
            for j in 0..l {
                a[t + j] = map[a[f + j] as usize];
            }
        }
    }

    /// То же, отрицательное значение («нет») остаётся как есть.
    pub fn move_mapped_keep_negative(&self, a: &mut [i32], map: &[i32]) {
        for k in 0..self.from.len() {
            let (f, t, l) = (self.from[k], self.to[k], self.len[k]);
            for j in 0..l {
                let v = a[f + j];
                a[t + j] = if v < 0 { v } else { map[v as usize] };
            }
        }
    }

    /// `mapInto`: карта номеров на [0, size) — новый номер прежней записи или −1 (перенос блоков решателя при уплотнении,
    /// solver/block_transfer.rs).
    pub fn map_into(&self, size: usize) -> Vec<i32> {
        let mut dst = vec![-1i32; size];
        for k in 0..self.from.len() {
            let (f, t, l) = (self.from[k], self.to[k], self.len[k]);
            for j in 0..l {
                dst[f + j] = (t + j) as i32;
            }
        }
        dst
    }

    /// Значения записей из [src] (дальше его длины значения нет — место в [dst] не трогается) — в [dst] на новые места.
    pub fn copy_into<T: Copy>(&self, src: &[T], dst: &mut [T]) {
        for k in 0..self.from.len() {
            let (f, t, l) = (self.from[k], self.to[k], self.len[k]);
            let h = l.min(src.len().saturating_sub(f));
            if h > 0 {
                dst[t..t + h].copy_from_slice(&src[f..f + h]);
            }
        }
    }
}

/// Длина [cap] и значение по умолчанию на [m, cap) — как у нового массива `cap_vec(default, cap)`, куда легли [m]
/// записей: хвост списка за живыми записями после сдвига на месте.
pub fn settle_tail<T: Copy + Default>(a: &mut Vec<T>, m: usize, cap: usize) {
    settle_tail_with(a, m, cap, T::default());
}

/// То же со значением [v] на [m, cap) — у множителей связей и треугольников хвост — единицы, как у `cap_vec(1.0, cap)`.
pub fn settle_tail_with<T: Copy>(a: &mut Vec<T>, m: usize, cap: usize, v: T) {
    let l = a.len().min(cap);
    if m < l {
        a[m..l].fill(v);
    }
    a.resize(cap, v);
}
