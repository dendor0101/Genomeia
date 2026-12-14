//! JNI-обёртка ядра физики: нативные методы класса `io.github.some_example_name.physics.rust.RustPhysics`.
//!
//! ЕДИНСТВЕННОЕ место с unsafe-вызовами JVM. Правила:
//! - паника ядра не должна пересечь границу FFI (это неопределённое поведение): каждый вход оборачивается
//!   [`guard`], который превращает панику в `IllegalStateException`;
//! - число вызовов за тик минимально: шаг мира — один вызов (`worldStep`), остальное — редкие правки между тиками
//!   (`worldCall` с кодом операции) и чтение результатов;
//! - числа физики — float (как в Kotlin с 22.11); double на границе — только у `worldCall`, где float в double и
//!   обратно переходит без потерь.
//!
//! Мир живёт в куче Rust; Kotlin держит его адрес (`jlong`) и обязан звать `worldDestroy`. Один мир — один поток за
//! раз (поток симуляции), как и мир на Kotlin.

use std::panic::{AssertUnwindSafe, catch_unwind};

use genomeia_physics::config::Config;
use genomeia_physics::definition::{BodyDefinition, WorldScale};
use genomeia_physics::world::PhysicsWorld;
use jni::JNIEnv;
use jni::objects::{JBooleanArray, JByteArray, JClass, JDoubleArray, JFloatArray, JIntArray, JString};
use jni::sys::{jboolean, jbyteArray, jdouble, jfloat, jint, jlong};

/// Выполнить `body`, а панику превратить в исключение Java и вернуть `fallback`.
fn guard<T>(env: &mut JNIEnv, fallback: T, body: impl FnOnce(&mut JNIEnv) -> T) -> T {
    match catch_unwind(AssertUnwindSafe(|| body(env))) {
        Ok(v) => v,
        Err(panic) => {
            let msg = if let Some(s) = panic.downcast_ref::<&str>() {
                (*s).to_string()
            } else if let Some(s) = panic.downcast_ref::<String>() {
                s.clone()
            } else {
                "паника в ядре физики Rust".to_string()
            };
            if !env.exception_check().unwrap_or(true) {
                let _ = env.throw_new("java/lang/IllegalStateException", msg);
            }
            fallback
        }
    }
}

/// Мир по адресу из Kotlin.
///
/// # Safety
/// `handle` выдан `worldCreate` и ещё не освобождён `worldDestroy`; один поток за раз.
unsafe fn world<'a>(handle: jlong) -> &'a mut PhysicsWorld {
    assert!(handle != 0, "мир физики Rust уже закрыт");
    // SAFETY: договор функции — адрес живого Box<PhysicsWorld>, единственный пользователь.
    unsafe { &mut *(handle as *mut PhysicsWorld) }
}

fn ints(env: &mut JNIEnv, a: &JIntArray) -> Vec<i32> {
    let n = env.get_array_length(a).expect("длина int[]") as usize;
    let mut v = vec![0i32; n];
    env.get_int_array_region(a, 0, &mut v).expect("int[]");
    v
}

fn floats(env: &mut JNIEnv, a: &JFloatArray) -> Vec<f32> {
    let n = env.get_array_length(a).expect("длина float[]") as usize;
    let mut v = vec![0f32; n];
    env.get_float_array_region(a, 0, &mut v).expect("float[]");
    v
}

fn doubles(env: &mut JNIEnv, a: &JDoubleArray) -> Vec<f64> {
    let n = env.get_array_length(a).expect("длина double[]") as usize;
    let mut v = vec![0f64; n];
    env.get_double_array_region(a, 0, &mut v).expect("double[]");
    v
}

fn booleans(env: &mut JNIEnv, a: &JBooleanArray) -> Option<Vec<bool>> {
    if a.is_null() {
        return None;
    }
    let n = env.get_array_length(a).expect("длина boolean[]") as usize;
    let mut v = vec![0 as jboolean; n];
    env.get_boolean_array_region(a, 0, &mut v).expect("boolean[]");
    Some(v.into_iter().map(|b| b != 0).collect())
}

