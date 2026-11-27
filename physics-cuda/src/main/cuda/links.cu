// Block link pass on CUDA (stage 1, see CUDA_PORT.md). ASCII only: nvcc on Windows reads sources in the system codepage.
//
// Twin of the Kotlin solver: BlockedIteration.kt solveBlockLinks / solveBlockLinksCells and the kernels
// solveDistanceConstraint* in ConstraintSolver.kt; the law is muscleLinkCorrection, relaxedLinkCorrection
// (ConstraintSolver.kt) and fiberLinkCorrection, fiberRelaxedSoftness (MuscleFiber.kt). Arithmetic is copied operation
// by operation in the same order. Build flags (physics-cuda/build.gradle): -fmad=false (no fused multiply-add: the PTX
// gets .rn on every mul/add and the driver does not fuse those either), IEEE division and square root, denormals kept.
//
// One CUDA block per solver block (a contiguous range of at most 512 particles): positions live in shared memory for the
// whole pass. Links of the solver block are split into dependency levels (LinkPassExport.kt): a link's level is one more
// than the highest level of earlier links of the block on its particles. Links of one level share no particle and are
// solved by all threads at once; levels go up (backwards: down) with a barrier between them. Every pair of links with a
// common particle keeps its order, so sequential Gauss-Seidel gives the same bits (LinkPassExportTest checks this order
// on the CPU). Typical block: about 100 levels of 4-7 links, so one warp per block is enough.

#define MAX_BLOCK 512

#define KIND_PLAIN 0
#define KIND_SCALED 1
#define KIND_SOFT 2
#define KIND_CELLS 3
#define KIND_SOFT_CELLS 4

#define ERR_BLOCK_TOO_BIG 1
#define ERR_FIBER_POW 2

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

// ((scale - 1) * 2).coerceAtMost(1): coerceAtMost is "if (this > max) max else this".
__device__ __forceinline__ float relaxation(float s) {
    float r = __fmul_rn(__fsub_rn(s, 1.0f), 2.0f);
    return (r > 1.0f) ? 1.0f : r;
}

__device__ __forceinline__ float tensileCompliance(float alpha, float s) {
    return __fmul_rn(alpha, __fadd_rn(1.0f, __fmul_rn(3.0f, relaxation(s))));
}

__device__ __forceinline__ float linkMaxLength(float rest, float scale, LawConst k) {
    if (scale <= 1.0f) return __fmul_rn(k.linkMaxStretch, rest);
    return __fmul_rn(rest, __fadd_rn(k.linkMaxStretch, __fmul_rn(k.relaxedDelta, relaxation(scale))));
}

// fiberAcross2: s^-2k, only k = 0, 1 and 0.5 (StrictMath.pow for other k is not ported: sets the error flag).
__device__ __forceinline__ float fiberAcross2(float s, float fk, int* err) {
    if (fk == 0.0f) return 1.0f;
    if (fk == 1.0f) return __fdiv_rn(1.0f, __fmul_rn(s, s));
    if (fk == 0.5f) return __fdiv_rn(1.0f, s);
    atomicOr(err, ERR_FIBER_POW);
    return 1.0f;
}

__device__ __forceinline__ float fiberLinkFactor(float s, float c2, float fk, int* err) {
    return __fsqrt_rn(__fadd_rn(__fmul_rn(__fmul_rn(s, s), c2), __fmul_rn(fiberAcross2(s, fk, err), __fsub_rn(1.0f, c2))));
}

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

__device__ __forceinline__ float fiberRelaxedSoftness(float s, float c2) {
    return __fsqrt_rn(__fadd_rn(1.0f, __fmul_rn(__fsub_rn(__fmul_rn(s, s), 1.0f), c2)));
}

__device__ __forceinline__ float relaxedLinkCorrection(float len, float rest, float scale, float w, float alpha,
                                                       bool boundary, float soft, LawConst k) {
    float stretch = __fsub_rn(len, rest);
    if (stretch <= 0.0f) return __fdiv_rn(-stretch, __fadd_rn(w, alpha));
    float elastic = __fdiv_rn(-stretch, __fadd_rn(w, tensileCompliance(alpha, soft)));
    if (len <= __fmul_rn(k.linkMaxStretch, rest) || boundary) return elastic;
    return jmin(elastic, __fdiv_rn(__fsub_rn(linkMaxLength(rest, scale, k), len), w));
}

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

