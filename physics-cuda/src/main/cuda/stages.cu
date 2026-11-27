// Block stages on CUDA besides links (stage 2, see CUDA_PORT.md): triangle areas, bends and flaps. ASCII only.
//
// Twins of solveBlockAreas, solveBlockBend and solveBlockFlaps (BlockConstraintKernels.kt) with capAreaStep,
// fiberAreaFactor, tensileCompliance (ConstraintSolver.kt, MuscleFiber.kt) and flapAngleRest. Same schedule as
// links.cu: one CUDA block per solver block, positions in shared memory, steps (dependency levels of the solver's order;
// with the color order of 27.11 these are the colors) with a barrier between them. Every operation is an _rn intrinsic in
// the Kotlin order; build flags are the same (-fmad=false, IEEE division and square root, denormals kept).

#define MAX_BLOCK 512
#define ERR_BLOCK_TOO_BIG 1
#define ERR_FIBER_POW 2

#define AREA_CELL_SCALES 1
#define AREA_SOFTNESS 2
#define AREA_FIBERS 4

__device__ __forceinline__ float jmin(float a, float b) {
    if (a != a) return a;
    if (a == 0.0f && b == 0.0f && __float_as_uint(b) == 0x80000000u) return b;
    return (a <= b) ? a : b;
}

// ((scale - 1) * 2).coerceAtMost(1)
__device__ __forceinline__ float relaxation(float s) {
    float r = __fmul_rn(__fsub_rn(s, 1.0f), 2.0f);
    return (r > 1.0f) ? 1.0f : r;
}

__device__ __forceinline__ float tensileCompliance(float alpha, float s) {
    return __fmul_rn(alpha, __fadd_rn(1.0f, __fmul_rn(3.0f, relaxation(s))));
}

// fiberAreaFactor: det F = s^(1-k); only k = 0, 1 and 0.5 (StrictMath.pow for other k sets the error flag).
__device__ __forceinline__ float fiberAreaFactor(float s, float k, int* err) {
    if (k == 0.0f) return s;
    if (k == 1.0f) return 1.0f;
    if (k == 0.5f) return __fsqrt_rn(s);
    atomicOr(err, ERR_FIBER_POW);
    return 1.0f;
}

// Kotlin coerceIn(0, 1): "if (x < min) min else if (x > max) max else x" (NaN stays NaN).
__device__ __forceinline__ float coerce01(float x) {
    if (x < 0.0f) return 0.0f;
    if (x > 1.0f) return 1.0f;
    return x;
}

// capAreaStep: the square root only past the cap.
__device__ __forceinline__ float capAreaStep(float dL, float denom, float maxStep) {
    if (__fmul_rn(__fmul_rn(dL, dL), denom) <= __fmul_rn(maxStep, maxStep)) return dL;
    return __fmul_rn(dL, __fdiv_rn(maxStep, __fmul_rn(fabsf(dL), __fsqrt_rn(denom))));
}

// Block positions into shared memory; false when the block is too big (flag set, nothing done).
__device__ __forceinline__ bool loadBlock(const int* firstParticle, const float* px, const float* py, const float* invMass,
                                          float* sx, float* sy, float* sw, int* first, int* count, int* err) {
    const int b = blockIdx.x;
    *first = firstParticle[b];
    *count = firstParticle[b + 1] - *first;
    if (*count > MAX_BLOCK) {
        if (threadIdx.x == 0) atomicOr(err, ERR_BLOCK_TOO_BIG);
        return false;
    }
    for (int q = threadIdx.x; q < *count; q += blockDim.x) {
        sx[q] = px[*first + q]; sy[q] = py[*first + q]; sw[q] = invMass[*first + q];
    }
    __syncthreads();
    return true;
}

__device__ __forceinline__ void storeBlock(float* px, float* py, const float* sx, const float* sy, int first, int count) {
    __syncthreads();
    for (int q = threadIdx.x; q < count; q += blockDim.x) { px[first + q] = sx[q]; py[first + q] = sy[q]; }
}