fn clusters(flat: &[i32], sizes: &[i32]) -> Vec<Vec<i32>> {
    let mut out = Vec::with_capacity(sizes.len());
    let mut at = 0usize;
    for &s in sizes {
        let s = s as usize;
        out.push(flat[at..at + s].to_vec());
        at += s;
    }
    out
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_io_github_some_1example_1name_physics_rust_RustPhysics_abiVersion(_env: JNIEnv, _class: JClass) -> jint {
    genomeia_physics::ABI_VERSION
}

/// Проверка переноса fdlibm (jmath): `op` 0 — sin, 1 — cos, 2 — acos по каждому `input[k]` в `out[k]`; сверяется со
/// StrictMath в RustSmokeTest. Не для тика.
#[unsafe(no_mangle)]
pub extern "system" fn Java_io_github_some_1example_1name_physics_rust_RustPhysics_strictBatch(
    mut env: JNIEnv,
    _class: JClass,
    op: jint,
    input: JDoubleArray,
    out: JDoubleArray,
) {
    guard(&mut env, (), |env| {
        use genomeia_physics::jmath::{strict_acos, strict_cos, strict_sin};
        let f: fn(f64) -> f64 = match op {
            0 => strict_sin,
            1 => strict_cos,
            2 => strict_acos,
            _ => panic!("strictBatch: нет операции {op}"),
        };
        let v: Vec<f64> = doubles(env, &input).into_iter().map(f).collect();
        env.set_double_array_region(&out, 0, &v).expect("double[] out");
    })
}

/// Новый мир: разобранные параметры (`RustWorld.configLayout`) и масштаб мира (`hasScale` = false — из первого тела).
#[unsafe(no_mangle)]
pub extern "system" fn Java_io_github_some_1example_1name_physics_rust_RustPhysics_worldCreate(
    mut env: JNIEnv,
    _class: JClass,
    config: JDoubleArray,
    has_scale: jboolean,
    mean_link: jfloat,
    mean_area: jfloat,
) -> jlong {
    guard(&mut env, 0, |env| {
        let cfg = Config::from_slice(&doubles(env, &config));
        let scale = if has_scale != 0 { Some(WorldScale { mean_link_length: mean_link, mean_cell_area: mean_area }) } else { None };
        Box::into_raw(Box::new(PhysicsWorld::new(cfg, scale))) as jlong
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_io_github_some_1example_1name_physics_rust_RustPhysics_worldDestroy(mut env: JNIEnv, _class: JClass, handle: jlong) {
    guard(&mut env, (), |_| {
        if handle != 0 {
            // SAFETY: адрес выдан worldCreate (Box::into_raw) и освобождается один раз.
            drop(unsafe { Box::from_raw(handle as *mut PhysicsWorld) });
        }
    })
}

/// Загрузить (`mode` 0 — `load`) или добавить (`mode` 1 — `addBody`) тело. Кластеры — плоским массивом и размерами.
/// Возвращает номер тела; -1 и исключение — тело не принято.
#[unsafe(no_mangle)]
pub extern "system" fn Java_io_github_some_1example_1name_physics_rust_RustPhysics_worldAddBody<'l>(
    mut env: JNIEnv<'l>,
    _class: JClass<'l>,
    handle: jlong,
    mode: jint,
    x: JFloatArray<'l>,
    y: JFloatArray<'l>,
    radius: JFloatArray<'l>,
    is_bone: JBooleanArray<'l>,
    is_muscle: JBooleanArray<'l>,
    link_a: JIntArray<'l>,
    link_b: JIntArray<'l>,
    tri_a: JIntArray<'l>,
    tri_b: JIntArray<'l>,
    tri_c: JIntArray<'l>,
    tri_rest_area2: JFloatArray<'l>,
    bone_flat: JIntArray<'l>,
    bone_sizes: JIntArray<'l>,
    muscle_flat: JIntArray<'l>,
    muscle_sizes: JIntArray<'l>,
    scale: jfloat,
    retire_start: JIntArray<'l>,
    retire_cells: JIntArray<'l>,
    born: JBooleanArray<'l>,
    bone_on: JBooleanArray<'l>,
) -> jint {
    guard(&mut env, -1, |env| {
        let def = BodyDefinition {
            x: floats(env, &x),
            y: floats(env, &y),
            radius: floats(env, &radius),
            is_bone: booleans(env, &is_bone).expect("isBone"),
            is_muscle: booleans(env, &is_muscle).expect("isMuscle"),
            link_a: ints(env, &link_a),
            link_b: ints(env, &link_b),
            tri_a: ints(env, &tri_a),
            tri_b: ints(env, &tri_b),
            tri_c: ints(env, &tri_c),
            tri_rest_area2: floats(env, &tri_rest_area2),
            bone_clusters: clusters(&ints(env, &bone_flat), &ints(env, &bone_sizes)),
            muscle_clusters: clusters(&ints(env, &muscle_flat), &ints(env, &muscle_sizes)),
            scale,
            link_retire_start: ints(env, &retire_start),
            link_retire_cells: ints(env, &retire_cells),
        };
        let born = booleans(env, &born);
        let bone_on = booleans(env, &bone_on);
        // SAFETY: handle — живой мир (договор RustWorld).
        let w = unsafe { world(handle) };
        match mode {
            0 => {
                w.load(&def);
                0
            }
            _ => w.add_body(&def, born.as_deref(), bone_on.as_deref()),
        }
    })
}

/// Снимок мира (`PhysicsWorld.write`): [material] — отпечаток материала Kotlin; байты — те же, что пишет Kotlin.
#[unsafe(no_mangle)]
pub extern "system" fn Java_io_github_some_1example_1name_physics_rust_RustPhysics_worldSnapshotWrite<'l>(
    mut env: JNIEnv<'l>,
    _class: JClass<'l>,
    handle: jlong,
    material: JString<'l>,
) -> jbyteArray {
    guard(&mut env, std::ptr::null_mut(), |env| {
        let key: String = env.get_string(&material).expect("материал").into();
        // SAFETY: handle — живой мир (договор RustWorld).
        let w = unsafe { world(handle) };
        let bytes = w.write(&key);
        env.byte_array_from_slice(&bytes).expect("byte[]").into_raw()
    })
}

/// Прочитать снимок в новый мир (`PhysicsWorld.read`).
#[unsafe(no_mangle)]
pub extern "system" fn Java_io_github_some_1example_1name_physics_rust_RustPhysics_worldSnapshotRead<'l>(
    mut env: JNIEnv<'l>,
    _class: JClass<'l>,
    handle: jlong,
    data: JByteArray<'l>,
    material: JString<'l>,
) {
    guard(&mut env, (), |env| {
        let key: String = env.get_string(&material).expect("материал").into();
        let bytes = env.convert_byte_array(&data).expect("byte[]");
        // SAFETY: handle — живой мир (договор RustWorld).
        let w = unsafe { world(handle) };
        w.read(&bytes, &key);
    })
}

/// Прочитать снимок из записи карты и вернуть число байт перед полями игры.
#[unsafe(no_mangle)]
pub extern "system" fn Java_io_github_some_1example_1name_physics_rust_RustPhysics_worldSnapshotReadSection<'l>(
    mut env: JNIEnv<'l>,
    _class: JClass<'l>,
    handle: jlong,
    data: JByteArray<'l>,
    offset: jint,
    material: JString<'l>,
) -> jint {
    guard(&mut env, 0, |env| {
        let key: String = env.get_string(&material).expect("материал").into();
        let bytes = env.convert_byte_array(&data).expect("byte[]");
        let section = bytes.get(offset as usize..).expect("смещение снимка");
        // SAFETY: handle — живой мир (договор RustWorld).
        let w = unsafe { world(handle) };
        w.read_section(section, &key) as jint
    })
}

