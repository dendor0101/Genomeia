// Velocities and medium of a substep on CUDA (stage 2, piece 2, docs/CUDA_PORT.md). ASCII only.
//
// Twins of FusedPasses.kt (velocityBeforeRange, velocityFastRange, velocityAfterRange, clampOne, mediumKeep), Grip.kt
// (groundOne), MediumSolver.kt (applyGravity, viscousLinkAt), TickMomentum.kt (momentumExternalAt). The per-particle passes
// take one thread per particle; every operation is an _rn intrinsic in the Kotlin order, the momentum sums in double like
// Kotlin (the build flags keep FMA out of double arithmetic too).
#pragma once
#include "law.cuh"

struct VelData {
    float* px; float* py; const float* prevX; const float* prevY; float* vx; float* vy; const float* invMass;
    const unsigned char* inContact; const float* dragScale;
    const float* cellGrip; const float* cellHomeCompliance; const float* cellHomeX; const float* cellHomeY;
    float* beforeX; float* beforeY; double* targetX; double* targetY; double* targetL; unsigned char* blocked;
    int tmOn; int gripOn; int clampOn; int gravityOn;
    float h; float invH; float maxV; float maxV2; float gravityDv; float groundRestitution;
};

// TickMomentum.momentumExternalAt: the external impulse of particle i in double, as Kotlin widens it.
__device__ __forceinline__ void momentumExternal(int i, const VelData& V) {
    const float w = V.invMass[i];
    const bool onFloor = V.inContact[i] != 0;
    if (w <= 0.0f) { if (onFloor) V.blocked[i] = 1; return; }
    const double m = __ddiv_rn(1.0, (double)w);
    const double fx = __dmul_rn(m, (double)__fsub_rn(V.vx[i], V.beforeX[i]));
    const double fy = __dmul_rn(m, (double)__fsub_rn(V.vy[i], V.beforeY[i]));
    const double tx = __dadd_rn(V.targetX[i], fx), ty = __dadd_rn(V.targetY[i], fy);
    const double tl = __dadd_rn(V.targetL[i], __dsub_rn(__dmul_rn((double)V.px[i], fy), __dmul_rn((double)V.py[i], fx)));
    V.targetX[i] = tx; V.targetY[i] = ty; V.targetL[i] = tl;
    if (onFloor) V.blocked[i] = 1;
}

// FusedPasses.clampOne: the speed cap; the statistics (peak speed^2, caps hit) go to the caller's [peak] (bits of a
// non-negative float; a NaN never becomes the peak - "v2 > peak" is false for it) and [hits].
__device__ __forceinline__ void clampOne(int i, const VelData& V, int* peak, int* hits) {
    const float v2 = __fadd_rn(__fmul_rn(V.vx[i], V.vx[i]), __fmul_rn(V.vy[i], V.vy[i]));
    if (v2 == v2 && __float_as_int(v2) > *peak) *peak = __float_as_int(v2);
    if (v2 <= V.maxV2) return;
    const float sc = __fdiv_rn(V.maxV, __fsqrt_rn(v2));
    V.vx[i] = __fmul_rn(V.vx[i], sc); V.vy[i] = __fmul_rn(V.vy[i], sc);
    (*hits)++;
}

// Grip.groundOne: the grip (suction cup) and the pull home of particle i.
__device__ __forceinline__ void gripOne(int i, const VelData& V) {
    const float w = V.invMass[i];
    if (w == 0.0f) return;
    float nvx = V.vx[i], nvy = V.vy[i];
    const float hc = V.cellHomeCompliance[i];
    if (hc > 0.0f) {
        const float f = __fdiv_rn(w, __fadd_rn(w, __fdiv_rn(hc, __fmul_rn(V.h, V.h))));
        const float dx = __fmul_rn(__fsub_rn(V.cellHomeX[i], V.px[i]), f);
        const float dy = __fmul_rn(__fsub_rn(V.cellHomeY[i], V.py[i]), f);
        nvx = __fadd_rn(nvx, __fdiv_rn(dx, V.h)); nvy = __fadd_rn(nvy, __fdiv_rn(dy, V.h));
    }
    const float keep = __fsub_rn(1.0f, V.cellGrip[i]);
    nvx = __fmul_rn(nvx, keep); nvy = __fmul_rn(nvy, keep);
    V.vx[i] = nvx; V.vy[i] = nvy;
    V.px[i] = __fadd_rn(V.prevX[i], __fmul_rn(nvx, V.h)); V.py[i] = __fadd_rn(V.prevY[i], __fmul_rn(nvy, V.h));
}

// The statistics of a warp to the world counters: the largest peak and the sum of caps hit (one atomic per warp - a
// per-particle atomic on one address would queue 20 thousand writes). Every thread of the warp must call it.
__device__ __forceinline__ void warpStats(int peak, int hits, int* peakOut, int* hitsOut) {
    for (int off = 16; off > 0; off >>= 1) {
        const int p = __shfl_down_sync(0xffffffffu, peak, off);
        if (p > peak) peak = p;
        hits += __shfl_down_sync(0xffffffffu, hits, off);
    }
    if ((threadIdx.x & 31) == 0) {
        if (peak >= 0) atomicMax(peakOut, peak);
        if (hits > 0) atomicAdd(hitsOut, hits);
    }
}

struct ViscData {
    const int* conA; const int* conB; const unsigned char* conDead; const float* invMass; const float* px; const float* py;
    float* vx; float* vy; float k;
};

// MediumSolver.viscousLinkAt for the links items[from, to) of one step: they share no particle.
__device__ __forceinline__ void viscStep(const int* items, int from, int to, const ViscData& D) {
    for (int x = from + threadIdx.x; x < to; x += blockDim.x) {
        const int c = items[x];
        if (D.conDead[c]) continue;
        const int i = D.conA[c], j = D.conB[c];
        const float wi = D.invMass[i], wj = D.invMass[j];
        const float w = __fadd_rn(wi, wj);
        if (w == 0.0f) continue;
        const float dx = __fsub_rn(D.px[j], D.px[i]), dy = __fsub_rn(D.py[j], D.py[i]);
        const float len2 = __fadd_rn(__fmul_rn(dx, dx), __fmul_rn(dy, dy));
        if (len2 < 1e-24f) continue;
        // q = ((vx[j] - vx[i]) * dx + (vy[j] - vy[i]) * dy) * k / (w * len2)
        const float dot = __fadd_rn(__fmul_rn(__fsub_rn(D.vx[j], D.vx[i]), dx), __fmul_rn(__fsub_rn(D.vy[j], D.vy[i]), dy));
        const float q = __fdiv_rn(__fmul_rn(dot, D.k), __fmul_rn(w, len2));
        const float qi = __fmul_rn(q, wi), qj = __fmul_rn(q, wj);
        D.vx[i] = __fadd_rn(D.vx[i], __fmul_rn(dx, qi)); D.vy[i] = __fadd_rn(D.vy[i], __fmul_rn(dy, qi));
        D.vx[j] = __fsub_rn(D.vx[j], __fmul_rn(dx, qj)); D.vy[j] = __fsub_rn(D.vy[j], __fmul_rn(dy, qj));
    }
}
