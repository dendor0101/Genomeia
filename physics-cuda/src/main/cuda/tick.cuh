// The tick on the card in one chain (stage 2, piece 7; CudaTick.kt, docs/CUDA_PORT.md). ASCII only.
// Included at the end of substep.cu: reads DeviceWorld W, ContactWorld C, PairWorld P.
//
// In the chain the contacts live on the card between the substeps: the near pairs are the pairs of the broad phase, the
// counts (contacts, near pairs) and the direction of the pass are read by the kernels from the card, the host launches on
// the room. What the chain needs besides the stages already ported is here: the direction, the cells deep from the start
// by the marks of CCD, the bounds of the pierce search over the movers of the broad phase, the events of the contacts, the
// pressure of the tick from zero, the plasticity of the tick.
#pragma once

#define ERR_CONTACT_EVENT 512 // a kill or a pierced edge in the contacts of a substep: a topology event, not done on the card

// The direction of the pass of the contacts for this substep (the host flips it as solveContacts does: CT_SWEEP_FLIP).
extern "C" __global__ void ct_set_dir(int backwards) {
    HALT_GUARD
    if (blockIdx.x == 0 && threadIdx.x == 0) *C.dir = backwards;
}

// The cells deep in another one already at the start of the substep, by the marks of CCD (ccd_pairs): the list startDeep of
// Kotlin is the set of these marks, and the kill marks are a set too. A bone cell survives.
extern "C" __global__ void ct_start_deep_flags() {
    HALT_GUARD
    const int k = blockIdx.x * blockDim.x + threadIdx.x;
    if (k >= C.vertCount) return;
    const int v = C.verts[k];
    if (C.deep[v] && ctBoneIdx(v) < 0) C.kill[v] = 1;
}

// pierceBoundsRange over the movers of the broad phase (their count on the card), when the list of pairs is renewed.
extern "C" __global__ void pc_bounds_movers() {
    HALT_GUARD
    const int a = blockIdx.x * blockDim.x + threadIdx.x;
    if (a >= P.count[BP_MOVERS]) return;
    pcBoundsOf((int)P.moverKey[a]);
}

// The events of the contacts of the substep: a kill mark or a new pierced edge (the list longer than at the upload) - the
// card cannot go on with this tick (ERR_CONTACT_EVENT): the host takes the tick from Kotlin. Variant B (EV.on): they go to
// the list of the events of the substep instead (a kill - by cell, the pierce list - one code), the substep goes on with
// the cell alive and the edge whole, and Kotlin does them at its end; the tick stops there (err_at).
__device__ __forceinline__ void eventPush(int code) {
    const int slot = atomicAdd(EV.eventCount, 1);
    if (slot < EV.cap) EV.events[slot] = code; else atomicOr(W.err, ERR_EVENT_ROOM);
}

extern "C" __global__ void ct_events() {
    HALT_GUARD
    const int v = blockIdx.x * blockDim.x + threadIdx.x;
    if (EV.on) {
        if (v == 0 && C.pierceOn && C.pierceState[1] > C.pierceN0) eventPush(EV_PIERCE);
        if (v < W.n && C.kill[v]) eventPush((v << 3) | EV_KILL);
        return;
    }
    if (v == 0 && C.pierceOn && C.pierceState[1] > C.pierceN0) atomicOr(W.err, ERR_CONTACT_EVENT);
    if (v < W.n && C.kill[v]) atomicOr(W.err, ERR_CONTACT_EVENT);
}

// The start of the tick (solveTick): the contact pressure of the tick and the number of pushes from zero.
extern "C" __global__ void ct_pressure_clear() {
    HALT_GUARD
    const int v = blockIdx.x * blockDim.x + threadIdx.x;
    if (v >= W.n || !C.pressureOn) return;
    C.pressure[v] = 0.0f; C.pressureN[v] = 0;
}

// ---------------------------------------------------------------- plasticity (DamageModel.applyPlasticity)
//
// Once per tick after the substeps, no sleeper: every link and triangle on its own (the order does not matter). A link or
// a triangle strained past the yield for longer than [holdMax] ticks moves its rest towards the strain by [k] of the excess;
// muscles and cells with a scale do not flow, an inverted triangle neither. [hold] - the ticks of the strain (state).

__device__ __forceinline__ float plasticOver(float strain, float yield) {
    return strain > yield ? __fsub_rn(strain, yield) : (strain < -yield ? __fadd_rn(strain, yield) : 0.0f);
}