/// Для большой записи physics.bin не держим её копию в куче Android. Из ZIP читаем
/// кусками, а игре возвращаем только хвост записи после снимка физики.
#[unsafe(no_mangle)]
pub extern "system" fn Java_io_github_some_1example_1name_physics_rust_RustPhysics_worldSnapshotReadStream<'l>(
    mut env: JNIEnv<'l>,
    _class: JClass<'l>,
    handle: jlong,
    source: jni::objects::JObject<'l>,
    max_size: jint,
    material: JString<'l>,
) -> jbyteArray {
    guard(&mut env, std::ptr::null_mut(), |env| {
        let key: String = env.get_string(&material).expect("материал").into();
        let limit = usize::try_from(max_size).expect("размер записи");
        let mut bytes = Vec::new();
        bytes.try_reserve_exact(limit).expect("память для снимка");
        let mut block = vec![0i8; 65536];
        let buf = env.new_byte_array(block.len() as jint).expect("буфер чтения");
        loop {
            let n = env.call_method(&source, "read", "([B)I", &[(&buf).into()]).expect("чтение снимка").i().expect("int");
            if n == -1 {
                break;
            }
            assert!(n > 0 && n as usize <= block.len() && n as usize <= limit - bytes.len(), "размер снимка изменился");
            let chunk = &mut block[..n as usize];
            env.get_byte_array_region(&buf, 0, chunk).expect("блок снимка");
            bytes.extend(chunk.iter().map(|&b| b as u8));
        }
        // SAFETY: handle — живой мир. Получаем его только после всех вызовов потока Java.
        let w = unsafe { world(handle) };
        let used = w.read_section(&bytes, &key);
        env.byte_array_from_slice(&bytes[used..]).expect("поля игры").into_raw()
    })
}

/// Свободная частица (`addFree`; `addFixed` — масса +∞, скорость 0, сопротивление 1). Возвращает номер частицы.
#[unsafe(no_mangle)]
#[allow(clippy::too_many_arguments)]
pub extern "system" fn Java_io_github_some_1example_1name_physics_rust_RustPhysics_worldAddFree(
    mut env: JNIEnv,
    _class: JClass,
    handle: jlong,
    x: jfloat,
    y: jfloat,
    radius: jfloat,
    vx: jfloat,
    vy: jfloat,
    mass: jfloat,
    drag: jfloat,
) -> jint {
    guard(&mut env, -1, |_| {
        // SAFETY: handle — живой мир (договор RustWorld).
        let w = unsafe { world(handle) };
        w.add_free(x, y, radius, vx, vy, mass, drag)
    })
}

