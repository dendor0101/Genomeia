// Stages of a constraint bucket (a solver block or a seam bucket) on CUDA: one implementation for every kernel. ASCII only.
//
// Twins of BlockedIteration.kt (solveBlockLinks*, solveConstraintBlockFrom), BlockConstraintKernels.kt (solveBlockAreas,
// solveBlockBend, solveBlockFlaps, solveBlockLimits, solveBlockNearLimits), ConstraintSolver.kt (solveDistanceConstraint*,
// solveLimitItemSerial, solveLinkLimitViolation, applyLinkLimitCorrection), BoneSolver.kt (projectBoneInto) and
// MediumSolver.kt (integrateRange). The law helpers are in law.cuh.
//
// One CUDA block per bucket. A solver block keeps its particles in shared memory (SharedView: particle g at g - first);
// a seam bucket works on global memory (GlobalView), because its particles span the blocks of a body. Constraints of a
// bucket go in steps (dependency levels of the solver's order; with the color order of 27.11 these are the colors):
// constraints of one step share no particle and are solved by all threads at once, steps go in order with a barrier.
// Every pair of constraints with a common particle keeps its order, so the bits are those of the sequential solver.
#pragma once
#include "law.cuh"

struct SharedView {
    float* x; float* y; const float* w; int first;
    __device__ __forceinline__ int at(int g) const { return g - first; }   // particle -> index in the view
    __device__ __forceinline__ int g(int i) const { return i + first; }    // index in the view -> particle
};

struct GlobalView {
    float* x; float* y; const float* w;
    __device__ __forceinline__ int at(int g) const { return g; }
    __device__ __forceinline__ int g(int i) const { return i; }
};

// ---------------------------------------------------------------- links

#define KIND_PLAIN 0       // solveDistanceConstraint
#define KIND_SCALED 1      // solveDistanceConstraintScaled
#define KIND_SOFT 2        // solveDistanceConstraintSoft
#define KIND_CELLS 3       // solveDistanceConstraintCells
#define KIND_SOFT_CELLS 4  // solveDistanceConstraintSoftCells

struct LinkData {
    const int* conA; const int* conB; const float* conRest; const int* conMuscle; const unsigned char* conDead;
    const unsigned char* conBoundary; const float* conCellScale; const float* conSoftness; const float* conFiberC2;
    const float* muscleScaleOf; int fiberSize; int kind; float alpha; float fiberK; LawConst law;
};

// Links items[from, to) of one step.
template <class V>
__device__ __forceinline__ void linkStep(const V& v, const int* items, int from, int to, const LinkData& L, int* err) {
    for (int x = from + threadIdx.x; x < to; x += blockDim.x) {
        const int c = items[x];
        if (L.conDead[c]) continue;
        const int i = v.at(L.conA[c]), j = v.at(L.conB[c]);
        const float wi = v.w[i], wj = v.w[j];
        const float w = __fadd_rn(wi, wj);
        if (w == 0.0f) continue;
        float dx = __fsub_rn(v.x[i], v.x[j]);
        float dy = __fsub_rn(v.y[i], v.y[j]);
        const float len = __fsqrt_rn(__fadd_rn(__fmul_rn(dx, dx), __fmul_rn(dy, dy)));
        if (len < 1e-12f) continue;
        const float inv = __fdiv_rn(1.0f, len);
        dx = __fmul_rn(dx, inv); dy = __fmul_rn(dy, inv);
        const float rest = L.conRest[c];
        float dL;
        if (L.kind == KIND_PLAIN) {
            const int m = L.conMuscle[c];
            const float scale = (m < 0) ? 1.0f : L.muscleScaleOf[m];
            float over = __fsub_rn(len, __fmul_rn(rest, scale));
            if (scale < 1.0f && over > __fmul_rn(L.law.muscleMaxPull, rest)) over = __fmul_rn(L.law.muscleMaxPull, rest);
            dL = __fdiv_rn(-over, __fadd_rn(w, L.alpha));
        } else {
            float scale;
            if (L.kind == KIND_CELLS || L.kind == KIND_SOFT_CELLS) scale = L.conCellScale[c];
            else {
                const int m = L.conMuscle[c];
                scale = __fmul_rn((m < 0) ? 1.0f : L.muscleScaleOf[m], L.conCellScale[c]);
            }
            const float a = (L.kind == KIND_SOFT || L.kind == KIND_SOFT_CELLS) ? __fmul_rn(L.alpha, L.conSoftness[c]) : L.alpha;
            dL = muscleLinkCorrection(len, rest, scale, w, a, L.conBoundary[c] != 0, c, L.conFiberC2, L.fiberSize, L.fiberK,
                                      L.law, err);
        }
        // px[i] += dx * dL * wi: (dx * dL) * wi, then the add; px[j] -= the same with wj.
        const float ex = __fmul_rn(dx, dL), ey = __fmul_rn(dy, dL);
        v.x[i] = __fadd_rn(v.x[i], __fmul_rn(ex, wi)); v.y[i] = __fadd_rn(v.y[i], __fmul_rn(ey, wi));
        v.x[j] = __fsub_rn(v.x[j], __fmul_rn(ex, wj)); v.y[j] = __fsub_rn(v.y[j], __fmul_rn(ey, wj));
    }
}

// All steps of the links of bucket b: forward, or backward from the last step (sweepBackwards). The steps of bucket b are
// group[b] until groupEnd[b]; the items of step g are groupStart[g] until groupStart[g + 1] (the step after the last one of a
// bucket holds its end): with contiguous buckets groupEnd is group + 1, with buckets in places on the card - its own array.
template <class V>
__device__ __forceinline__ void linkSteps(const V& v, const int* group, const int* groupEnd, const int* groupStart, const int* items, int b,
                                          bool backwards, const LinkData& L, int* err) {
    const int g0 = group[b], groups = groupEnd[b] - g0;
    for (int s = 0; s < groups; s++) {
        const int g = backwards ? g0 + groups - 1 - s : g0 + s;
        linkStep(v, items, groupStart[g], groupStart[g + 1], L, err);
        __syncthreads();
    }
}

// ---------------------------------------------------------------- triangle areas