extern "C" __global__ void block_areas(
    const int* __restrict__ firstParticle, const int* __restrict__ blockGroup, const int* __restrict__ groupStart,
    const int* __restrict__ items, float* __restrict__ px, float* __restrict__ py, const float* __restrict__ invMass,
    const int* __restrict__ triA, const int* __restrict__ triB, const int* __restrict__ triC,
    const float* __restrict__ rest2, const int* __restrict__ triMuscle, const float* __restrict__ muscleScaleOf,
    const float* __restrict__ triCellScale, const float* __restrict__ triSoftness,
    const unsigned char* __restrict__ aliveById, const int* __restrict__ triId,
    const unsigned char* __restrict__ fiberById, int fiberByIdSize, int flags, float fiberK,
    float alpha, float alphaInverted, float maxStep, float pullCap, int* __restrict__ err)
{
    __shared__ float sx[MAX_BLOCK];
    __shared__ float sy[MAX_BLOCK];
    __shared__ float sw[MAX_BLOCK];
    int first, count;
    if (!loadBlock(firstParticle, px, py, invMass, sx, sy, sw, &first, &count, err)) return;
    const int b = blockIdx.x;
    for (int g = blockGroup[b]; g < blockGroup[b + 1]; g++) {
        for (int x = groupStart[g] + threadIdx.x; x < groupStart[g + 1]; x += blockDim.x) {
            const int t = items[x];
            const int id = triId[t];
            if (!aliveById[id]) continue;
            const int i0 = triA[t] - first, i1 = triB[t] - first, i2 = triC[t] - first;
            const float x0 = sx[i0], y0 = sy[i0], x1 = sx[i1], y1 = sy[i1], x2 = sx[i2], y2 = sy[i2];
            const float g0x = __fsub_rn(y1, y2), g0y = __fsub_rn(x2, x1);
            const float g1x = __fsub_rn(y2, y0), g1y = __fsub_rn(x0, x2);
            const float g2x = __fsub_rn(y0, y1), g2y = __fsub_rn(x1, x0);
            const float w0 = sw[i0], w1 = sw[i1], w2 = sw[i2];
            const float denom = __fadd_rn(__fadd_rn(
                __fmul_rn(w0, __fadd_rn(__fmul_rn(g0x, g0x), __fmul_rn(g0y, g0y))),
                __fmul_rn(w1, __fadd_rn(__fmul_rn(g1x, g1x), __fmul_rn(g1y, g1y)))),
                __fmul_rn(w2, __fadd_rn(__fmul_rn(g2x, g2x), __fmul_rn(g2y, g2y))));
            if (denom < 1e-18f) continue;
            const int m = triMuscle[t];
            const float s0 = (m < 0) ? 1.0f : muscleScaleOf[m];
            const float s = (flags & AREA_CELL_SCALES) ? __fmul_rn(s0, triCellScale[t]) : s0;
            const float active = jmin(1.0f, s);
            const bool fiberArea = s < 1.0f && (flags & AREA_FIBERS) && id < fiberByIdSize && fiberById[id];
            const float restArea2 = fiberArea ? __fmul_rn(rest2[t], fiberAreaFactor(s, fiberK, err))
                                              : __fmul_rn(__fmul_rn(rest2[t], active), active);
            const float area2 = __fsub_rn(__fmul_rn(__fsub_rn(x1, x0), __fsub_rn(y2, y0)),
                                          __fmul_rn(__fsub_rn(y1, y0), __fsub_rn(x2, x0)));
            const float material = (flags & AREA_SOFTNESS) ? __fmul_rn(alpha, triSoftness[t]) : alpha;
            const float alphaT = (s > 1.0f && area2 > restArea2) ? tensileCompliance(material, s) : material;
            // AREA_SMOOTH_RAMP = true
            const float q = coerce01(__fdiv_rn(area2, restArea2));
            const float a = __fadd_rn(alphaInverted, __fmul_rn(__fmul_rn(__fsub_rn(alphaT, alphaInverted), q), q));
            float excess = __fsub_rn(area2, restArea2);
            const bool capped = fiberArea ? (fiberAreaFactor(s, fiberK, err) < 1.0f) : (active < 1.0f);
            if (capped) { const float cap = __fmul_rn(pullCap, rest2[t]); if (excess > cap) excess = cap; }
            float dL = __fdiv_rn(-excess, __fadd_rn(denom, a));
            if (maxStep > 0.0f) dL = capAreaStep(dL, denom, maxStep);
            sx[i0] = __fadd_rn(x0, __fmul_rn(__fmul_rn(w0, dL), g0x)); sy[i0] = __fadd_rn(y0, __fmul_rn(__fmul_rn(w0, dL), g0y));
            sx[i1] = __fadd_rn(x1, __fmul_rn(__fmul_rn(w1, dL), g1x)); sy[i1] = __fadd_rn(y1, __fmul_rn(__fmul_rn(w1, dL), g1y));
            sx[i2] = __fadd_rn(x2, __fmul_rn(__fmul_rn(w2, dL), g2x)); sy[i2] = __fadd_rn(y2, __fmul_rn(__fmul_rn(w2, dL), g2y));
        }
        __syncthreads();
    }
    storeBlock(px, py, sx, sy, first, count);
}