/// Изменяемые параметры решателя из BodyState Kotlin (тень): переключатели и параметры, которые стенды крутят прямо в
/// состоянии; мышь и номер тика.
#[unsafe(no_mangle)]
pub extern "system" fn Java_io_github_some_1example_1name_physics_rust_RustPhysics_worldSyncParams(
    mut env: JNIEnv,
    _class: JClass,
    handle: jlong,
    params: JDoubleArray,
    mouse_x: jfloat,
    mouse_y: jfloat,
    play_tick: jint,
) {
    guard(&mut env, (), |env| {
        let p = doubles(env, &params);
        let c = Config::from_slice(&p);
        // SAFETY: handle — живой мир.
        let st = &mut unsafe { world(handle) }.state;
        st.probe_on = c.probe_on;
        st.muscle_contraction = c.muscle_contraction;
        st.muscle_rate_contract = c.muscle_rate_contract;
        st.muscle_rate_relax = c.muscle_rate_relax;
        st.gait_period = c.gait_period;
        st.gait_duty = c.gait_duty;
        st.muscle_touch = c.muscle_touch;
        st.sweep_flip = c.sweep_flip;
        st.tendon_tear = c.tendon_tear;
        st.link_tear_strain = c.link_tear_strain;
        st.tangent_drag = c.tangent_drag;
        st.areas_on = c.areas_on;
        st.pressure_burst = c.pressure_burst;
        st.membrane_tear_strain = c.membrane_tear_strain;
        st.crush_burst_on = c.crush_burst_on;
        st.trap_kill_folds = c.trap_kill_folds;
        st.cancel_spin_on = c.cancel_spin_on;
        st.tearing_on = c.tearing_on;
        st.bones_rigid = c.bones_rigid;
        st.contacts_on = c.contacts_on;
        if st.deep_kill_on != c.deep_kill_on {
            st.deep_kill_on = c.deep_kill_on;
            if let Some(ct) = st.contacts.as_mut() {
                ct.kill_on_deep = c.deep_kill_on;
            }
        }
        st.sleep.on = c.sleep_on;
        st.dbg_drag_off = c.dbg_drag_off;
        st.dbg_iso_drag_off = c.dbg_iso_drag_off;
        st.dbg_no_clamp = c.dbg_no_clamp;
        st.environment = c.environment;
        st.mouse_x = mouse_x;
        st.mouse_y = mouse_y;
        st.play_tick = play_tick;
    })
}

/// Один тик мира. ЕДИНСТВЕННЫЙ вызов JNI на тик в установившемся режиме.
#[unsafe(no_mangle)]
pub extern "system" fn Java_io_github_some_1example_1name_physics_rust_RustPhysics_worldStep(mut env: JNIEnv, _class: JClass, handle: jlong, dt: jfloat) {
    guard(&mut env, (), |_| {
        // SAFETY: handle — живой мир.
        unsafe { world(handle) }.step(dt);
    })
}

/// Отпечаток состояния для сверки с Kotlin (тень и тесты).
#[unsafe(no_mangle)]
pub extern "system" fn Java_io_github_some_1example_1name_physics_rust_RustPhysics_worldDigest(mut env: JNIEnv, _class: JClass, handle: jlong) -> jbyteArray {
    guard(&mut env, std::ptr::null_mut(), |env| {
        // SAFETY: handle — живой мир.
        let bytes = genomeia_physics::digest::digest(&unsafe { world(handle) }.state);
        let arr: JByteArray = env.byte_array_from_slice(&bytes).expect("byte[]");
        arr.into_raw()
    })
}

/// Скопировать массив частиц мира в `out`: 0 — x, 1 — y, 2 — vx, 3 — vy. Частицы с [from] — на свои места в `out`
/// (зеркало после нового тела читает только его частицы; договор ABI 16).
#[unsafe(no_mangle)]
pub extern "system" fn Java_io_github_some_1example_1name_physics_rust_RustPhysics_worldRead(
    mut env: JNIEnv,
    _class: JClass,
    handle: jlong,
    which: jint,
    out: JFloatArray,
    from: jint,
) {
    guard(&mut env, (), |env| {
        // SAFETY: handle — живой мир.
        let st = &unsafe { world(handle) }.state;
        let f = (from.max(0) as usize).min(st.n);
        let src = match which {
            0 => &st.px,
            1 => &st.py,
            2 => &st.vx,
            3 => &st.vy,
            // Зеркало для игры (PhysicsWorld с физикой на Rust): то, что мост читает каждый тик.
            4 => &st.cell_scale,
            5 => &st.cell_scale_target,
            6 => &st.cell_softness,
            7 => &st.cell_grip,
            8 => &st.radius,
            _ => panic!("worldRead: неизвестный массив {which}"),
        };
        env.set_float_array_region(&out, f as i32, &src[f..st.n]).expect("set float[]");
    })
}