#define AREA_CELL_SCALES 1
#define AREA_SOFTNESS 2
#define AREA_FIBERS 4

struct AreaData {
    const int* triA; const int* triB; const int* triC; const float* rest2; const int* triMuscle;
    const float* muscleScaleOf; const float* triCellScale; const float* triSoftness; const unsigned char* aliveById;
    const int* triId; const unsigned char* fiberById; int fiberByIdSize; int flags; float fiberK;
    float alpha; float alphaInverted; float maxStep; float pullCap;
};

template <class V>
__device__ __forceinline__ void areaStep(const V& v, const int* items, int from, int to, const AreaData& A, int* err) {
    for (int x = from + threadIdx.x; x < to; x += blockDim.x) {
        const int t = items[x];
        const int id = A.triId[t];
        if (!A.aliveById[id]) continue;
        const int i0 = v.at(A.triA[t]), i1 = v.at(A.triB[t]), i2 = v.at(A.triC[t]);
        const float x0 = v.x[i0], y0 = v.y[i0], x1 = v.x[i1], y1 = v.y[i1], x2 = v.x[i2], y2 = v.y[i2];
        const float g0x = __fsub_rn(y1, y2), g0y = __fsub_rn(x2, x1);
        const float g1x = __fsub_rn(y2, y0), g1y = __fsub_rn(x0, x2);
        const float g2x = __fsub_rn(y0, y1), g2y = __fsub_rn(x1, x0);
        const float w0 = v.w[i0], w1 = v.w[i1], w2 = v.w[i2];
        const float denom = __fadd_rn(__fadd_rn(
            __fmul_rn(w0, __fadd_rn(__fmul_rn(g0x, g0x), __fmul_rn(g0y, g0y))),
            __fmul_rn(w1, __fadd_rn(__fmul_rn(g1x, g1x), __fmul_rn(g1y, g1y)))),
            __fmul_rn(w2, __fadd_rn(__fmul_rn(g2x, g2x), __fmul_rn(g2y, g2y))));
        if (denom < 1e-18f) continue;
        const int m = A.triMuscle[t];
        const float s0 = (m < 0) ? 1.0f : A.muscleScaleOf[m];
        const float s = (A.flags & AREA_CELL_SCALES) ? __fmul_rn(s0, A.triCellScale[t]) : s0;
        const float active = jmin(1.0f, s);
        const bool fiberArea = s < 1.0f && (A.flags & AREA_FIBERS) && id < A.fiberByIdSize && A.fiberById[id];
        const float restArea2 = fiberArea ? __fmul_rn(A.rest2[t], fiberAreaFactor(s, A.fiberK, err))
                                          : __fmul_rn(__fmul_rn(A.rest2[t], active), active);
        const float area2 = __fsub_rn(__fmul_rn(__fsub_rn(x1, x0), __fsub_rn(y2, y0)),
                                      __fmul_rn(__fsub_rn(y1, y0), __fsub_rn(x2, x0)));
        const float material = (A.flags & AREA_SOFTNESS) ? __fmul_rn(A.alpha, A.triSoftness[t]) : A.alpha;
        const float alphaT = (s > 1.0f && area2 > restArea2) ? tensileCompliance(material, s) : material;
        // AREA_SMOOTH_RAMP = true
        const float q = coerce01(__fdiv_rn(area2, restArea2));
        const float a = __fadd_rn(A.alphaInverted, __fmul_rn(__fmul_rn(__fsub_rn(alphaT, A.alphaInverted), q), q));
        float excess = __fsub_rn(area2, restArea2);
        const bool capped = fiberArea ? (fiberAreaFactor(s, A.fiberK, err) < 1.0f) : (active < 1.0f);
        if (capped) { const float cap = __fmul_rn(A.pullCap, A.rest2[t]); if (excess > cap) excess = cap; }
        float dL = __fdiv_rn(-excess, __fadd_rn(denom, a));
        if (A.maxStep > 0.0f) dL = capAreaStep(dL, denom, A.maxStep);
        v.x[i0] = __fadd_rn(x0, __fmul_rn(__fmul_rn(w0, dL), g0x)); v.y[i0] = __fadd_rn(y0, __fmul_rn(__fmul_rn(w0, dL), g0y));
        v.x[i1] = __fadd_rn(x1, __fmul_rn(__fmul_rn(w1, dL), g1x)); v.y[i1] = __fadd_rn(y1, __fmul_rn(__fmul_rn(w1, dL), g1y));
        v.x[i2] = __fadd_rn(x2, __fmul_rn(__fmul_rn(w2, dL), g2x)); v.y[i2] = __fadd_rn(y2, __fmul_rn(__fmul_rn(w2, dL), g2y));
    }
}

// ---------------------------------------------------------------- bends

struct BendData { const int* bendA; const int* bendB; const float* bendRest; float alpha; };

template <class V>
__device__ __forceinline__ void bendStep(const V& v, const int* items, int from, int to, const BendData& B) {
    for (int x = from + threadIdx.x; x < to; x += blockDim.x) {
        const int c = items[x];
        const int i = v.at(B.bendA[c]), j = v.at(B.bendB[c]);
        const float wi = v.w[i], wj = v.w[j];
        const float w = __fadd_rn(wi, wj);
        if (w == 0.0f) continue;
        float dx = __fsub_rn(v.x[i], v.x[j]);
        float dy = __fsub_rn(v.y[i], v.y[j]);
        const float len = __fsqrt_rn(__fadd_rn(__fmul_rn(dx, dx), __fmul_rn(dy, dy)));
        if (len < 1e-12f) continue;
        const float inv = __fdiv_rn(1.0f, len);
        dx = __fmul_rn(dx, inv); dy = __fmul_rn(dy, inv);
        const float dL = __fdiv_rn(-__fsub_rn(len, B.bendRest[c]), __fadd_rn(w, B.alpha));
        const float ex = __fmul_rn(dx, dL), ey = __fmul_rn(dy, dL);
        v.x[i] = __fadd_rn(v.x[i], __fmul_rn(ex, wi)); v.y[i] = __fadd_rn(v.y[i], __fmul_rn(ey, wi));
        v.x[j] = __fsub_rn(v.x[j], __fmul_rn(ex, wj)); v.y[j] = __fsub_rn(v.y[j], __fmul_rn(ey, wj));
    }
}