extern "C" __global__ void block_links(
    const int* __restrict__ firstParticle, const int* __restrict__ blockGroup, const int* __restrict__ groupStart,
    const int* __restrict__ linkOf,
    float* __restrict__ px, float* __restrict__ py, const float* __restrict__ invMass,
    const int* __restrict__ conA, const int* __restrict__ conB, const float* __restrict__ conRest,
    const int* __restrict__ conMuscle, const unsigned char* __restrict__ conDead,
    const unsigned char* __restrict__ conBoundary, const float* __restrict__ conCellScale,
    const float* __restrict__ conSoftness, const float* __restrict__ conFiberC2, int fiberSize,
    const float* __restrict__ muscleScaleOf,
    float alpha, int kind, float fiberK, int backwards, LawConst law, int* __restrict__ err)
{
    __shared__ float sx[MAX_BLOCK];
    __shared__ float sy[MAX_BLOCK];
    __shared__ float sw[MAX_BLOCK];
    const int b = blockIdx.x;
    const int first = firstParticle[b];
    const int count = firstParticle[b + 1] - first;
    if (count > MAX_BLOCK) {
        if (threadIdx.x == 0) atomicOr(err, ERR_BLOCK_TOO_BIG);
        return;
    }
    for (int q = threadIdx.x; q < count; q += blockDim.x) {
        sx[q] = px[first + q]; sy[q] = py[first + q]; sw[q] = invMass[first + q];
    }
    __syncthreads();
    const int g0 = blockGroup[b], groups = blockGroup[b + 1] - g0;
    for (int step = 0; step < groups; step++) {
        const int g = backwards ? g0 + groups - 1 - step : g0 + step;
        for (int x = groupStart[g] + threadIdx.x; x < groupStart[g + 1]; x += blockDim.x) {
            const int c = linkOf[x];
            if (conDead[c]) continue;
            const int i = conA[c] - first, j = conB[c] - first;
            const float wi = sw[i], wj = sw[j];
            const float w = __fadd_rn(wi, wj);
            if (w == 0.0f) continue;
            float dx = __fsub_rn(sx[i], sx[j]);
            float dy = __fsub_rn(sy[i], sy[j]);
            const float len = __fsqrt_rn(__fadd_rn(__fmul_rn(dx, dx), __fmul_rn(dy, dy)));
            if (len < 1e-12f) continue;
            const float inv = __fdiv_rn(1.0f, len);
            dx = __fmul_rn(dx, inv); dy = __fmul_rn(dy, inv);
            const int m = conMuscle[c];
            const float rest = conRest[c];
            float dL;
            if (kind == KIND_PLAIN) {
                const float scale = (m < 0) ? 1.0f : muscleScaleOf[m];
                float over = __fsub_rn(len, __fmul_rn(rest, scale));
                if (scale < 1.0f && over > __fmul_rn(law.muscleMaxPull, rest)) over = __fmul_rn(law.muscleMaxPull, rest);
                dL = __fdiv_rn(-over, __fadd_rn(w, alpha));
            } else {
                float scale;
                if (kind == KIND_CELLS || kind == KIND_SOFT_CELLS) scale = conCellScale[c];
                else scale = __fmul_rn((m < 0) ? 1.0f : muscleScaleOf[m], conCellScale[c]);
                const float a = (kind == KIND_SOFT || kind == KIND_SOFT_CELLS) ? __fmul_rn(alpha, conSoftness[c]) : alpha;
                dL = muscleLinkCorrection(len, rest, scale, w, a, conBoundary[c] != 0, c, conFiberC2, fiberSize, fiberK,
                                          law, err);
            }
            // px[i] += dx * dL * wi: (dx * dL) * wi, then the add; px[j] -= the same with wj.
            const float ex = __fmul_rn(dx, dL), ey = __fmul_rn(dy, dL);
            sx[i] = __fadd_rn(sx[i], __fmul_rn(ex, wi)); sy[i] = __fadd_rn(sy[i], __fmul_rn(ey, wi));
            sx[j] = __fsub_rn(sx[j], __fmul_rn(ex, wj)); sy[j] = __fsub_rn(sy[j], __fmul_rn(ey, wj));
        }
        __syncthreads();
    }
    for (int q = threadIdx.x; q < count; q += blockDim.x) {
        px[first + q] = sx[q]; py[first + q] = sy[q];
    }
}