/// Зеркало для игры: признаки частиц — 0 cellDead, 1 cellUnborn, 2 cellNoContact, 3 «организм частицы спит»
/// (PhysicsWorld.isAsleep; игра спрашивает его из потока рисования — зеркало, а не вызов в мир) (частицы с [from] до n
/// — на свои места). Топология (4 и дальше) — массив целиком, [from] не читается.
#[unsafe(no_mangle)]
pub extern "system" fn Java_io_github_some_1example_1name_physics_rust_RustPhysics_worldReadBools(
    mut env: JNIEnv,
    _class: JClass,
    handle: jlong,
    which: jint,
    out: JBooleanArray,
    from: jint,
) {
    guard(&mut env, (), |env| {
        // SAFETY: handle — живой мир.
        let st = &unsafe { world(handle) }.state;
        let f = (from.max(0) as usize).min(st.n);
        let (at, bytes): (usize, Vec<jboolean>) = match which {
            0 => (f, st.cell_dead[f..st.n].iter().map(|&v| v as jboolean).collect()),
            1 => (f, st.cell_unborn[f..st.n].iter().map(|&v| v as jboolean).collect()),
            2 => (f, st.cell_no_contact[f..st.n].iter().map(|&v| v as jboolean).collect()),
            3 => (f, (f..st.n).map(|i| st.sleep.is_asleep(st.organism_of[i]) as jboolean).collect()),
            // Топология для отладочной отрисовки — массив целиком (длина — операция 145 worldCall).
            _ => (0, topo_bools(st, which).iter().map(|&v| v as jboolean).collect()),
        };
        env.set_boolean_array_region(&out, at as i32, &bytes).expect("set boolean[]");
    })
}

/// Зеркало для игры: 0 boneOf (частицы с [from] до n — на свои места). Топология — массив целиком.
#[unsafe(no_mangle)]
pub extern "system" fn Java_io_github_some_1example_1name_physics_rust_RustPhysics_worldReadInts(
    mut env: JNIEnv,
    _class: JClass,
    handle: jlong,
    which: jint,
    out: JIntArray,
    from: jint,
) {
    guard(&mut env, (), |env| {
        // SAFETY: handle — живой мир.
        let st = &unsafe { world(handle) }.state;
        let f = (from.max(0) as usize).min(st.n);
        let (at, src): (usize, &[i32]) = match which {
            0 => (f, &st.bone_of[f..st.n]),
            // Топология для отладочной отрисовки — массив целиком (длина — операция 144 worldCall).
            _ => (0, topo_ints(st, which)),
        };
        env.set_int_array_region(&out, at as i32, src).expect("set int[]");
    })
}

/// Целые массивы топологии для отладочной отрисовки (галочки «Связи» и «Заливка областей» в игре; PhysicsWorld
/// .debugLinks/debugTriangles): 1 vertStart, 2 vertOther, 3 vertEdge, 4 vertexTriStart, 5 vertexTriangles,
/// 6 triB и 7 triC описания тела — как массивы BakedTopology и BodyDefinition у Kotlin.
fn topo_ints(st: &genomeia_physics::state::BodyState, which: i32) -> &[i32] {
    let b = &st.baked;
    match which {
        1 => &b.vert_start,
        2 => &b.vert_other,
        3 => &b.vert_edge,
        4 => &b.vertex_tri_start,
        5 => &b.vertex_triangles,
        6 => &st.body.tri_b,
        7 => &st.body.tri_c,
        _ => panic!("топология: неизвестный массив целых {which}"),
    }
}

/// Признаки топологии для отладочной отрисовки: 4 edgeDead, 5 triAlive.
fn topo_bools(st: &genomeia_physics::state::BodyState, which: i32) -> &[bool] {
    match which {
        4 => &st.baked.edge_dead,
        5 => &st.baked.tri_alive,
        _ => panic!("топология: неизвестный массив признаков {which}"),
    }
}

/// Зеркало для игры, одна частица [i] после правки между тиками: в outF — px, py, vx, vy, cellScale,
/// cellScaleTarget, cellSoftness, cellGrip, radius; в outI — cellDead, cellUnborn, cellNoContact, boneOf,
/// cellScalesOn, cellScalesMoving.
#[unsafe(no_mangle)]
pub extern "system" fn Java_io_github_some_1example_1name_physics_rust_RustPhysics_worldReadCell(
    mut env: JNIEnv,
    _class: JClass,
    handle: jlong,
    i: jint,
    out_f: JFloatArray,
    out_i: JIntArray,
) {
    guard(&mut env, (), |env| {
        // SAFETY: handle — живой мир.
        let st = &unsafe { world(handle) }.state;
        let k = i as usize;
        let f = [
            st.px[k], st.py[k], st.vx[k], st.vy[k], st.cell_scale[k], st.cell_scale_target[k], st.cell_softness[k],
            st.cell_grip[k], st.radius[k],
        ];
        let n = [
            st.cell_dead[k] as i32, st.cell_unborn[k] as i32, st.cell_no_contact[k] as i32, st.bone_of[k],
            st.cell_scales_on as i32, st.cell_scales_moving as i32,
        ];
        env.set_float_array_region(&out_f, 0, &f).expect("set float[]");
        env.set_int_array_region(&out_i, 0, &n).expect("set int[]");
    })
}

