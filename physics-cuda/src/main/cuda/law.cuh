// The solver law on CUDA: helpers shared by every kernel (links.cu, substep.cu). ASCII only: nvcc on Windows reads
// sources in the system codepage.
//
// Each function is a twin of a Kotlin function named in its comment. Every operation is an _rn intrinsic in the Kotlin
// order, so with the build flags (-fmad=false, IEEE division and square root, denormals kept; physics-cuda/build.gradle)
// the bits are those of the JVM. Never write a*b+c with plain operators here: the intrinsics keep FMA out even if a flag
// changes.
#pragma once

#define MAX_BLOCK 512

// Error flags of a launch (one int on the device, OR-ed). 0 = all fine.
#define ERR_BLOCK_TOO_BIG 1   // solver block larger than MAX_BLOCK particles: nothing done for it
#define ERR_FIBER_POW 2       // fiber thickening other than 0, 0.5 and 1 (StrictMath.pow is not ported)
#define ERR_EVENT 4           // a length limit violation would be a topology event (tear, crush): the block stopped
#define ERR_PAIR_TOO_LONG 8   // a pair "chunk x organism" longer than PAIR_MAX (PASS_CHUNK): its sums are not made
#define ERR_CHUNK_TOO_LONG 16 // a chunk of the momentum sums longer than MOM_CHUNK (PASS_CHUNK): its sums are not made

struct LawConst {
    float muscleMaxPull;   // MUSCLE_MAX_PULL
    float linkMaxStretch;  // LINK_MAX_STRETCH
    float relaxedDelta;    // RELAXED_MAX_STRETCH - LINK_MAX_STRETCH, folded by the Kotlin compiler
};

// java.lang.Math.min(float, float): NaN wins, -0 is less than +0.
__device__ __forceinline__ float jmin(float a, float b) {
    if (a != a) return a;
    if (a == 0.0f && b == 0.0f && __float_as_uint(b) == 0x80000000u) return b;
    return (a <= b) ? a : b;
}

// java.lang.Math.max(float, float): NaN wins, +0 is greater than -0.
__device__ __forceinline__ float jmax(float a, float b) {
    if (a != a) return a;
    if (a == 0.0f && b == 0.0f && __float_as_uint(a) == 0x80000000u) return b;
    return (a >= b) ? a : b;
}

// ConstraintSolver.relaxation: ((scale - 1) * 2).coerceAtMost(1); coerceAtMost is "if (this > max) max else this".
__device__ __forceinline__ float relaxation(float s) {
    float r = __fmul_rn(__fsub_rn(s, 1.0f), 2.0f);
    return (r > 1.0f) ? 1.0f : r;
}

// ConstraintSolver.tensileCompliance.
__device__ __forceinline__ float tensileCompliance(float alpha, float s) {
    return __fmul_rn(alpha, __fadd_rn(1.0f, __fmul_rn(3.0f, relaxation(s))));
}

// ConstraintSolver.linkMaxLength.
__device__ __forceinline__ float linkMaxLength(float rest, float scale, LawConst k) {
    if (scale <= 1.0f) return __fmul_rn(k.linkMaxStretch, rest);
    return __fmul_rn(rest, __fadd_rn(k.linkMaxStretch, __fmul_rn(k.relaxedDelta, relaxation(scale))));
}

// MuscleFiber.fiberAcross2: s^-2k, only k = 0, 1 and 0.5 (StrictMath.pow for other k is not ported: sets the error flag).
__device__ __forceinline__ float fiberAcross2(float s, float fk, int* err) {
    if (fk == 0.0f) return 1.0f;
    if (fk == 1.0f) return __fdiv_rn(1.0f, __fmul_rn(s, s));
    if (fk == 0.5f) return __fdiv_rn(1.0f, s);
    atomicOr(err, ERR_FIBER_POW);
    return 1.0f;
}

// MuscleFiber.fiberLinkFactor.
__device__ __forceinline__ float fiberLinkFactor(float s, float c2, float fk, int* err) {
    return __fsqrt_rn(__fadd_rn(__fmul_rn(__fmul_rn(s, s), c2), __fmul_rn(fiberAcross2(s, fk, err), __fsub_rn(1.0f, c2))));
}

