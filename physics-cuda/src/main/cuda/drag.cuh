// Medium drag once a tick on CUDA (stage 2, piece 2b, docs/CUDA_PORT.md). ASCII only.
//
// Twins of TickMotion.kt (removeJitterRange and the sleep drift of removeTickJitter) and MediumSolver.kt (the sums of
// comSumsSerial, flowStep, normalDragEdgeAt). Every operation is an _rn intrinsic in the Kotlin order; the momentum sums of
// the medium reserve in double, as Kotlin widens them.
#pragma once
#include "law.cuh"

struct PairData {
    const int* organismOf; const float* invMass; const float* px; const float* py; float* vx; float* vy;
    float* jitterX; float* jitterY; float* anchorX; float* anchorY; const unsigned char* calmZero;
    int calmOn; float invDt;
};

// A pair lies in one chunk of PassChunks: at most PASS_CHUNK particles.
#define PAIR_MAX 1024

// One particle i of pair organism o (SubstepExport.DragExport): removeJitterRange (the velocity becomes the mean of the
// tick, the jitter is put aside), the drift from the place where its calm series began (removeTickJitter; the largest to
// [drift]), and - when [sums] - its momentum m * v in float for the sums of comSumsSerial ([on] - it is summed: Kotlin
// skips "invMass <= 0", so a NaN mass is summed, as there).
//
// A particle that is not summed adds +0.0 in the pair sums instead: a sum that starts at +0.0 never becomes -0.0 when
// rounded to nearest (a + b is -0 only for -0 + -0), and s + (+0.0) == s for every other s, NaN and infinities too. So the
// chain of additions stays the Kotlin one, without a branch.
__device__ __forceinline__ void pairParticle(int i, int o, bool sums, const PairData& P, float* drift, float* qx, float* qy,
                                             bool* on) {
    const float w = P.invMass[i];
    if (w == 0.0f) { P.jitterX[i] = 0.0f; P.jitterY[i] = 0.0f; }
    else {
        const float x = P.px[i], y = P.py[i];
        const float mx = __fmul_rn(__fsub_rn(x, P.jitterX[i]), P.invDt);
        const float my = __fmul_rn(__fsub_rn(y, P.jitterY[i]), P.invDt);
        P.jitterX[i] = __fsub_rn(P.vx[i], mx); P.jitterY[i] = __fsub_rn(P.vy[i], my);
        P.vx[i] = mx; P.vy[i] = my;
        if (P.calmOn) {
            if (P.calmZero[o]) { P.anchorX[i] = x; P.anchorY[i] = y; }
            else {
                const float dx = __fsub_rn(x, P.anchorX[i]), dy = __fsub_rn(y, P.anchorY[i]);
                const float d2 = __fadd_rn(__fmul_rn(dx, dx), __fmul_rn(dy, dy));
                if (d2 > *drift) *drift = d2;
            }
        }
    }
    *on = sums && !(w <= 0.0f);
    if (*on) {
        const float m = __fdiv_rn(1.0f, w);
        *qx = __fmul_rn(m, P.vx[i]); *qy = __fmul_rn(m, P.vy[i]);
    }
}

// The largest drift of the block (no NaN and no -0 among them: "d2 > drift" never takes a NaN, a sum of squares is never
// -0), so the order of the comparisons does not matter. Every thread must call it; thread 0 gets the result.
__device__ __forceinline__ float blockMaxDrift(float drift, float* warpMax) {
    for (int off = 16; off > 0; off >>= 1) {
        const float d = __shfl_down_sync(0xffffffffu, drift, off);
        if (d > drift) drift = d;
    }
    if ((threadIdx.x & 31) == 0) warpMax[threadIdx.x >> 5] = drift;
    __syncthreads();
    if (threadIdx.x == 0) for (int w = 1; w < (int)(blockDim.x >> 5); w++) if (warpMax[w] > drift) drift = warpMax[w];
    return drift;
}

struct EdgeData {
    const int* boundA; const int* boundB; const int* organismOf; const float* flowVX; const float* flowVY;
    float h; float normalDrag; float normalDragQ; float tangentDrag;
};

// Positions and velocities of the edge particles: those of one solver block in shared memory (at(g) = g - first) or the
// world arrays (seams).
struct EdgeShared {
    const float* px; const float* py; float* vx; float* vy; int first;
    __device__ __forceinline__ int at(int g) const { return g - first; }
};

struct EdgeGlobal {
    const float* px; const float* py; float* vx; float* vy;
    __device__ __forceinline__ int at(int g) const { return g; }
};

// MediumSolver.normalDragEdgeAt for the edges items[from, to) of one step: they share no particle.
template <class V>
__device__ __forceinline__ void dragEdgeStep(const V& v, const int* items, int from, int to, const EdgeData& D) {
    for (int x = from + threadIdx.x; x < to; x += blockDim.x) {
        const int e = items[x];
        const int gi = D.boundA[e];
        const int i = v.at(gi), j = v.at(D.boundB[e]);
        const float ex = __fsub_rn(v.px[j], v.px[i]), ey = __fsub_rn(v.py[j], v.py[i]);
        const float len = __fsqrt_rn(__fadd_rn(__fmul_rn(ex, ex), __fmul_rn(ey, ey)));
        if (len < 1e-12f) continue;
        const float invLen = __fdiv_rn(1.0f, len);
        const float nx = __fmul_rn(-ey, invLen), ny = __fmul_rn(ex, invLen);
        // The velocity of the edge middle relative to the reserve of its organism (that of particle i).
        const int o = D.organismOf[gi];
        const float vmx = __fsub_rn(__fmul_rn(__fadd_rn(v.vx[i], v.vx[j]), 0.5f), D.flowVX[o]);
        const float vmy = __fsub_rn(__fmul_rn(__fadd_rn(v.vy[i], v.vy[j]), 0.5f), D.flowVY[o]);
        const float vn = __fadd_rn(__fmul_rn(vmx, nx), __fmul_rn(vmy, ny));
        float k = __fmul_rn(__fmul_rn(__fadd_rn(D.normalDrag, __fmul_rn(D.normalDragQ, fabsf(vn))), len), D.h);
        if (k > 0.5f) k = 0.5f;
        const float dv = __fmul_rn(-vn, k);
        v.vx[i] = __fadd_rn(v.vx[i], __fmul_rn(dv, nx)); v.vy[i] = __fadd_rn(v.vy[i], __fmul_rn(dv, ny));
        v.vx[j] = __fadd_rn(v.vx[j], __fmul_rn(dv, nx)); v.vy[j] = __fadd_rn(v.vy[j], __fmul_rn(dv, ny));
        if (D.tangentDrag > 0.0f) {
            const float tx = __fmul_rn(ex, invLen), ty = __fmul_rn(ey, invLen);
            const float vt = __fadd_rn(__fmul_rn(vmx, tx), __fmul_rn(vmy, ty));
            float kt = __fmul_rn(__fmul_rn(__fmul_rn(D.tangentDrag, D.normalDrag), len), D.h);
            if (kt > 0.5f) kt = 0.5f;
            const float dvt = __fmul_rn(-vt, kt);
            v.vx[i] = __fadd_rn(v.vx[i], __fmul_rn(dvt, tx)); v.vy[i] = __fadd_rn(v.vy[i], __fmul_rn(dvt, ty));
            v.vx[j] = __fadd_rn(v.vx[j], __fmul_rn(dvt, tx)); v.vy[j] = __fadd_rn(v.vy[j], __fmul_rn(dvt, ty));
        }
    }
}