/// Тень: перенести массив, поправленный стендом прямо в состоянии Kotlin.
/// 0 px, 1 py, 2 prevX, 3 prevY, 4 vx, 5 vy, 6 invMass, 7 matchWeight, 8 muscleActivation, 9 muscleActivationPrev,
/// 10 muscleTarget, 11 muscleScaleOf, 12 flowVX, 13 flowVY.
#[unsafe(no_mangle)]
pub extern "system" fn Java_io_github_some_1example_1name_physics_rust_RustPhysics_worldAdopt(
    mut env: JNIEnv,
    _class: JClass,
    handle: jlong,
    which: jint,
    values: JFloatArray,
) {
    guard(&mut env, (), |env| {
        let v = floats(env, &values);
        // SAFETY: handle — живой мир.
        let st = &mut unsafe { world(handle) }.state;
        let dst: &mut Vec<f32> = match which {
            0 => &mut st.px,
            1 => &mut st.py,
            2 => &mut st.prev_x,
            3 => &mut st.prev_y,
            4 => &mut st.vx,
            5 => &mut st.vy,
            6 => &mut st.inv_mass,
            7 => &mut st.match_weight,
            8 => &mut st.muscle_activation,
            9 => &mut st.muscle_activation_prev,
            10 => &mut st.muscle_target,
            11 => &mut st.muscle_scale_of,
            12 => &mut st.flow_vx,
            13 => &mut st.flow_vy,
            14 => &mut st.rest_inv_mass,
            // Физика на Rust в игре: цели мышц клеток, которые мост пишет прямо в зеркало (WorldPhysics.syncOrganismFast).
            15 => &mut st.cell_scale_target,
            _ => panic!("worldAdopt: неизвестный массив {which}"),
        };
        if dst.len() < v.len() {
            dst.resize(v.len(), 0.0);
        }
        dst[..v.len()].copy_from_slice(&v);
    })
}

/// Правки и вопросы между тиками: один вход с кодом операции (`RustWorld`), чтобы граница JNI оставалась узкой.
/// Ответ — число (bool — 0/1). Числа float приходят в double и обратно без потерь.
#[unsafe(no_mangle)]
#[allow(clippy::too_many_arguments)]
pub extern "system" fn Java_io_github_some_1example_1name_physics_rust_RustPhysics_worldCall(
    mut env: JNIEnv,
    _class: JClass,
    handle: jlong,
    op: jint,
    i: jint,
    j: jint,
    a: jdouble,
    b: jdouble,
    c: jdouble,
    d: jdouble,
) -> jdouble {
    guard(&mut env, f64::NAN, |_| {
        // SAFETY: handle — живой мир.
        let w = unsafe { world(handle) };
        call(w, op, i, j, a, b, c, d)
    })
}