// ---------------------------------------------------------------- flaps

struct FlapData {
    const int* flapA; const int* flapB; const int* flapV; const float* flapRest; const float* ramp;
    const float* bodyX; const float* bodyY; int rampOn; float alpha;
};

// BlockConstraintKernels.flapAngleRest: the flap length from the adult angle at the vertex and the current distances.
template <class V>
__device__ __forceinline__ float flapAngleRest(const V& v, int gv, int gi, int gj, const FlapData& F) {
    const float ax = __fsub_rn(F.bodyX[gi], F.bodyX[gv]), ay = __fsub_rn(F.bodyY[gi], F.bodyY[gv]);
    const float bx = __fsub_rn(F.bodyX[gj], F.bodyX[gv]), by = __fsub_rn(F.bodyY[gj], F.bodyY[gv]);
    const float la = __fsqrt_rn(__fadd_rn(__fmul_rn(ax, ax), __fmul_rn(ay, ay)));
    const float lb = __fsqrt_rn(__fadd_rn(__fmul_rn(bx, bx), __fmul_rn(by, by)));
    if (la < 1e-12f || lb < 1e-12f) return 0.0f;
    const float cs = __fdiv_rn(__fadd_rn(__fmul_rn(ax, bx), __fmul_rn(ay, by)), __fmul_rn(la, lb));
    const int v0 = v.at(gv), i = v.at(gi), j = v.at(gj);
    const float dix = __fsub_rn(v.x[i], v.x[v0]), diy = __fsub_rn(v.y[i], v.y[v0]);
    const float djx = __fsub_rn(v.x[j], v.x[v0]), djy = __fsub_rn(v.y[j], v.y[v0]);
    const float d1 = __fsqrt_rn(__fadd_rn(__fmul_rn(dix, dix), __fmul_rn(diy, diy)));
    const float d2 = __fsqrt_rn(__fadd_rn(__fmul_rn(djx, djx), __fmul_rn(djy, djy)));
    const float r2 = __fsub_rn(__fadd_rn(__fmul_rn(d1, d1), __fmul_rn(d2, d2)),
                               __fmul_rn(__fmul_rn(__fmul_rn(2.0f, d1), d2), cs));
    return (r2 > 0.0f) ? __fsqrt_rn(r2) : 0.0f;
}

template <class V>
__device__ __forceinline__ void flapStep(const V& v, const int* items, int from, int to, const FlapData& F) {
    for (int x = from + threadIdx.x; x < to; x += blockDim.x) {
        const int c = items[x];
        const int gi = F.flapA[c], gj = F.flapB[c], gv = F.flapV[c];
        const int i = v.at(gi), j = v.at(gj);
        const float wi = v.w[i], wj = v.w[j];
        const float w = __fadd_rn(wi, wj);
        if (w == 0.0f) continue;
        float dx = __fsub_rn(v.x[i], v.x[j]);
        float dy = __fsub_rn(v.y[i], v.y[j]);
        const float len = __fsqrt_rn(__fadd_rn(__fmul_rn(dx, dx), __fmul_rn(dy, dy)));
        float rest = F.flapRest[c];
        if (F.rampOn && (F.ramp[gi] < 1.0f || F.ramp[gj] < 1.0f || F.ramp[gv] < 1.0f))
            rest = jmin(rest, flapAngleRest(v, gv, gi, gj, F));
        if (len >= rest || len < 1e-12f) continue;
        dx = __fdiv_rn(dx, len); dy = __fdiv_rn(dy, len);
        const float dL = __fdiv_rn(-__fsub_rn(len, rest), __fadd_rn(w, F.alpha));
        const float ex = __fmul_rn(dx, dL), ey = __fmul_rn(dy, dL);
        v.x[i] = __fadd_rn(v.x[i], __fmul_rn(ex, wi)); v.y[i] = __fadd_rn(v.y[i], __fmul_rn(ey, wi));
        v.x[j] = __fsub_rn(v.x[j], __fmul_rn(ex, wj)); v.y[j] = __fsub_rn(v.y[j], __fmul_rn(ey, wj));
    }
}

// ---------------------------------------------------------------- bones

struct BoneData {
    const int* memberStart; const int* members; const float* q0x; const float* q0y; const float* matchWeight;
    float* boneDx; float* boneDy; float cap;
};