// MuscleFiber.fiberAreaFactor: det F = s^(1-k); only k = 0, 1 and 0.5.
__device__ __forceinline__ float fiberAreaFactor(float s, float k, int* err) {
    if (k == 0.0f) return s;
    if (k == 1.0f) return 1.0f;
    if (k == 0.5f) return __fsqrt_rn(s);
    atomicOr(err, ERR_FIBER_POW);
    return 1.0f;
}

// MuscleFiber.fiberLinkCorrection.
__device__ __forceinline__ float fiberLinkCorrection(float len, float rest, float s, float w, float alpha, float c2,
                                                     float fk, LawConst k, int* err) {
    float target = __fmul_rn(rest, fiberLinkFactor(s, c2, fk, err));
    float cap = __fmul_rn(k.muscleMaxPull, rest);
    float over = __fsub_rn(len, target);
    if (over > cap) over = cap;
    else if (over < 0.0f && target > rest) {
        float tissue = (len < rest) ? __fsub_rn(len, rest) : 0.0f;
        float muscle = __fsub_rn(jmax(len, rest), target);
        over = __fadd_rn(tissue, (muscle < -cap) ? -cap : muscle);
    }
    return __fdiv_rn(-over, __fadd_rn(w, alpha));
}

// MuscleFiber.fiberRelaxedSoftness.
__device__ __forceinline__ float fiberRelaxedSoftness(float s, float c2) {
    return __fsqrt_rn(__fadd_rn(1.0f, __fmul_rn(__fsub_rn(__fmul_rn(s, s), 1.0f), c2)));
}

// ConstraintSolver.relaxedLinkCorrection.
__device__ __forceinline__ float relaxedLinkCorrection(float len, float rest, float scale, float w, float alpha,
                                                       bool boundary, float soft, LawConst k) {
    float stretch = __fsub_rn(len, rest);
    if (stretch <= 0.0f) return __fdiv_rn(-stretch, __fadd_rn(w, alpha));
    float elastic = __fdiv_rn(-stretch, __fadd_rn(w, tensileCompliance(alpha, soft)));
    if (len <= __fmul_rn(k.linkMaxStretch, rest) || boundary) return elastic;
    return jmin(elastic, __fdiv_rn(__fsub_rn(linkMaxLength(rest, scale, k), len), w));
}

// ConstraintSolver.muscleLinkCorrection.
__device__ __forceinline__ float muscleLinkCorrection(float len, float rest, float scale, float w, float alpha,
                                                      bool boundary, int c, const float* fiber, int fiberSize,
                                                      float fk, LawConst k, int* err) {
    if (scale <= 1.0f) {
        if (scale < 1.0f && c < fiberSize && fiber[c] < 1.0f)
            return fiberLinkCorrection(len, rest, scale, w, alpha, fiber[c], fk, k, err);
        float over = __fsub_rn(len, __fmul_rn(rest, scale));
        if (scale < 1.0f && over > __fmul_rn(k.muscleMaxPull, rest)) over = __fmul_rn(k.muscleMaxPull, rest);
        return __fdiv_rn(-over, __fadd_rn(w, alpha));
    }
    float soft = (c < fiberSize && fiber[c] < 1.0f) ? fiberRelaxedSoftness(scale, fiber[c]) : scale;
    return relaxedLinkCorrection(len, rest, scale, w, alpha, boundary, soft, k);
}

// Kotlin coerceIn(0, 1): "if (x < min) min else if (x > max) max else x" (NaN stays NaN).
__device__ __forceinline__ float coerce01(float x) {
    if (x < 0.0f) return 0.0f;
    if (x > 1.0f) return 1.0f;
    return x;
}

// ConstraintSolver.capAreaStep: the square root only past the cap.
__device__ __forceinline__ float capAreaStep(float dL, float denom, float maxStep) {
    if (__fmul_rn(__fmul_rn(dL, dL), denom) <= __fmul_rn(maxStep, maxStep)) return dL;
    return __fmul_rn(dL, __fdiv_rn(maxStep, __fmul_rn(fabsf(dL), __fsqrt_rn(denom))));
}