#[allow(clippy::too_many_arguments)]
fn call(w: &mut PhysicsWorld, op: i32, i: i32, j: i32, a: f64, b: f64, c: f64, d: f64) -> f64 {
    let iu = i as usize;
    let ju = j as usize;
    let (af, bf, cf, df) = (a as f32, b as f32, c as f32, d as f32);
    let yes = |v: bool| if v { 1.0 } else { 0.0 };
    match op {
        1 => w.set_muscle_target(iu, af),
        2 => w.set_all_muscle_targets(af),
        3 => w.set_cell_scale(iu, af),
        4 => w.set_softness(iu, af),
        5 => w.set_contactless(iu, a != 0.0),
        6 => w.set_grip(iu, af),
        7 => w.set_home(iu, af, bf, cf),
        8 => w.set_contact_group(iu, j),
        9 => return w.add_joint(i, j, af, bf, cf, d != 0.0) as f64,
        10 => w.remove_joint(iu),
        11 => w.set_joint_compliance(iu, af),
        12 => w.set_mass(iu, af),
        13 => w.set_drag(iu, af),
        14 => w.set_deep_kill_on(a != 0.0),
        15 => w.set_bounds(af, bf, cf, df),
        16 => w.clear_bounds(),
        17 => w.kill(iu),
        18 => w.grab(i),
        19 => w.drag_to(af, bf),
        20 => w.release(),
        21 => w.set_velocity(iu, af, bf),
        22 => w.place(iu, af, bf),
        23 => w.wake(i),
        24 => w.sleep_now(iu),
        25 => w.set_sleep_on(a != 0.0),
        26 => return yes(w.set_bone(iu)),
        27 => w.activate(iu, af, bf, cf, df),
        28 => w.activate_placed(iu),
        29 => w.activate_from_parent(iu, ju),
        30 => w.reset(),
        31 => w.state.solve_tick(),
        32 => w.state.play_tick = i,
        33 => w.remove_body(i),
        34 => w.compact(),
        36 => w.remove_free(i),
        38 => w.state.restore_topology(),
        // То, чем PhysicsWorld.cellScaleMismatches оставляет мир: полный пересчёт множителей клеток.
        39 => {
            let st = &mut w.state;
            if (st.cell_scales_on || st.softness_on) && st.cell_scale_eff.len() == st.n {
                st.recompute_cell_scales();
            }
        }
        40 => w.set_cell_fiber(iu, af, bf),
        // Среда мира: a gravityY, b mediumScale, c edgeDragScale, d softness, j — сырые биты frictionScale (float).
        41 => w.set_environment(af, bf, cf, df, f32::from_bits(j as u32)),
        43 => w.pull_toward(iu, af, bf),
        44 => w.wake_all(),
        // Физика на Rust в игре: признаки множителей клеток, которые мост ставит прямо в зеркале.
        45 => {
            w.state.cell_scales_on = a != 0.0;
            w.state.cell_scales_moving = b != 0.0;
        }
        100 => return w.state.n as f64,
        101 => return w.state.organism_count as f64,
        102 => return w.body_first(i) as f64,
        103 => return w.body_count(i) as f64,
        104 => return w.body_muscle_first(i) as f64,
        105 => return w.body_muscle_count(i) as f64,
        106 => return yes(w.is_body_alive(i)),
        107 => return w.state.edge_death_n as f64,
        108 => return w.state.edge_death_log[2 * iu] as f64,
        109 => return w.state.edge_death_log[2 * iu + 1] as f64,
        110 => return w.state.cell_death_n as f64,
        111 => return w.state.cell_death_log[iu] as f64,
        112 => return w.state.local_boundary.count as f64,
        113 => return w.state.local_boundary.a[iu] as f64,
        114 => return w.state.local_boundary.b[iu] as f64,
        115 => return yes(w.state.local_surface.active[iu]),
        116 => return w.state.local_surface.active_changed_n as f64,
        117 => return w.state.local_surface.active_changed[iu] as f64,
        118 => w.state.local_surface.clear_active_changed(),
        119 => return yes(w.state.sleep.is_asleep(w.state.organism_of[iu])),
        120 => return yes(w.state.bone_of[iu] >= 0),
        121 => return yes(w.state.cell_unborn[iu]),
        123 => return w.state.link_scale as f64,
        124 => return yes(w.state.cell_dead[iu]),
        130 => return w.body_ids as f64,
        131 => return w.free_particle(i) as f64,
        132 => return yes(w.is_free_in_use(i)),
        133 => return yes(w.is_free_alive(i)),
        134 => return w.compactions as f64,
        135 => return w.free_count as f64,
        136 => return w.state.isl.last_tick as f64,
        137 => return w.state.isl.aborts as f64,
        // Физика на Rust в игре: признаки множителей клеток и вопросы моста к топологии (PhysicsWorld.liveDegree,
        // neighborCount, neighbor) и к временным связям (isJointLive).
        138 => return yes(w.state.cell_scales_on),
        139 => return yes(w.state.cell_scales_moving),
        140 => {
            let b = &w.state.baked;
            let mut d = 0;
            for q in b.vert_start[iu]..b.vert_start[iu + 1] {
                if !b.edge_dead[b.vert_edge[q as usize] as usize] {
                    d += 1;
                }
            }
            return d as f64;
        }
        141 => return (w.state.baked.vert_start[iu + 1] - w.state.baked.vert_start[iu]) as f64,
        142 => return w.state.baked.vert_other[(w.state.baked.vert_start[iu] + j) as usize] as f64,
        143 => return yes(i >= 0 && iu < w.state.joint_slots && w.state.joint_live[iu]),
        // Топология для отладочной отрисовки (PhysicsWorld.debugLinks/debugTriangles): длины массивов, которые отдают
        // worldReadInts (номера 1–7) и worldReadBools (4–5), и ревизия треугольников.
        144 => return topo_ints(&w.state, i).len() as f64,
        145 => return topo_bools(&w.state, i).len() as f64,
        146 => return w.state.baked.triangle_revision as f64,
        // Разрыв ребра снаружи (PhysicsWorld.killEdge: стенд цены событий, тесты) — `killEdgeNow` Kotlin; число рёбер
        // и «ребро мертво» — чтобы выбрать живое ребро, не читая топологию целиком.
        147 => w.state.kill_edge_now(iu),
        148 => return w.state.baked.edge_count as f64,
        149 => return yes(w.state.baked.edge_dead[iu]),
        // Частиц удалённых тел до уплотнения (PhysicsWorld.removedParticles): у фасада с Rust счётчик Kotlin не ведётся.
        150 => return w.removed_particles as f64,
        // Дописывание блоков = полная сборка (тесты: RustBlockAppendParityTest): 0 — раскладка по месту совпала с полной
        // сборкой на том же состоянии; 1 — нет, первое расхождение — в stderr.
        151 => {
            return match w.state.blocks_mismatch_full() {
                None => 0.0,
                Some(what) => {
                    eprintln!("раскладка блоков Rust по месту ≠ полной сборке: {what}");
                    1.0
                }
            };
        }
        // Оракулы упаковки (только тесты: RustPackingTailParityTest, PackingTailOracleTest основной сессии): каждая
        // упаковка полная (`forceFullPacking`); выдержка пластики связи и треугольника по номеру записи; цель дорастания
        // связи i со значением a — массив сперва ровно до j мест, как `conGrowTarget.copyOf(conA.size)` в тесте Kotlin.
        152 => w.state.force_full_packing = a != 0.0,
        153 => {
            if iu < w.state.con_hold.len() {
                w.state.con_hold[iu] = j as i8;
            }
        }
        154 => {
            if iu < w.state.tri_hold.len() {
                w.state.tri_hold[iu] = j as i8;
            }
        }
        155 => {
            let g = &mut w.state.con_grow_target;
            if g.len() < ju {
                g.resize(ju, 0.0);
            }
            g[iu] = af;
        }
        // Отравление хвостов в сверке закона нового тела (RustPackingTailParityTest, договор ABI 17): возраст дорастания и
        // волокно записи i — в пределах длины массива (сама длина — поведение: окно коротких массивов).
        163 => {
            if iu < w.state.con_grow_age.len() {
                w.state.con_grow_age[iu] = j as i8;
            }
        }
        164 => {
            if iu < w.state.con_fiber_c2.len() {
                w.state.con_fiber_c2[iu] = af;
            }
        }
        // Сверка переполнения номера прохода поиска пар (RustQueryStampRenewTest, договор ABI 17): 165 — пометки i и номер
        // j у мира и воркеров; 166 — номер (j = 0) или наибольшая пометка (j = 1) участника i (0 — мир, 1.. — воркеры),
        // -1 — нет такого.
        165 => {
            if let Some(ct) = w.state.contacts.as_mut() {
                ct.dbg_set_query_stamp(i, j);
            }
        }
        166 => {
            return match w.state.contacts.as_ref().and_then(|ct| ct.dbg_query_stamp(iu)) {
                Some((s, m)) => (if j == 0 { s } else { m }) as f64,
                None => -1.0,
            };
        }
        // Время подшага i последнего тика (PhysicsWorld.substepNs, стенд цены событий; договор ABI 18), наносекунды.
        167 => return w.state.dbg_substep_ns[iu.min(31)] as f64,
        // Разбор дописывания тела по частям (PhysicsWorld.appendPartNs, стенд цены событий): наносекунды части i
        // последнего вызова — те же 14 частей, что DBG_APPEND_PARTS Kotlin.
        156 => return w.state.dbg_append_ns[iu] as f64,
        // Разбор уплотнения (PhysicsWorld.compactPartNs, compactSubPartNs, blockBuildPartNs; договор ABI 13): наносекунды
        // места i последнего вызова — те же 8 частей, 8 подчастей и 8 частей полной сборки блоков, что у Kotlin.
        157 => return w.state.dbg_compact_ns[iu] as f64,
        158 => return w.state.dbg_compact_sub_ns[iu] as f64,
        159 => return w.state.dbg_block_build_ns[iu] as f64,
        // Контур — сейчас (`refreshSurface`; только тесты, договор ABI 14): сцена BlockAppendOracleTest с разрывом прямо
        // перед новым телом обновляет контур до дописывания, как у killCell (RustBlockAppendParityTest).
        160 => w.state.refresh_surface(),
        // Разбор переноса блоков при уплотнении (PhysicsWorld.blockTransferPartNs, договор ABI 15): наносекунды части i
        // последнего переноса — те же 8 частей, что DBG_BLOCK_TRANSFER_PARTS Kotlin.
        161 => return w.state.dbg_block_transfer_ns[iu] as f64,
        // Разбор тика (PhysicsWorld.stepPartNs, договор ABI 16): наносекунды стадии i последнего тика (0–7, dbg_step_ns),
        // 8 — время раскраски наборов с начала процесса (счётчик, стенд берёт разность), 9–15 — части касаний подшагов.
        162 => {
            return if iu == 8 {
                genomeia_physics::solver::color_order::COLOR_NS.load(std::sync::atomic::Ordering::Relaxed) as f64
            } else {
                w.state.dbg_step_ns[iu] as f64
            };
        }
        // Кусок тела (организм физики) частицы i — PhysicsWorld.organismOfParticle, договор ABI 19: мост игры снимает
        // связь поперёк граней, концы которой разошлись по разным кускам (WorldPhysics.detachSplitCrossingLinks).
        // −1 — номера ещё нет (куски не размечены).
        168 => return if i >= 0 && iu < w.state.organism_of.len() { w.state.organism_of[iu] as f64 } else { -1.0 },
        _ => panic!("worldCall: неизвестная операция {op}"),
    }
    0.0
}