extern "C" __global__ void block_bends(
    const int* __restrict__ firstParticle, const int* __restrict__ blockGroup, const int* __restrict__ groupStart,
    const int* __restrict__ items, float* __restrict__ px, float* __restrict__ py, const float* __restrict__ invMass,
    const int* __restrict__ bendA, const int* __restrict__ bendB, const float* __restrict__ bendRest, float alpha,
    int* __restrict__ err)
{
    __shared__ float sx[MAX_BLOCK];
    __shared__ float sy[MAX_BLOCK];
    __shared__ float sw[MAX_BLOCK];
    int first, count;
    if (!loadBlock(firstParticle, px, py, invMass, sx, sy, sw, &first, &count, err)) return;
    const int b = blockIdx.x;
    for (int g = blockGroup[b]; g < blockGroup[b + 1]; g++) {
        for (int x = groupStart[g] + threadIdx.x; x < groupStart[g + 1]; x += blockDim.x) {
            const int c = items[x];
            const int i = bendA[c] - first, j = bendB[c] - first;
            const float wi = sw[i], wj = sw[j];
            const float w = __fadd_rn(wi, wj);
            if (w == 0.0f) continue;
            float dx = __fsub_rn(sx[i], sx[j]);
            float dy = __fsub_rn(sy[i], sy[j]);
            const float len = __fsqrt_rn(__fadd_rn(__fmul_rn(dx, dx), __fmul_rn(dy, dy)));
            if (len < 1e-12f) continue;
            const float inv = __fdiv_rn(1.0f, len);
            dx = __fmul_rn(dx, inv); dy = __fmul_rn(dy, inv);
            const float dL = __fdiv_rn(-__fsub_rn(len, bendRest[c]), __fadd_rn(w, alpha));
            const float ex = __fmul_rn(dx, dL), ey = __fmul_rn(dy, dL);
            sx[i] = __fadd_rn(sx[i], __fmul_rn(ex, wi)); sy[i] = __fadd_rn(sy[i], __fmul_rn(ey, wi));
            sx[j] = __fsub_rn(sx[j], __fmul_rn(ex, wj)); sy[j] = __fsub_rn(sy[j], __fmul_rn(ey, wj));
        }
        __syncthreads();
    }
    storeBlock(px, py, sx, sy, first, count);
}

// flapAngleRest: the flap length from the adult angle at the vertex and the current distances to the ends.
__device__ __forceinline__ float flapAngleRest(int v, int i, int j, int first, const float* bodyX, const float* bodyY,
                                               const float* sx, const float* sy) {
    const int gv = v + first, gi = i + first, gj = j + first;
    const float ax = __fsub_rn(bodyX[gi], bodyX[gv]), ay = __fsub_rn(bodyY[gi], bodyY[gv]);
    const float bx = __fsub_rn(bodyX[gj], bodyX[gv]), by = __fsub_rn(bodyY[gj], bodyY[gv]);
    const float la = __fsqrt_rn(__fadd_rn(__fmul_rn(ax, ax), __fmul_rn(ay, ay)));
    const float lb = __fsqrt_rn(__fadd_rn(__fmul_rn(bx, bx), __fmul_rn(by, by)));
    if (la < 1e-12f || lb < 1e-12f) return 0.0f;
    const float cs = __fdiv_rn(__fadd_rn(__fmul_rn(ax, bx), __fmul_rn(ay, by)), __fmul_rn(la, lb));
    const float dix = __fsub_rn(sx[i], sx[v]), diy = __fsub_rn(sy[i], sy[v]);
    const float djx = __fsub_rn(sx[j], sx[v]), djy = __fsub_rn(sy[j], sy[v]);
    const float d1 = __fsqrt_rn(__fadd_rn(__fmul_rn(dix, dix), __fmul_rn(diy, diy)));
    const float d2 = __fsqrt_rn(__fadd_rn(__fmul_rn(djx, djx), __fmul_rn(djy, djy)));
    const float r2 = __fsub_rn(__fadd_rn(__fmul_rn(d1, d1), __fmul_rn(d2, d2)),
                               __fmul_rn(__fmul_rn(__fmul_rn(2.0f, d1), d2), cs));
    return (r2 > 0.0f) ? __fsqrt_rn(r2) : 0.0f;
}