// BoneSolver.projectBoneInto for one bone by one thread, the sums in the Kotlin order (cells one by one), reading the memory
// of the card; corrections go to the scratch arrays at the bone's cell offset. Only for bones bigger than BONE_CAP.
template <class V>
__device__ void boneSerial(const V& v, int bone, const BoneData& B) {
    const int m0 = B.memberStart[bone], m1 = B.memberStart[bone + 1];
    const int i0 = v.at(B.members[m0]);
    const float ox = v.x[i0], oy = v.y[i0];
    float cx = 0.0f, cy = 0.0f, wsum = 0.0f;
    for (int k = m0; k < m1; k++) {
        const int i = v.at(B.members[k]);
        const float w = B.matchWeight[B.members[k]];
        cx = __fadd_rn(cx, __fmul_rn(w, __fsub_rn(v.x[i], ox)));
        cy = __fadd_rn(cy, __fmul_rn(w, __fsub_rn(v.y[i], oy)));
        wsum = __fadd_rn(wsum, w);
    }
    if (wsum <= 0.0f) return;
    cx = __fdiv_rn(cx, wsum); cy = __fdiv_rn(cy, wsum);
    float s = 0.0f, t = 0.0f;
    for (int k = m0; k < m1; k++) {
        const int i = v.at(B.members[k]);
        const float w = B.matchWeight[B.members[k]];
        const float ppx = __fsub_rn(__fsub_rn(v.x[i], ox), cx), ppy = __fsub_rn(__fsub_rn(v.y[i], oy), cy);
        s = __fadd_rn(s, __fmul_rn(w, __fadd_rn(__fmul_rn(B.q0x[k], ppx), __fmul_rn(B.q0y[k], ppy))));
        t = __fadd_rn(t, __fmul_rn(w, __fsub_rn(__fmul_rn(B.q0x[k], ppy), __fmul_rn(B.q0y[k], ppx))));
    }
    const float norm = __fsqrt_rn(__fadd_rn(__fmul_rn(s, s), __fmul_rn(t, t)));
    if (norm < 1e-12f) return;
    const float cs = __fdiv_rn(s, norm), sn = __fdiv_rn(t, norm);
    float sdx = 0.0f, sdy = 0.0f;
    for (int k = m0; k < m1; k++) {
        const int i = v.at(B.members[k]);
        const float tx = __fsub_rn(__fadd_rn(__fadd_rn(ox, cx), __fmul_rn(cs, B.q0x[k])), __fmul_rn(sn, B.q0y[k]));
        const float ty = __fadd_rn(__fadd_rn(__fadd_rn(oy, cy), __fmul_rn(sn, B.q0x[k])), __fmul_rn(cs, B.q0y[k]));
        B.boneDx[k] = __fsub_rn(tx, v.x[i]); B.boneDy[k] = __fsub_rn(ty, v.y[i]);
        const float w = B.matchWeight[B.members[k]];
        sdx = __fadd_rn(sdx, __fmul_rn(w, B.boneDx[k])); sdy = __fadd_rn(sdy, __fmul_rn(w, B.boneDy[k]));
    }
    const float mdx = __fdiv_rn(sdx, wsum), mdy = __fdiv_rn(sdy, wsum);
    float maxD2 = 0.0f;
    for (int k = m0; k < m1; k++) {
        if (B.matchWeight[B.members[k]] == 0.0f) continue;
        const float dx = __fsub_rn(B.boneDx[k], mdx), dy = __fsub_rn(B.boneDy[k], mdy);
        const float d2 = __fadd_rn(__fmul_rn(dx, dx), __fmul_rn(dy, dy));
        if (d2 > maxD2) maxD2 = d2;
    }
    float scale = 1.0f;
    if (maxD2 > __fmul_rn(B.cap, B.cap)) scale = __fdiv_rn(B.cap, __fsqrt_rn(maxD2));
    for (int k = m0; k < m1; k++) {
        if (B.matchWeight[B.members[k]] == 0.0f) continue;
        const int i = v.at(B.members[k]);
        v.x[i] = __fadd_rn(v.x[i], __fmul_rn(__fsub_rn(B.boneDx[k], mdx), scale));
        v.y[i] = __fadd_rn(v.y[i], __fmul_rn(__fsub_rn(B.boneDy[k], mdy), scale));
    }
}

// Shared scratch of the bones (declared by the kernel): one bone's cells. 192: the largest bone of the genome library is 181
// cells (worlds of 20 thousand and of a million, 28.11); a bigger one goes to boneSerial (one thread, the same bits - checked
// with the cap at 64, bones of 65-181 cells serial: chain, device, packed worlds bit for bit). Was 512: the scratch of the
// bones is the biggest part of the shared memory of a block, and with 192 a block of the block pass takes 13.3 KB instead
// of 29.8 - 7 blocks on an SM at once instead of 3 (piece 19).
#define BONE_CAP 192
struct BoneScratch {
    int* idx; float* w; float* qx; float* qy; float* x; float* y; float* dx; float* dy;   // BONE_CAP each
    float* vals;      // ox, oy, cx, cy, wsum, cs, sn, mdx, mdy
    float* partial;   // largest shift per warp
    int* skip;
};

