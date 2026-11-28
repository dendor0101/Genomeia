// The tick on the card in one chain (stage 2, piece 7; CudaTick.kt, CUDA_PORT.md). ASCII only.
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
    if (blockIdx.x == 0 && threadIdx.x == 0) *C.dir = backwards;
}

// The cells deep in another one already at the start of the substep, by the marks of CCD (ccd_pairs): the list startDeep of
// Kotlin is the set of these marks, and the kill marks are a set too. A bone cell survives.
extern "C" __global__ void ct_start_deep_flags() {
    const int k = blockIdx.x * blockDim.x + threadIdx.x;
    if (k >= C.vertCount) return;
    const int v = C.verts[k];
    if (C.deep[v] && ctBoneIdx(v) < 0) C.kill[v] = 1;
}

// pierceBoundsRange over the movers of the broad phase (their count on the card), when the list of pairs is renewed.
extern "C" __global__ void pc_bounds_movers() {
    const int a = blockIdx.x * blockDim.x + threadIdx.x;
    if (a >= P.count[BP_MOVERS]) return;
    pcBoundsOf((int)P.moverKey[a]);
}

// The events of the contacts of the substep: a kill mark or a new pierced edge (the list longer than at the upload) - the
// card cannot go on with this tick (ERR_CONTACT_EVENT): the host takes the tick from Kotlin.
extern "C" __global__ void ct_events() {
    const int v = blockIdx.x * blockDim.x + threadIdx.x;
    if (v == 0 && C.pierceOn && C.pierceState[1] > C.pierceN0) atomicOr(W.err, ERR_CONTACT_EVENT);
    if (v < W.n && C.kill[v]) atomicOr(W.err, ERR_CONTACT_EVENT);
}

// The start of the tick (solveTick): the contact pressure of the tick and the number of pushes from zero.
extern "C" __global__ void ct_pressure_clear() {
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

extern "C" __global__ void plastic_tris(unsigned char* hold, int count, float k, float yield, int holdMax) {
    const int t = blockIdx.x * blockDim.x + threadIdx.x;
    if (t >= count || !W.triAliveById[W.triId[t]]) return;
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