// [gone] - the edge of the link is dead (baked.edgeDead of its edge).
extern "C" __global__ void plastic_links(const unsigned char* gone, unsigned char* hold, int count, float k, float yield,
                                         int holdMax) {
    HALT_GUARD
    const int c = blockIdx.x * blockDim.x + threadIdx.x;
    if (c >= count || gone[c]) return;
    if (W.conMuscle[c] >= 0 || (W.cellScalesOn && W.conCellScale[c] != 1.0f)) return;
    const float target = W.conRest[c];
    if (target < 1e-12f) return;
    const int a = W.conA[c], b = W.conB[c];
    const float dx = __fsub_rn(W.px[a], W.px[b]), dy = __fsub_rn(W.py[a], W.py[b]);
    const float len = __fsqrt_rn(__fadd_rn(__fmul_rn(dx, dx), __fmul_rn(dy, dy)));
    const float over = plasticOver(__fsub_rn(__fdiv_rn(len, target), 1.0f), yield);
    if (over == 0.0f) { hold[c] = 0; return; }
    if (hold[c] < holdMax) { hold[c]++; return; }
    W.conRest[c] = __fmul_rn(target, __fadd_rn(1.0f, __fmul_rn(over, k)));
}

// [off] - the triangle is not walked by Kotlin this tick (with sleepers: not in an awake bucket, applyPlasticity by blocks).
// With sleepers the links get the same through [gone] of plastic_links.
extern "C" __global__ void plastic_tris(const unsigned char* off, unsigned char* hold, int count, float k, float yield,
                                        int holdMax) {
    HALT_GUARD
    const int t = blockIdx.x * blockDim.x + threadIdx.x;
    if (t >= count || off[t] || !W.triAliveById[W.triId[t]]) return;
    if (W.triMuscle[t] >= 0 || (W.cellScalesOn && W.triCellScale[t] != 1.0f)) return;
    const float rest2 = W.triRest2[t];
    if (fabsf(rest2) < 1e-18f) return;
    const int i0 = W.triA[t], i1 = W.triB[t], i2 = W.triC[t];
    const float area2 = __fsub_rn(__fmul_rn(__fsub_rn(W.px[i1], W.px[i0]), __fsub_rn(W.py[i2], W.py[i0])),
                                  __fmul_rn(__fsub_rn(W.py[i1], W.py[i0]), __fsub_rn(W.px[i2], W.px[i0])));
    if (area2 <= 0.0f) return;
    const float over = plasticOver(__fsub_rn(__fdiv_rn(area2, rest2), 1.0f), yield);
    if (over == 0.0f) { hold[t] = 0; return; }
    if (hold[t] < holdMax) { hold[t]++; return; }
    W.triRest2[t] = __fmul_rn(rest2, __fadd_rn(1.0f, __fmul_rn(over, k)));
}

// ---------------------------------------------------------------- the substep of an event
//
// After every substep of the chain: the flags so far into errAt[step]. The flags only grow within a tick (a tick with any
// flag is not taken), so the first substep with flags is the one the event happened in: the tick up to it can be taken
// from the card and the rest given to Kotlin (DeviceTick.resumeDeviceTick). A substep with flags or with events of variant
// B stops the tick here (haltAt, substep.cu): the rest of the tick waits for the host - with flags it is not taken anyway,
// with events Kotlin does their bookkeeping first.
extern "C" __global__ void err_at(int* errAt, int step) {
    HALT_GUARD
    if (blockIdx.x == 0 && threadIdx.x == 0) {
        const int err = *W.err;
        errAt[step] = err;
        if (err != 0 || (EV.on && *EV.eventCount > 0)) haltAt = step + 1;
    }
}

