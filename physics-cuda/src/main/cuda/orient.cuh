// Orientation of the contour on CUDA (stage 2, piece 5a, docs/CUDA_PORT.md). ASCII only.
//
// Twins of BoundaryOrientation.kt (orientEdge, projectBoundaryOrientation): after the contacts of a substep an inverted
// triangle at a contour edge (the edge and its inner vertex) is turned back along the area gradient. Every operation is an
// _rn intrinsic in the Kotlin order. The views are those of block.cuh: a solver block in shared memory (the three vertices
// of an edge of a block bucket are in that block - ConstraintBlocks.blockOf), a seam bucket on global memory.
#pragma once
#include "law.cuh"

struct OrientData {
    const int* a; const int* b; const int* opp; const signed char* orientation; const int* boneOf;
    int bonesOn; int* hits;
};

// projectBoundaryOrientation for the view indices i, j, c (particles ga, gb, gc) of a triangle with signed area [area].
template <class V>
__device__ __forceinline__ void projectOrientation(const V& v, int a, int b, int c, int ga, int gb, int gc, float area,
                                                   const OrientData& D) {
    const float gax = __fsub_rn(v.y[b], v.y[c]), gay = __fsub_rn(v.x[c], v.x[b]);
    const float gbx = __fsub_rn(v.y[c], v.y[a]), gby = __fsub_rn(v.x[a], v.x[c]);
    const float gcx = __fsub_rn(v.y[a], v.y[b]), gcy = __fsub_rn(v.x[b], v.x[a]);
    float wa = v.w[a], wb = v.w[b], wc = v.w[c];
    // A bone cell is not moved while the triangle has a movable soft cell (see the Kotlin comment).
    if (D.bonesOn) {
        const bool ba = D.boneOf[ga] >= 0, bb = D.boneOf[gb] >= 0, bc = D.boneOf[gc] >= 0;
        if ((ba || bb || bc) && ((!ba && wa > 0.0f) || (!bb && wb > 0.0f) || (!bc && wc > 0.0f))) {
            if (ba) wa = 0.0f;
            if (bb) wb = 0.0f;
            if (bc) wc = 0.0f;
        }
    }
    const float den = __fadd_rn(__fadd_rn(__fmul_rn(wa, __fadd_rn(__fmul_rn(gax, gax), __fmul_rn(gay, gay))),
                                          __fmul_rn(wb, __fadd_rn(__fmul_rn(gbx, gbx), __fmul_rn(gby, gby)))),
                                __fmul_rn(wc, __fadd_rn(__fmul_rn(gcx, gcx), __fmul_rn(gcy, gcy))));
    if (den < 1e-18f) return;
    // The area along the weighted gradient is quadratic in lambda: the nearest root, without subtracting close numbers.
    const float q = __fmul_rn(__fadd_rn(__fadd_rn(__fmul_rn(wa, wb), __fmul_rn(wb, wc)), __fmul_rn(wc, wa)), area);
    float disc = __fsub_rn(__fmul_rn(den, den), __fmul_rn(__fmul_rn(4.0f, q), area));
    if (disc < 0.0f) disc = 0.0f; // coerceAtLeast: a NaN stays
    const float lambda = __fdiv_rn(__fmul_rn(-2.0f, area), __fadd_rn(den, __fsqrt_rn(disc)));
    v.x[a] = __fadd_rn(v.x[a], __fmul_rn(__fmul_rn(wa, lambda), gax));
    v.y[a] = __fadd_rn(v.y[a], __fmul_rn(__fmul_rn(wa, lambda), gay));
    v.x[b] = __fadd_rn(v.x[b], __fmul_rn(__fmul_rn(wb, lambda), gbx));
    v.y[b] = __fadd_rn(v.y[b], __fmul_rn(__fmul_rn(wb, lambda), gby));
    v.x[c] = __fadd_rn(v.x[c], __fmul_rn(__fmul_rn(wc, lambda), gcx));
    v.y[c] = __fadd_rn(v.y[c], __fmul_rn(__fmul_rn(wc, lambda), gcy));
}

// orientEdge for the edges items[from, to) of one step: they share no particle. [hits] counts the turned triangles.
template <class V>
__device__ __forceinline__ void orientStep(const V& v, const int* items, int from, int to, const OrientData& D) {
    for (int x = from + threadIdx.x; x < to; x += blockDim.x) {
        const int k = items[x];
        const int gc = D.opp[k];
        if (gc < 0) continue;
        const int ga = D.a[k], gb = D.b[k];
        const int i = v.at(ga), j = v.at(gb), c = v.at(gc);
        const float area = __fsub_rn(__fmul_rn(__fsub_rn(v.x[j], v.x[i]), __fsub_rn(v.y[c], v.y[i])),
                                     __fmul_rn(__fsub_rn(v.y[j], v.y[i]), __fsub_rn(v.x[c], v.x[i])));
        if (__fmul_rn(area, (float)D.orientation[k]) >= 0.0f) continue;
        projectOrientation(v, i, j, c, ga, gb, gc, area, D);
        atomicAdd(D.hits, 1);
    }
}
