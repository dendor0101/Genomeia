// The momentum accounting of a tick on CUDA (stage 2, piece 3, docs/CUDA_PORT.md). ASCII only.
//
// Twins of TickMomentum.kt: beginTargets (the start of the tick), the terms of momentumRange and inertiaRange, centreRange,
// spinRange and applyRange (the cancel at the end of the tick). All in double, as Kotlin widens it: the product of two
// floats in double is exact, the build flags keep FMA out of double arithmetic too.
#pragma once
#include "law.cuh"

// TickMomentum.beginTargets for particle i: the momentum and the angular momentum at the start of the tick.
__device__ __forceinline__ void beginTargets(int i, const float* px, const float* py, const float* vx, const float* vy,
                                             const float* invMass, double* tx, double* ty, double* tl,
                                             unsigned char* blocked) {
    const float w = invMass[i];
    const double m = w > 0.0f ? __ddiv_rn(1.0, (double)w) : 0.0;
    const double x = (double)px[i], y = (double)py[i], u = (double)vx[i], v = (double)vy[i];
    tx[i] = __dmul_rn(m, u); ty[i] = __dmul_rn(m, v);
    tl[i] = __dmul_rn(m, __dsub_rn(__dmul_rn(x, v), __dmul_rn(y, u)));
    blocked[i] = w <= 0.0f ? 1 : 0;
}

// The six terms of particle i in the group sums of momentumRange: mass, mass moment (x, y), momentum gained since the
// start (x, y) and angular momentum gained.
__device__ __forceinline__ void momentumTerms(int i, float w, const float* px, const float* py, const float* vx,
                                              const float* vy, const double* tx, const double* ty, const double* tl,
                                              double* t) {
    const double m = __ddiv_rn(1.0, (double)w);
    const double x = (double)px[i], y = (double)py[i], u = (double)vx[i], v = (double)vy[i];
    t[0] = m;
    t[1] = __dmul_rn(m, x);
    t[2] = __dmul_rn(m, y);
    t[3] = __dsub_rn(__dmul_rn(m, u), tx[i]);
    t[4] = __dsub_rn(__dmul_rn(m, v), ty[i]);
    t[5] = __dsub_rn(__dmul_rn(m, __dsub_rn(__dmul_rn(x, v), __dmul_rn(y, u))), tl[i]);
}

// The term of particle i in the inertia sum of inertiaRange (its group centre at [cx, cy]).
__device__ __forceinline__ double inertiaTerm(float x, float y, float w, double cx, double cy) {
    const double rx = __dsub_rn((double)x, cx), ry = __dsub_rn((double)y, cy);
    return __ddiv_rn(__dadd_rn(__dmul_rn(rx, rx), __dmul_rn(ry, ry)), (double)w);
}

// centreRange for one group: the centre of mass, the angular momentum about it, the mean velocity gained.
__device__ __forceinline__ void groupCentre(double* s) {
    const double mass = s[0];
    if (!(mass > 0.0)) return;
    const double cx = __ddiv_rn(s[1], mass), cy = __ddiv_rn(s[2], mass);
    s[1] = cx; s[2] = cy;
    s[5] = __dsub_rn(s[5], __dsub_rn(__dmul_rn(cx, s[4]), __dmul_rn(cy, s[3])));
    s[3] = __ddiv_rn(s[3], mass); s[4] = __ddiv_rn(s[4], mass);
}

// applyRange for particle i of a group that is not blocked: the gained momentum and spin taken away, back to float.
__device__ __forceinline__ void applyCancel(int i, float* vx, float* vy, const float* px, const float* py, double dx,
                                            double dy, double dl, double cx, double cy) {
    const double x = (double)px[i], y = (double)py[i];
    const double nvx = __dsub_rn((double)vx[i], __dsub_rn(dx, __dmul_rn(dl, __dsub_rn(y, cy))));
    const double nvy = __dsub_rn((double)vy[i], __dadd_rn(dy, __dmul_rn(dl, __dsub_rn(x, cx))));
    vx[i] = __double2float_rn(nvx); vy[i] = __double2float_rn(nvy);
}
