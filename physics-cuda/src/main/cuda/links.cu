// Block link pass on CUDA (stage 1, see docs/CUDA_PORT.md). ASCII only: nvcc on Windows reads sources in the system codepage.
//
// Twin of the Kotlin solver: BlockedIteration.kt solveBlockLinks / solveBlockLinksCells and the kernels
// solveDistanceConstraint* in ConstraintSolver.kt; the law is in law.cuh, the link step in block.cuh (the same code runs
// inside the whole substep, substep.cu). Build flags (physics-cuda/build.gradle): -fmad=false (no fused multiply-add: the
// PTX gets .rn on every mul/add and the driver does not fuse those either), IEEE division and square root, denormals kept.
//
// One CUDA block per solver block (a contiguous range of at most 512 particles): positions live in shared memory for the
// whole pass. Links of the solver block are split into steps (LinkPassExport.kt): dependency levels of the solver's order,
// with the color order of 27.11 these are the colors. Links of one step share no particle and are solved by all threads at
// once; steps go up (backwards: down) with a barrier between them. Every pair of links with a common particle keeps its
// order, so sequential Gauss-Seidel gives the same bits (LinkPassExportTest checks this order on the CPU).
#include "block.cuh"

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
    LinkData L;
    L.conA = conA; L.conB = conB; L.conRest = conRest; L.conMuscle = conMuscle; L.conDead = conDead;
    L.conBoundary = conBoundary; L.conCellScale = conCellScale; L.conSoftness = conSoftness; L.conFiberC2 = conFiberC2;
    L.muscleScaleOf = muscleScaleOf; L.fiberSize = fiberSize; L.kind = kind; L.alpha = alpha; L.fiberK = fiberK; L.law = law;
    const SharedView v = {sx, sy, sw, first};
    linkSteps(v, blockGroup, blockGroup + 1, groupStart, linkOf, b, backwards != 0, L, err);
    for (int q = threadIdx.x; q < count; q += blockDim.x) {
        px[first + q] = sx[q]; py[first + q] = sy[q];
    }
}