// BoneSolver.projectBoneInto for the bones list[from, to) of a bucket: one bone at a time by all threads of the block.
// The sums over the bone's cells (centre, rotation, mean shift) stay sequential in the Kotlin order - thread 0 - but read
// shared memory, which the block fills at once; the parts that are separate per cell (targets, the largest shift, the
// moves) go in parallel. The largest shift is the same in any order: it only compares values, and no NaN ever wins. Cells
// of different bones are different, cells of one bone too, so the moves never collide.
// 27.11: one thread per bone reading the memory of the card cost 0.045 ms per pass of the seams (20k particles, 182 bones)
// - a few big bones in the seams, each a long chain of dependent reads.
template <class V>
__device__ void bonesCoop(const V& v, const int* list, int from, int to, const BoneData& B, const BoneScratch& S) {
    for (int x = from; x < to; x++) {
        const int bone = list[x];
        const int m0 = B.memberStart[bone], m = B.memberStart[bone + 1] - m0;
        if (m > BONE_CAP) {
            if (threadIdx.x == 0) boneSerial(v, bone, B);
            __syncthreads();
            continue;
        }
        for (int k = threadIdx.x; k < m; k += blockDim.x) {
            const int g = B.members[m0 + k];
            const int i = v.at(g);
            S.idx[k] = i; S.w[k] = B.matchWeight[g]; S.qx[k] = B.q0x[m0 + k]; S.qy[k] = B.q0y[m0 + k];
            S.x[k] = v.x[i]; S.y[k] = v.y[i];
        }
        __syncthreads();
        if (threadIdx.x == 0) {
            const float ox = S.x[0], oy = S.y[0];
            float cx = 0.0f, cy = 0.0f, wsum = 0.0f;
            for (int k = 0; k < m; k++) {
                const float w = S.w[k];
                cx = __fadd_rn(cx, __fmul_rn(w, __fsub_rn(S.x[k], ox)));
                cy = __fadd_rn(cy, __fmul_rn(w, __fsub_rn(S.y[k], oy)));
                wsum = __fadd_rn(wsum, w);
            }
            int skip = 1;
            float cs = 0.0f, sn = 0.0f;
            if (!(wsum <= 0.0f)) {   // Kotlin "if (wsum <= 0) return": a NaN sum goes on
                cx = __fdiv_rn(cx, wsum); cy = __fdiv_rn(cy, wsum);
                float s = 0.0f, t = 0.0f;
                for (int k = 0; k < m; k++) {
                    const float w = S.w[k];
                    const float ppx = __fsub_rn(__fsub_rn(S.x[k], ox), cx), ppy = __fsub_rn(__fsub_rn(S.y[k], oy), cy);
                    s = __fadd_rn(s, __fmul_rn(w, __fadd_rn(__fmul_rn(S.qx[k], ppx), __fmul_rn(S.qy[k], ppy))));
                    t = __fadd_rn(t, __fmul_rn(w, __fsub_rn(__fmul_rn(S.qx[k], ppy), __fmul_rn(S.qy[k], ppx))));
                }
                const float norm = __fsqrt_rn(__fadd_rn(__fmul_rn(s, s), __fmul_rn(t, t)));
                if (!(norm < 1e-12f)) { cs = __fdiv_rn(s, norm); sn = __fdiv_rn(t, norm); skip = 0; }
            }
            S.vals[0] = ox; S.vals[1] = oy; S.vals[2] = cx; S.vals[3] = cy; S.vals[4] = wsum; S.vals[5] = cs; S.vals[6] = sn;
            *S.skip = skip;
        }
        __syncthreads();
        if (*S.skip) continue;
        const float ox = S.vals[0], oy = S.vals[1], cx = S.vals[2], cy = S.vals[3], cs = S.vals[5], sn = S.vals[6];
        for (int k = threadIdx.x; k < m; k += blockDim.x) {
            const float tx = __fsub_rn(__fadd_rn(__fadd_rn(ox, cx), __fmul_rn(cs, S.qx[k])), __fmul_rn(sn, S.qy[k]));
            const float ty = __fadd_rn(__fadd_rn(__fadd_rn(oy, cy), __fmul_rn(sn, S.qx[k])), __fmul_rn(cs, S.qy[k]));
            S.dx[k] = __fsub_rn(tx, S.x[k]); S.dy[k] = __fsub_rn(ty, S.y[k]);
        }
        __syncthreads();
        if (threadIdx.x == 0) {
            float sdx = 0.0f, sdy = 0.0f;
            for (int k = 0; k < m; k++) {
                const float w = S.w[k];
                sdx = __fadd_rn(sdx, __fmul_rn(w, S.dx[k])); sdy = __fadd_rn(sdy, __fmul_rn(w, S.dy[k]));
            }
            S.vals[7] = __fdiv_rn(sdx, S.vals[4]); S.vals[8] = __fdiv_rn(sdy, S.vals[4]);
        }
        __syncthreads();
        const float mdx = S.vals[7], mdy = S.vals[8];
        float mx = 0.0f;
        for (int k = threadIdx.x; k < m; k += blockDim.x) {
            if (S.w[k] == 0.0f) continue;
            const float dx = __fsub_rn(S.dx[k], mdx), dy = __fsub_rn(S.dy[k], mdy);
            const float d2 = __fadd_rn(__fmul_rn(dx, dx), __fmul_rn(dy, dy));
            if (d2 > mx) mx = d2;
        }
        for (int off = 16; off > 0; off >>= 1) { const float o = __shfl_down_sync(0xffffffffu, mx, off); if (o > mx) mx = o; }
        if ((threadIdx.x & 31) == 0) S.partial[threadIdx.x >> 5] = mx;
        __syncthreads();
        float maxD2 = 0.0f;
        for (int wp = 0; wp < (int)(blockDim.x >> 5); wp++) { const float o = S.partial[wp]; if (o > maxD2) maxD2 = o; }
        float scale = 1.0f;
        if (maxD2 > __fmul_rn(B.cap, B.cap)) scale = __fdiv_rn(B.cap, __fsqrt_rn(maxD2));
        for (int k = threadIdx.x; k < m; k += blockDim.x) {
            if (S.w[k] == 0.0f) continue;
            const int i = S.idx[k];
            v.x[i] = __fadd_rn(v.x[i], __fmul_rn(__fsub_rn(S.dx[k], mdx), scale));
            v.y[i] = __fadd_rn(v.y[i], __fmul_rn(__fsub_rn(S.dy[k], mdy), scale));
        }
        __syncthreads();
    }
}


// ---------------------------------------------------------------- length limits

struct LimitData {
    const int* conA; const int* conB; const float* conRest; const int* conMuscle; const unsigned char* conDead;
    const float* conCellScale; const float* muscleScaleOf; const float* conFiberC2; const float* conGrowTarget;
    const unsigned char* conBoundary; const unsigned char* conTendon; const float* contactRadius; const int* boneOf;
    int cellScalesOn; int fibersOn; int fiberSize; int growSize; int tearingOn; int membranePassTear; int bonesRigid;
    float fiberK; float crushRatio; float nearHi2; float nearLo2; float tear; float tendonTear; float membraneTear;
    float sealMinR2; float linkStep; LawConst law;
    // Variant B of the events in the middle of a tick (the author's decision of 29.11, docs/CUDA_PORT.md): a tear or a crush in a
    // limit pass is done on the card at once - all links of the edge and its triangles die (conDead, triangles by id, the
    // "gone" of the plasticity), the pass goes on, and the event goes to the list [events]; the rest of the event (the
    // contour, the limits of the neighbour links, the split of the organism, the rings of the muscles) Kotlin does at the end
    // of the substep. eventsOn = 0 - the old way: the bucket stops at the event (ERR_EVENT), the tick goes to Kotlin.
    int eventsOn; int eventCap; int* events; int* eventCount;
    const int* conEdge; const int* conOfEdge; const int* conNext; const int* edgeTriStart; const int* edgeTris;
    unsigned char* conDeadW; unsigned char* triAliveW; unsigned char* plasticGone;
};


#define LIM_NEAR 1      // near the threshold: goes to the list of the late pass (ConstraintBlocks.nearItems)
#define LIM_VIOL 2      // crushed or over the limit with a movable end: solveLinkLimitViolation would be called
#define LIM_CRUSHED 4

// Marks of a limit item that do not change during a pass.
#define LB_GROWING 1    // isGrowingLink: no limit at all
#define LB_TENDON 2
#define LB_BOUNDARY 4
#define LB_BONE_I 8     // ends in a bone (bonesRigid): applyLinkLimitCorrection leaves the bone end in place
#define LB_BONE_J 16