extern "C" __global__ void block_flaps(
    const int* __restrict__ firstParticle, const int* __restrict__ blockGroup, const int* __restrict__ groupStart,
    const int* __restrict__ items, float* __restrict__ px, float* __restrict__ py, const float* __restrict__ invMass,
    const int* __restrict__ flapA, const int* __restrict__ flapB, const int* __restrict__ flapV,
    const float* __restrict__ flapRest, int rampOn, const float* __restrict__ ramp,
    const float* __restrict__ bodyX, const float* __restrict__ bodyY, float alpha, int* __restrict__ err)
{
    __shared__ float sx[MAX_BLOCK];
    __shared__ float sy[MAX_BLOCK];
    __shared__ float sw[MAX_BLOCK];
    int first, count;
    if (!loadBlock(firstParticle, px, py, invMass, sx, sy, sw, &first, &count, err)) return;
    const int b = blockIdx.x;
    for (int g = blockGroup[b]; g < blockGroup[b + 1]; g++) {
        for (int x = groupStart[g] + threadIdx.x; x < groupStart[g + 1]; x += blockDim.x) {
            const int c = items[x];
            const int gi = flapA[c], gj = flapB[c], gv = flapV[c];
            const int i = gi - first, j = gj - first, v = gv - first;
            const float wi = sw[i], wj = sw[j];
            const float w = __fadd_rn(wi, wj);
            if (w == 0.0f) continue;
            float dx = __fsub_rn(sx[i], sx[j]);
            float dy = __fsub_rn(sy[i], sy[j]);
            const float len = __fsqrt_rn(__fadd_rn(__fmul_rn(dx, dx), __fmul_rn(dy, dy)));
            float rest = flapRest[c];
            if (rampOn && (ramp[gi] < 1.0f || ramp[gj] < 1.0f || ramp[gv] < 1.0f))
                rest = jmin(rest, flapAngleRest(v, i, j, first, bodyX, bodyY, sx, sy));
            if (len >= rest || len < 1e-12f) continue;
            dx = __fdiv_rn(dx, len); dy = __fdiv_rn(dy, len);
            const float dL = __fdiv_rn(-__fsub_rn(len, rest), __fadd_rn(w, alpha));
            const float ex = __fmul_rn(dx, dL), ey = __fmul_rn(dy, dL);
            sx[i] = __fadd_rn(sx[i], __fmul_rn(ex, wi)); sy[i] = __fadd_rn(sy[i], __fmul_rn(ey, wi));
            sx[j] = __fsub_rn(sx[j], __fmul_rn(ex, wj)); sy[j] = __fsub_rn(sy[j], __fmul_rn(ey, wj));
        }
        __syncthreads();
    }
    storeBlock(px, py, sx, sy, first, count);
}

