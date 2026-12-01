//! ЧАСЫ РАЗБОРА СОБЫТИЙ (стенд цены событий, 29.11.2026): наносекунды от первого вызова в процессе — для частей
//! уплотнения и сборки блоков (`BodyState::dbg_compact_ns`, `dbg_compact_sub_ns`, `dbg_block_build_ns`), те же места,
//! что у Kotlin. Только время: на логику и биты не влияет.

use std::sync::OnceLock;
use std::time::Instant;

static BASE: OnceLock<Instant> = OnceLock::new();

/// Наносекунды от первого вызова в процессе.
#[inline]
pub fn now_ns() -> u64 {
    BASE.get_or_init(Instant::now).elapsed().as_nanos() as u64
}