// MuscleFiber.linkAlongFiber.
__device__ __forceinline__ bool linkAlongFiber(int c, float scale, const LimitData& D) {
    return D.fibersOn && scale < 1.0f && c < D.fiberSize && D.conFiberC2[c] < 1.0f;
}

// What a limit item needs besides the positions: its ends (view indices) and thresholds, as solveBlockLimits /
// solveLimitItemSerial compute them (hi2 = max^2, lo2 = crush length^2), and for solveLinkLimitViolation the limit length
// (max), the rest length of the limit (restL, limitRest) and the marks LB_*. None of it changes during a pass, so a pass
// reads it once per item (step A) and the sequential part works from shared memory.
struct LimitItem { int vi; int vj; float hi2; float lo2; float max; float restL; unsigned char bits; };

template <class V>
__device__ __forceinline__ LimitItem limitItem(const V& v, int c, const LimitData& D, int* err) {
    LimitItem it;
    const int gi = D.conA[c], gj = D.conB[c];
    it.vi = v.at(gi); it.vj = v.at(gj);
    const int mus = D.conMuscle[c];
    const float base = (mus < 0) ? 1.0f : D.muscleScaleOf[mus];
    const float scale = D.cellScalesOn ? __fmul_rn(base, D.conCellScale[c]) : base;
    const float rest = D.conRest[c];
    const bool along = linkAlongFiber(c, scale, D);
    const float factor = along ? fiberLinkFactor(scale, D.conFiberC2[c], D.fiberK, err) : 0.0f;
    // limitShrink: min(1, fiber factor) along the fiber, else min(1, scale); limitRest: rest * max(1, fiber factor).
    const float restScale = __fmul_rn(rest, along ? jmin(1.0f, factor) : jmin(1.0f, scale));
    const float crushLim = __fmul_rn(D.crushRatio, restScale);
    it.restL = along ? __fmul_rn(rest, jmax(1.0f, factor)) : rest;
    it.max = linkMaxLength(it.restL, scale, D.law);
    it.hi2 = __fmul_rn(it.max, it.max); it.lo2 = __fmul_rn(crushLim, crushLim);
    unsigned char b = 0;
    if (c < D.growSize && D.conGrowTarget[c] > 0.0f) b |= LB_GROWING;
    if (D.conTendon[c]) b |= LB_TENDON;
    if (D.conBoundary[c]) b |= LB_BOUNDARY;
    if (D.bonesRigid) { if (D.boneOf[gi] >= 0) b |= LB_BONE_I; if (D.boneOf[gj] >= 0) b |= LB_BONE_J; }
    it.bits = b;
    return it;
}

// The check of an item from the current positions (solveBlockLimits: near list with [wantNear]; solveLimitItemSerial):
// LIM_* flags and the squared length. Writes nothing.
template <class V>
__device__ __forceinline__ int limitCheck(const V& v, int vi, int vj, float hi2, float lo2, const LimitData& D,
                                          bool wantNear, float* len2Out) {
    const float dx = __fsub_rn(v.x[vi], v.x[vj]);
    const float dy = __fsub_rn(v.y[vi], v.y[vj]);
    const float len2 = __fadd_rn(__fmul_rn(dx, dx), __fmul_rn(dy, dy));
    *len2Out = len2;
    int flags = 0;
    if (wantNear && (len2 > __fmul_rn(hi2, D.nearHi2) || (D.tearingOn && len2 < __fmul_rn(lo2, D.nearLo2)))) flags |= LIM_NEAR;
    const bool crushed = D.tearingOn && len2 < lo2;
    const bool over = len2 > hi2;
    if (!crushed && !over) return flags;
    if (__fadd_rn(v.w[vi], v.w[vj]) == 0.0f) return flags;
    return flags | LIM_VIOL | (crushed ? LIM_CRUSHED : 0);
}

#define VIOL_NOTHING 0
#define VIOL_CORRECTED 1
// The kinds of an event of a limit item (variant B: limitJudge returns VIOL_EVENT_BASE + kind; the host gets the kind with
// the link, DeviceTick.applyDeviceTears). As in solveLinkLimitViolation: which branch, whether the edge dies, whether the
// limit correction still applies.
#define VIOL_EVENT_BASE 16
#define EV_PULL 1       // over-stretched past the tear strain, tearing on: markLinkTorn, killEdgeNow; then the correction
#define EV_MARK 2       // the same with tearing off: markLinkTorn only; then the correction
#define EV_CRUSH 3      // crushed: killEdgeNow, crushedCell of both ends; no correction
#define EV_GAP 4        // the gap of a membrane link became passable: killEdgeNow; no correction
#define EV_MEMBRANE 5   // a membrane link past its tear strain: killEdgeNow; then the correction
// Events of the contacts (variant B, tick.cuh ct_events): the card does nothing at once, Kotlin does them at the end of the
// substep (DeviceTick.applyDeviceKills, applyDevicePierce).
#define EV_KILL 6       // a cell to die from a contact (the code holds the cell, not a link)
#define EV_PIERCE 7     // the pierce list of the card got new edges this substep (code 7: the host reads the list)
#define ERR_EVENT_ROOM 4096 // more events in a substep than the room of the list: the tick goes to Kotlin

// ConstraintSolver.solveLinkLimitViolation without doing anything: what the item does - nothing (growing, too short), the
// correction (VIOL_CORRECTED) or an event (VIOL_EVENT_BASE + EV_*). Same conditions and order as solveLinkLimitViolation
// and limitViolationIsEvent. The debug statistics (dbgMaxOverStrain, tear counters) are not kept.
template <class V>
__device__ __forceinline__ int limitJudge(const V& v, int vi, int vj, float len2, bool crushed, float max, float restL,
                                          unsigned char bits, const LimitData& D) {
    if (bits & LB_GROWING) return VIOL_NOTHING;
    const float len = __fsqrt_rn(len2);
    if (crushed) return VIOL_EVENT_BASE + EV_CRUSH;
    if (D.tearingOn && D.membranePassTear && (bits & LB_BOUNDARY) &&
        len > __fadd_rn(__fadd_rn(D.contactRadius[v.g(vi)], D.contactRadius[v.g(vj)]), D.sealMinR2)) return VIOL_EVENT_BASE + EV_GAP;
    if (len < 1e-12f) return VIOL_NOTHING;
    const float tear = (bits & LB_TENDON) ? D.tendonTear : D.tear;
    if (__fsub_rn(len, __fmul_rn(D.law.linkMaxStretch, restL)) > __fmul_rn(tear, restL))
        return VIOL_EVENT_BASE + (D.tearingOn ? EV_PULL : EV_MARK);
    // "!conDead[c]" of the Kotlin condition holds here: a dead item is never judged (a pull tear has returned above).
    if (D.tearingOn && D.membraneTear >= 0.0f && (bits & LB_BOUNDARY) &&
        __fsub_rn(len, max) > __fmul_rn(D.membraneTear, restL)) return VIOL_EVENT_BASE + EV_MEMBRANE;
    return VIOL_CORRECTED;
}