// projectBoneInto (BoneSolver.kt): one thread per bone, the bone's sums in the Kotlin order (members one by one); bones of
// a block share no particle, so all of them go at once. Corrections go to the scratch arrays at the bone's member offset.
extern "C" __global__ void block_bones(
    const int* __restrict__ firstParticle, const int* __restrict__ blockBoneStart, const int* __restrict__ blockBones,
    const int* __restrict__ memberStart, const int* __restrict__ members, const float* __restrict__ q0x,
    const float* __restrict__ q0y, const float* __restrict__ matchWeight, float* __restrict__ px, float* __restrict__ py,
    const float* __restrict__ invMass, float* __restrict__ boneDx, float* __restrict__ boneDy, float cap, int* __restrict__ err)
{
    __shared__ float sx[MAX_BLOCK];
    __shared__ float sy[MAX_BLOCK];
    __shared__ float sw[MAX_BLOCK];
    int first, count;
    if (!loadBlock(firstParticle, px, py, invMass, sx, sy, sw, &first, &count, err)) return;
    const int b = blockIdx.x;
    for (int x = blockBoneStart[b] + threadIdx.x; x < blockBoneStart[b + 1]; x += blockDim.x) {
        const int bone = blockBones[x];
        const int m0 = memberStart[bone], m1 = memberStart[bone + 1];
        const int i0 = members[m0] - first;
        const float ox = sx[i0], oy = sy[i0];
        float cx = 0.0f, cy = 0.0f, wsum = 0.0f;
        for (int k = m0; k < m1; k++) {
            const int i = members[k] - first;
            const float w = matchWeight[members[k]];
            cx = __fadd_rn(cx, __fmul_rn(w, __fsub_rn(sx[i], ox)));
            cy = __fadd_rn(cy, __fmul_rn(w, __fsub_rn(sy[i], oy)));
            wsum = __fadd_rn(wsum, w);
        }
        if (wsum <= 0.0f) continue;
        cx = __fdiv_rn(cx, wsum); cy = __fdiv_rn(cy, wsum);
        float s = 0.0f, t = 0.0f;
        for (int k = m0; k < m1; k++) {
            const int i = members[k] - first;
            const float w = matchWeight[members[k]];
            const float ppx = __fsub_rn(__fsub_rn(sx[i], ox), cx), ppy = __fsub_rn(__fsub_rn(sy[i], oy), cy);
            s = __fadd_rn(s, __fmul_rn(w, __fadd_rn(__fmul_rn(q0x[k], ppx), __fmul_rn(q0y[k], ppy))));
            t = __fadd_rn(t, __fmul_rn(w, __fsub_rn(__fmul_rn(q0x[k], ppy), __fmul_rn(q0y[k], ppx))));
        }
        const float norm = __fsqrt_rn(__fadd_rn(__fmul_rn(s, s), __fmul_rn(t, t)));
        if (norm < 1e-12f) continue;
        const float cs = __fdiv_rn(s, norm), sn = __fdiv_rn(t, norm);
        float sdx = 0.0f, sdy = 0.0f;
        for (int k = m0; k < m1; k++) {
            const int i = members[k] - first;
            const float tx = __fsub_rn(__fadd_rn(__fadd_rn(ox, cx), __fmul_rn(cs, q0x[k])), __fmul_rn(sn, q0y[k]));
            const float ty = __fadd_rn(__fadd_rn(__fadd_rn(oy, cy), __fmul_rn(sn, q0x[k])), __fmul_rn(cs, q0y[k]));
            boneDx[k] = __fsub_rn(tx, sx[i]); boneDy[k] = __fsub_rn(ty, sy[i]);
            const float w = matchWeight[members[k]];
            sdx = __fadd_rn(sdx, __fmul_rn(w, boneDx[k])); sdy = __fadd_rn(sdy, __fmul_rn(w, boneDy[k]));
        }
        const float mdx = __fdiv_rn(sdx, wsum), mdy = __fdiv_rn(sdy, wsum);
        float maxD2 = 0.0f;
        for (int k = m0; k < m1; k++) {
            if (matchWeight[members[k]] == 0.0f) continue;
            const float dx = __fsub_rn(boneDx[k], mdx), dy = __fsub_rn(boneDy[k], mdy);
            const float d2 = __fadd_rn(__fmul_rn(dx, dx), __fmul_rn(dy, dy));
            if (d2 > maxD2) maxD2 = d2;
        }
        float scale = 1.0f;
        if (maxD2 > __fmul_rn(cap, cap)) scale = __fdiv_rn(cap, __fsqrt_rn(maxD2));
        for (int k = m0; k < m1; k++) {
            if (matchWeight[members[k]] == 0.0f) continue;
            const int i = members[k] - first;
            sx[i] = __fadd_rn(sx[i], __fmul_rn(__fsub_rn(boneDx[k], mdx), scale));
            sy[i] = __fadd_rn(sy[i], __fmul_rn(__fsub_rn(boneDy[k], mdy), scale));
        }
    }
    storeBlock(px, py, sx, sy, first, count);
}
