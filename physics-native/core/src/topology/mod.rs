//! Топология тела: запечённый граф, живые списки, контур, поверхность, организмы, рост и уплотнение
//! (`physics/.../topology/*.kt`).

pub mod append;
pub mod attach;
pub mod baked;
pub mod bone_split;
pub mod boundary;
pub mod compaction;
pub mod components;
pub mod deferred;
pub mod growth;
pub mod kept_runs;
pub mod linked;
pub mod runtime;
pub mod surface;
pub mod temp_links;
pub mod waves;