// Variant B: the event of link [c] done at once (the part of killEdgeNow the rest of the substep sees): all links of its
// edge dead and "gone" for the plasticity, the triangles of the edge dead (BakedTopology.kill); the event into the list. A
// "torn" mark (EV_MARK) kills nothing. The list is unordered (atomics): the host sorts it by link before Kotlin does the rest.
__device__ __forceinline__ void edgeEvent(int c, int kind, const LimitData& D, int* err) {
    const int slot = atomicAdd(D.eventCount, 1);
    if (slot < D.eventCap) D.events[slot] = (c << 3) | kind; else atomicOr(err, ERR_EVENT_ROOM);
    if (kind == EV_MARK) return;
    const int e = D.conEdge[c];
    for (int l = D.conOfEdge[e]; l >= 0; l = D.conNext[l]) { D.conDeadW[l] = 1; if (D.plasticGone) D.plasticGone[l] = 1; }
    for (int k = D.edgeTriStart[e]; k < D.edgeTriStart[e + 1]; k++) D.triAliveW[D.edgeTris[k]] = 0;
}

// ConstraintSolver.applyLinkLimitCorrection for a limit item.
template <class V>
__device__ __forceinline__ void limitCorrect(const V& v, int vi, int vj, float len2, float max, unsigned char bits,
                                             const LimitData& D) {
    const float len = __fsqrt_rn(len2);
    float wi = v.w[vi], wj = v.w[vj];
    if (D.bonesRigid) {
        const bool boneI = (bits & LB_BONE_I) != 0, boneJ = (bits & LB_BONE_J) != 0;
        if (boneI && !boneJ && wj > 0.0f) wi = 0.0f; else if (boneJ && !boneI && wi > 0.0f) wj = 0.0f;
    }
    const float w = __fadd_rn(wi, wj);
    const float dx = __fdiv_rn(__fsub_rn(v.x[vi], v.x[vj]), len), dy = __fdiv_rn(__fsub_rn(v.y[vi], v.y[vj]), len);
    float dL = __fdiv_rn(-__fsub_rn(len, max), w);
    const float capL = __fdiv_rn(D.linkStep, w);
    if (dL < -capL) dL = -capL;
    v.x[vi] = __fadd_rn(v.x[vi], __fmul_rn(__fmul_rn(dx, dL), wi)); v.y[vi] = __fadd_rn(v.y[vi], __fmul_rn(__fmul_rn(dy, dL), wi));
    v.x[vj] = __fsub_rn(v.x[vj], __fmul_rn(__fmul_rn(dx, dL), wj)); v.y[vj] = __fsub_rn(v.y[vj], __fmul_rn(__fmul_rn(dy, dL), wj));
}

// Shared scratch of a limit pass (declared by the kernel): one entry per thread of the block (blockDim.x <= MAX_THREADS).
#define MAX_THREADS 256
struct LimitScratch {
    unsigned char* flags; unsigned char* bits;   // per item of the chunk: LIM_* and LB_*
    int* vi; int* vj;                            // view indices of its ends (-1: skipped)
    float* hi2; float* lo2; float* max; float* restL;
    int* first; int* stop; int* nearBase;        // first violation of the chunk, stop mark, near items written so far
};