// The results of a tick gathered into one buffer (piece 16): segment k - bytes[k] bytes from src[k] to dst + off[k]; a block
// per segment (segments grid-stride), 4-byte words when the source, the place and the length allow it. Then one copy to the
// host instead of ~25: copies from many host threads at once wait for the driver one by one (16 worlds: 15-36 ms a tick to
// read the results back, 28.11). Bytes are copied as they are.
extern "C" __global__ void copy_segments(const unsigned long long* src, const unsigned long long* off,
                                         const unsigned long long* bytes, unsigned long long dst, int count) {
    for (int k = blockIdx.x; k < count; k += gridDim.x) {
        const unsigned long long s = src[k], d = dst + off[k], n = bytes[k];
        if (((s | d | n) & 3ULL) == 0ULL) {
            const unsigned int* s4 = (const unsigned int*)s;
            unsigned int* d4 = (unsigned int*)d;
            for (unsigned long long i = threadIdx.x; i < (n >> 2); i += blockDim.x) d4[i] = s4[i];
        } else {
            const unsigned char* s1 = (const unsigned char*)s;
            unsigned char* d1 = (unsigned char*)d;
            for (unsigned long long i = threadIdx.x; i < n; i += blockDim.x) d1[i] = s1[i];
        }
    }
}

// An upload in one copy (piece 26, UploadStage): segment k - bytes[k] bytes to dst[k]: from src + off[k], or, when the top bit
// of off[k] is set, the 32-bit pattern in its low half (zeros and fillers: on a byte-aligned place the pattern bytes go
// in order - the patterns used are 0 and all-ones, the same in every byte, or 4-byte aligned places). A block per segment
// (segments grid-stride); long arrays come as many segments. Bytes are copied as they are.
#define SEG_FILL 0x8000000000000000ULL

extern "C" __global__ void scatter_segments(const unsigned long long* dst, const unsigned long long* off,
                                            const unsigned long long* bytes, unsigned long long src, int count) {
    for (int k = blockIdx.x; k < count; k += gridDim.x) {
        const unsigned long long d = dst[k], o = off[k], n = bytes[k];
        if (o & SEG_FILL) {
            const unsigned int v = (unsigned int)(o & 0xFFFFFFFFULL);
            if (((d | n) & 3ULL) == 0ULL) {
                unsigned int* d4 = (unsigned int*)d;
                for (unsigned long long i = threadIdx.x; i < (n >> 2); i += blockDim.x) d4[i] = v;
            } else {
                unsigned char* d1 = (unsigned char*)d;
                for (unsigned long long i = threadIdx.x; i < n; i += blockDim.x) d1[i] = (unsigned char)(v >> (8 * (i & 3ULL)));
            }
            continue;
        }
        const unsigned long long s = src + o;
        if (((s | d | n) & 3ULL) == 0ULL) {
            const unsigned int* s4 = (const unsigned int*)s;
            unsigned int* d4 = (unsigned int*)d;
            for (unsigned long long i = threadIdx.x; i < (n >> 2); i += blockDim.x) d4[i] = s4[i];
        } else {
            const unsigned char* s1 = (const unsigned char*)s;
            unsigned char* d1 = (unsigned char*)d;
            for (unsigned long long i = threadIdx.x; i < n; i += blockDim.x) d1[i] = s1[i];
        }
    }
}

// ---------------------------------------------------------------- a contact wakes a sleeper (BodySleep.noteSleepContacts)
//
// After the contact list of a substep is built: a contact of an awake particle that went farther than the wake threshold
// from its place at the start of the tick with a sleeping particle that is not fixed wakes the sleeper in Kotlin - in the
// middle of the tick, with new masses and the contacts prepared again. The chain does not do that: the flag hands the whole
// tick to Kotlin. [bits] per particle: 1 - its organism sleeps, 2 - fixed (never woken). [wake2], [ground2] - the squared
// thresholds (the ground one for a particle with a home spring), computed by Kotlin in float.
#define ERR_SLEEP_WAKE 2048

extern "C" __global__ void ct_sleep_wake(const unsigned char* bits, float wake2, float ground2) {
    HALT_GUARD
    GRID_EACH(k, ctM()) {
        const int i = C.cI[k], j = C.cJ[k];
        const int si = bits[i] & 1, sj = bits[j] & 1;
        if (si == sj) continue;
        const int mover = si ? j : i, sleeper = si ? i : j;
        if (bits[sleeper] & 2) continue;
        const float dx = __fsub_rn(W.px[mover], W.jitterX[mover]), dy = __fsub_rn(W.py[mover], W.jitterY[mover]);
        const float limit2 = W.cellHomeCompliance[sleeper] > 0.0f ? ground2 : wake2;
        if (__fadd_rn(__fmul_rn(dx, dx), __fmul_rn(dy, dy)) > limit2) {
            // Variant B (piece 3): the wake is done by Kotlin after the build (halt_wake), exactly as noteSleepContacts.
            if (EV.on) {
                const int slot = atomicAdd(EV.wakeCount, 1);
                if (slot < EV.wakeCap) { EV.wakes[2 * slot] = k; EV.wakes[2 * slot + 1] = sleeper; } else atomicOr(W.err, ERR_EVENT_ROOM);
            } else atomicOr(W.err, ERR_SLEEP_WAKE);
        }
    }
}

