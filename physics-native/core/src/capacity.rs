//! ЁМКОСТЬ С ЗАПАСОМ после уплотнения (`topology/Capacity.kt`; задача «без пересборок мира», 29.11.2026).
//!
//! Уплотнение заводит массивы мира заново; точно по размеру — и первое же новое тело после него растит их с новым
//! выделением и копией всего мира. На телефоне это вдобавок свежая память: каждая страница — отказ при первой записи.
//! Замер 29.11 на A21s (30k частиц, `RustEventCostBench mid`): вызов «новое тело» у Rust 44 мс против 23 у Kotlin, у
//! которого уплотнение ёмкость сохраняет; по частям у Rust — массивы частиц 5.1 мс, рёбра 6.3, списки связей 6.8,
//! контур 4.1, касания 9.1 (у Kotlin 1.4, 1.2, 0.8, 0.5, 4.7).
//!
//! [cap_vec] — тот же вектор, что `vec![v; len]` (длина и значения те же — логика и биты не меняются), но с запасом
//! ёмкости: следующее тело дописывается в него без нового выделения. Запас — не тронутая память. Обычный тик запас у
//! Rust не замедляет (замер 29.11, RustGenomeBench: «точно по n» против «с запасом» — в шуме), в отличие от Kotlin на
//! ART, где массивы частиц поэтому оставлены точными.

/// Ёмкость под [len] элементов с запасом в полтора раза (не меньше 64), как `grownCapacity` Kotlin.
#[inline]
pub fn grown(len: usize) -> usize {
    (len + (len >> 1)).max(64)
}

/// `vec![v; len]` с запасом ёмкости [grown]. Нулевое [v] — через `vec![v; grown]` и `truncate`: такой вектор берёт
/// память у calloc, как прежний `vec![0; len]`, и свежие страницы не трогаются до первой записи; `with_capacity` и
/// `resize` пишут нули в каждую ячейку заранее. Замер 29.11 на S24 (`RustEventCostBench`, 30k частиц, 5 воркеров,
/// процессы вперемешку): с `resize` для всех значений уплотнение стало на 3% дороже, чем до запаса (26.8 → 27.6 мс, по
/// 6 процессов); с calloc для нулей — 33.6 → 32.6 мс против `resize` в одной серии, новое тело 4.1 → 3.8 мс; биты те же.
pub fn cap_vec<T: Elem>(v: T, len: usize) -> Vec<T> {
    let cap = grown(len);
    if v.zero_bits() {
        let mut r = vec![v; cap];
        r.truncate(len);
        r
    } else {
        let mut r = Vec::with_capacity(cap);
        r.resize(len, v);
        r
    }
}

/// Элемент массива мира: число или признак; [zero_bits] — все биты нулевые (тогда `vec!` берёт память у calloc).
pub trait Elem: Copy {
    fn zero_bits(&self) -> bool;
}

macro_rules! elem_int {
    ($($t:ty),*) => { $(impl Elem for $t { #[inline] fn zero_bits(&self) -> bool { *self == 0 } })* };
}
elem_int!(i8, i16, i32, i64, u8, u16, u32, u64, usize, isize);

impl Elem for f32 {
    #[inline]
    fn zero_bits(&self) -> bool {
        self.to_bits() == 0
    }
}

impl Elem for f64 {
    #[inline]
    fn zero_bits(&self) -> bool {
        self.to_bits() == 0
    }
}

impl Elem for bool {
    #[inline]
    fn zero_bits(&self) -> bool {
        !*self
    }
}