// A limit pass over items[0, count) of one bucket in list order (solveBlockLimits, solveBlockNearLimits, the bucket part of
// solveLinkMaxLength), bit for bit like the sequential pass. The list goes in chunks of blockDim.x items:
//  A. every thread reads one item of the chunk (LimitItem into shared memory) and checks it from the current positions;
//  B. thread 0 goes on in list order from the first violation of the chunk: an item is checked again only if it was
//     violated or an earlier item of this chunk moved one of its particles (dirty) - every other item sees the same
//     positions as in A, so its result stands. Earlier chunks are finished before A of this one, so A already sees their
//     corrections;
//  C. with [collectNear], warp 0 appends the chunk's items near the threshold in list order (ConstraintBlocks.nearItems).
// Why B works from shared memory only (27.11, 20k particles, early pass of the blocks): the first version read the item
// data from the memory of the card in B - 6 to 8 dependent reads per checked item. A pass took 14 thousand cycles on
// average, but in the worst block 808 thousand (0.32 ms): a stretched contour, where each correction pulls the next link
// over the limit, so B checks a long chain of items one by one, and the launch waits for that block.
// [dirty] is indexed like the view (v.at), all zero on entry and on exit. Returns false if a topology event stopped the
// pass at an item (its index goes to *eventAt): the bucket must stop there. Variant B (D.eventsOn): an event is done at
// once (edgeEvent) and the pass goes on - a link of the same edge later in the chunk is dead and skipped, a later chunk
// does not take it (conDead in A); the pass never stops.
template <class V>
__device__ bool limitPass(const V& v, const int* items, int count, bool collectNear, int* nearOut, int* nearCountOut,
                          unsigned char* dirty, const LimitData& D, int* capHits, int* eventAt, const LimitScratch& S,
                          int* err) {
    if (threadIdx.x == 0) { *S.stop = 0; *S.nearBase = 0; }
    for (int c0 = 0; c0 < count; c0 += blockDim.x) {
        const int n = min((int)blockDim.x, count - c0);
        __syncthreads();
        if (threadIdx.x == 0) *S.first = n;
        __syncthreads();
        if (threadIdx.x < n) {
            const int t = threadIdx.x;
            const int c = items[c0 + t];
            int f = 0;
            if (c >= 0 && !D.conDead[c]) {
                const LimitItem it = limitItem(v, c, D, err);
                S.vi[t] = it.vi; S.vj[t] = it.vj; S.hi2[t] = it.hi2; S.lo2[t] = it.lo2; S.max[t] = it.max;
                S.restL[t] = it.restL; S.bits[t] = it.bits;
                float len2;
                f = limitCheck(v, it.vi, it.vj, it.hi2, it.lo2, D, collectNear, &len2);
            } else S.vi[t] = -1;
            S.flags[t] = (unsigned char)f;
            if (f & LIM_VIOL) atomicMin(S.first, t);
        }
        __syncthreads();
        if (threadIdx.x == 0 && *S.first < n) {
            const int from = *S.first;
            int hits = 0, last = n - 1;
            for (int t = from; t < n; t++) {
                const int vi = S.vi[t];
                if (vi < 0) continue;
                const int vj = S.vj[t];
                if (!(S.flags[t] & LIM_VIOL) && !dirty[vi] && !dirty[vj]) continue;
                if (D.eventsOn && D.conDeadW[items[c0 + t]]) continue; // its edge died earlier in this chunk (variant B)
                float len2;
                const int f = limitCheck(v, vi, vj, S.hi2[t], S.lo2[t], D, collectNear, &len2);
                S.flags[t] = (unsigned char)f;
                if (!(f & LIM_VIOL)) continue;
                const int r = limitJudge(v, vi, vj, len2, (f & LIM_CRUSHED) != 0, S.max[t], S.restL[t], S.bits[t], D);
                if (r >= VIOL_EVENT_BASE) {
                    if (!D.eventsOn) { *S.stop = 1; *eventAt = c0 + t; atomicOr(err, ERR_EVENT); last = t; break; }
                    const int kind = r - VIOL_EVENT_BASE;
                    edgeEvent(items[c0 + t], kind, D, err);
                    // A crush and a passable gap return before the correction (solveLinkLimitViolation), the rest come to it.
                    if (kind == EV_CRUSH || kind == EV_GAP) continue;
                }
                if (r != VIOL_NOTHING) {
                    limitCorrect(v, vi, vj, len2, S.max[t], S.bits[t], D);
                    dirty[vi] = 1; dirty[vj] = 1; hits++;
                }
            }
            for (int t = from; t <= last; t++) if (S.vi[t] >= 0) { dirty[S.vi[t]] = 0; dirty[S.vj[t]] = 0; }
            if (hits > 0) atomicAdd(capHits, hits);
        }
        __syncthreads();
        if (*S.stop) return false;
        if (collectNear) {
            if (threadIdx.x < 32) {
                int base = *S.nearBase;
                for (int t0 = 0; t0 < n; t0 += 32) {
                    const int t = t0 + threadIdx.x;
                    const bool nr = t < n && (S.flags[t] & LIM_NEAR);
                    const unsigned mask = __ballot_sync(0xffffffffu, nr);
                    if (nr) nearOut[base + __popc(mask & ((1u << threadIdx.x) - 1u))] = items[c0 + t];
                    base += __popc(mask);
                }
                __syncwarp();
                if (threadIdx.x == 0) *S.nearBase = base;
            }
        }
    }
    __syncthreads();
    if (collectNear && threadIdx.x == 0) *nearCountOut = *S.nearBase;
    return true;
}

// ---------------------------------------------------------------- integration

struct IntegrateData {
    const float* px; const float* py; float* prevX; float* prevY; const float* vx; float* vy; const float* invMass;
    const float* radius; unsigned char* inContact; const int* boneOf; unsigned char* blocked; unsigned char* boneHit;
    int boundsOn; int bonesRigid; int cancelSpinOn;
    float h; float gravity; float groundY; float groundFriction; float minX; float maxX; float minY; float maxY;
};

// MediumSolver.integrateRange for particle g: writes prevX, prevY, vy and inContact, returns the new position. A bone
// particle past the world frame marks its bone (BoneWallHits: the bone is moved whole later); a soft particle is clamped
// and, with the momentum accounting on, marked as held by the frame (TickMomentum.block).
__device__ __forceinline__ void integrateParticle(int g, const IntegrateData& I, float* outX, float* outY) {
    const float x = I.px[g], y = I.py[g];
    if (I.invMass[g] == 0.0f) {
        I.prevX[g] = x; I.prevY[g] = y; I.inContact[g] = 0; *outX = x; *outY = y;
        return;
    }
    const float nvy = __fadd_rn(I.vy[g], __fmul_rn(I.gravity, I.h));
    float nx = __fadd_rn(x, __fmul_rn(I.vx[g], I.h));
    float ny = __fadd_rn(y, __fmul_rn(nvy, I.h));
    bool ground = false;
    if (ny < I.groundY) {
        nx = __fadd_rn(nx, __fmul_rn(__fsub_rn(x, nx), I.groundFriction));
        ny = I.groundY;
        ground = true;
    }
    if (I.boundsOn) {
        const float r = I.radius[g];
        if (nx < __fadd_rn(I.minX, r) || nx > __fsub_rn(I.maxX, r) || ny < __fadd_rn(I.minY, r) || ny > __fsub_rn(I.maxY, r)) {
            const int bone = I.bonesRigid ? I.boneOf[g] : -1;
            if (bone >= 0) I.boneHit[bone] = 1;
            else {
                if (nx < __fadd_rn(I.minX, r)) nx = __fadd_rn(I.minX, r); else if (nx > __fsub_rn(I.maxX, r)) nx = __fsub_rn(I.maxX, r);
                if (ny < __fadd_rn(I.minY, r)) ny = __fadd_rn(I.minY, r); else if (ny > __fsub_rn(I.maxY, r)) ny = __fsub_rn(I.maxY, r);
                if (I.cancelSpinOn) I.blocked[g] = 1;
            }
        }
    }
    I.prevX[g] = x; I.prevY[g] = y; I.vy[g] = nvy; I.inContact[g] = ground ? 1 : 0;
    *outX = nx; *outY = ny;
}