// Variant B (piece 3): a contact of this substep wakes a sleeper - the substep stops right after the build of its contacts
// and the check (before the momentum note and the solve): Kotlin wakes the sleepers (applyWakeRequests) and prepares the
// contacts again (BodySimulation.prepareContactStage), the card goes on from the pairs of this substep. Exact, as Kotlin.
#define HALT_WAKE 0x10000
extern "C" __global__ void halt_wake(int step) {
    HALT_GUARD
    if (blockIdx.x == 0 && threadIdx.x == 0 && EV.on && *EV.wakeCount > 0) haltAt = (step + 1) | HALT_WAKE;
}

// ---------------------------------------------------------------- multi-block exclusive scans
//
// ct_scan, cb_scan and pc_scan read their whole array with one block of 1024 threads: fine for thousands of elements, but
// on a world of a million (particles, near pairs) each is a fraction of a millisecond, several times a substep. Here in
// three launches over tiles of SCAN_TILE: the sum of every tile, the scan of the tile sums in one block, every tile again
// from its offset. Integer sums - the same result in any order. [which]: 0 - the particle lists (cnt -> start, the total
// into start[n]; [fixedPass] - a sweep of the fixed contacts, idle without stops), 1 - the contacts of the build (cbFlag ->
// cbStart, total cbCount), 2 - the pierced edges by pair (pcCount -> pcStart, total pierceState[0]).
#define SCAN_TILE 4096
#define SCAN_PER (SCAN_TILE / 1024)

__device__ __forceinline__ const int* scanIn(int which) { return which == 0 ? C.cnt : (which == 1 ? C.cbFlag : C.pcCount); }
__device__ __forceinline__ int* scanOut(int which) { return which == 0 ? C.start : (which == 1 ? C.cbStart : C.pcStart); }
__device__ __forceinline__ int scanN(int which) { return which == 0 ? W.n : ctNear(); }

// Sum of a 1024-thread block (shared [part]), every thread gets it.
__device__ __forceinline__ int blockSum(int* part, int v) {
    const int t = threadIdx.x;
    part[t] = v;
    __syncthreads();
    for (int off = 512; off > 0; off >>= 1) { if (t < off) part[t] += part[t + off]; __syncthreads(); }
    const int s = part[0];
    __syncthreads();
    return s;
}

// The tiles go a tile per block in turn: the host launches a capped grid, not one block per tile of the room (piece 21).
extern "C" __global__ void scan_tiles(int which, int fixedPass) {
    HALT_GUARD
    __shared__ int part[1024];
    if (fxIdle(fixedPass)) return;
    const int n = scanN(which);
    const int* in = scanIn(which);
    for (int tile = blockIdx.x; tile * SCAN_TILE < n; tile += gridDim.x) {
        const int base = tile * SCAN_TILE;
        int s = 0;
        for (int q = 0; q < SCAN_PER; q++) { const int i = base + threadIdx.x * SCAN_PER + q; if (i < n) s += in[i]; }
        const int total = blockSum(part, s);
        if (threadIdx.x == 0) C.scanPart[tile] = total;
    }
}

extern "C" __global__ void scan_partials(int which, int fixedPass) {
    HALT_GUARD
    __shared__ int part[1024];
    if (fxIdle(fixedPass)) return;
    const int n = scanN(which), tiles = (n + SCAN_TILE - 1) / SCAN_TILE, t = threadIdx.x, T = blockDim.x;
    const int per = (tiles + T - 1) / T;
    const int from = min(t * per, tiles), to = min(from + per, tiles);
    int s = 0;
    for (int k = from; k < to; k++) s += C.scanPart[k];
    part[t] = s;
    __syncthreads();
    for (int off = 1; off < T; off <<= 1) {
        const int v = t >= off ? part[t - off] : 0;
        __syncthreads();
        part[t] += v;
        __syncthreads();
    }
    int run = t > 0 ? part[t - 1] : 0;
    for (int k = from; k < to; k++) { const int v = C.scanPart[k]; C.scanPart[k] = run; run += v; }
    if (t == T - 1) {
        const int total = part[T - 1];
        if (which == 0) C.start[n] = total; else if (which == 1) *C.cbCount = total; else C.pierceState[0] = total;
    }
}

extern "C" __global__ void scan_apply(int which, int fixedPass) {
    HALT_GUARD
    __shared__ int part[1024];
    if (fxIdle(fixedPass)) return;
    const int n = scanN(which), t = threadIdx.x;
    const int* in = scanIn(which);
    int* out = scanOut(which);
    for (int tile = blockIdx.x; tile * SCAN_TILE < n; tile += gridDim.x) {
        const int first = tile * SCAN_TILE + t * SCAN_PER;
        int v[SCAN_PER];
        int s = 0;
        for (int q = 0; q < SCAN_PER; q++) { v[q] = first + q < n ? in[first + q] : 0; s += v[q]; }
        // exclusive scan of the thread sums within the block
        part[t] = s;
        __syncthreads();
        for (int off = 1; off < 1024; off <<= 1) {
            const int w = t >= off ? part[t - off] : 0;
            __syncthreads();
            part[t] += w;
            __syncthreads();
        }
        int run = C.scanPart[tile] + (t > 0 ? part[t - 1] : 0);
        for (int q = 0; q < SCAN_PER; q++) { if (first + q < n) out[first + q] = run; run += v[q]; }
        __syncthreads(); // the next tile of this block overwrites part
    }
}

// ---------------------------------------------------------------- kernels over the contacts and pairs, grid-stride
//
// The bodies are the per-element functions above (*_one, each element on its own); the chain launches these on a modest
// fixed grid (CudaSubstep.runEach) - before, one thread per element of the room (16 pairs per contour cell: ~7 million
// threads per launch on a world of 1 million, most of them only to see that they are past the count).
extern "C" __global__ void ccd_pairs() { HALT_GUARD GRID_EACH(p, ctNear()) ccd_pairs_one(p); }
extern "C" __global__ void pc_count() { HALT_GUARD GRID_EACH(p, ctNear()) pc_count_one(p); }
extern "C" __global__ void pc_write() { HALT_GUARD GRID_EACH(p, ctNear()) pc_write_one(p); }
extern "C" __global__ void cb_flags() { HALT_GUARD GRID_EACH(p, ctNear()) cb_flags_one(p); }
extern "C" __global__ void cb_write() { HALT_GUARD GRID_EACH(p, ctNear()) cb_write_one(p); }
extern "C" __global__ void momentum_note() { HALT_GUARD GRID_EACH(c, ctM()) momentum_note_one(c); }
extern "C" __global__ void ct_bt_count() { HALT_GUARD GRID_EACH(c, ctM()) ct_bt_count_one(c); }
extern "C" __global__ void ct_solve() { HALT_GUARD GRID_EACH(c, ctM()) ct_solve_one(c); }
extern "C" __global__ void ct_count(int fixedPass) { HALT_GUARD if (fxIdle(fixedPass)) return; GRID_EACH(c, ctM()) ct_count_one(c); }
extern "C" __global__ void ct_fill(int fixedPass) { HALT_GUARD if (fxIdle(fixedPass)) return; GRID_EACH(c, ctM()) ct_fill_one(c); }
extern "C" __global__ void ct_cap(int fixedPass) { HALT_GUARD if (fxIdle(fixedPass)) return; GRID_EACH(c, ctM()) ct_cap_one(c); }
extern "C" __global__ void ct_accumulate(int fixedPass) {
    HALT_GUARD
    if (fxIdle(fixedPass)) return;
    GRID_EACH(k, W.n) ct_accumulate_one(k, fixedPass);
}
extern "C" __global__ void ct_apply(int fixedPass) { HALT_GUARD if (fxIdle(fixedPass)) return; GRID_EACH(k, W.n) ct_apply_one(k); }
extern "C" __global__ void fx_z(int count) { HALT_GUARD GRID_EACH(k, C.fxCount[0]) fx_z_one(k, count); }
extern "C" __global__ void fx_solve(int sweep) { HALT_GUARD GRID_EACH(k, C.fxCount[0]) fx_solve_one(k, sweep); }
extern "C" __global__ void rs_touched() { HALT_GUARD GRID_EACH(c, ctM()) rs_touched_one(c); }
