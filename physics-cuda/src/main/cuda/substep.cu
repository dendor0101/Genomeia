// The block iteration of a substep on CUDA (stage 2, CUDA_PORT.md): BlockedIteration.solveBlockedIteration with
// integration, then the global length limit (solveLinkMaxLength). ASCII only.
//
// The world lives on the card; its arrays and constants are described by one structure in constant memory (DeviceWorld,
// written by CudaSubstep.kt after every upload). The stages are those of block.cuh, so the same code runs here, in
// links.cu and in the per-stage checks.
//
// Order of one block iteration, as in Kotlin:
//   block_pass  - every awake solver block: integrate its particles, then links (sweep direction), flaps, early limits
//                 (collecting the near list), areas and bends (slow substeps), bones, late limits over the near list;
//   seam_pass   - every seam bucket (constraints between blocks of a body), the same stages without integration;
//   limits      - the global limit pass: blocks, then seams.
// Blocks share no particle, seams of different bodies neither, so each launch covers its buckets in any order.
//
// Velocities (piece 2, without contacts and the mouse pull): velocity_begin (velocityPassBefore with grip and gravity, or
// velocityPassFast), viscosity_pass on the last substep (blocks, then seams), velocity_end (velocityPassAfter).
//
// Medium drag once a tick (piece 2b): the positions of the tick start (drag_particle), and on the last substep after the
// viscosity - drag_pairs (the jitter aside, the sleep drift, the momentum sums of the organisms by chunks), drag_flow (per
// organism: the sums to float in chunk order, flowStep), drag_edges_blocks (the payment, the contour edges of blocks),
// drag_edges_seams, the jitter back (drag_particle).
//
// Momentum accounting of the tick (piece 3): momentum_first and momentum_begin at the start of the tick (groups, targets);
// at the end of the last substep momentum_pairs and momentum_groups twice (momentum sums and centre, inertia sums and
// spin), momentum_apply (the correction and the speed cap).
#include "block.cuh"
#include "velocity.cuh"
#include "drag.cuh"
#include "momentum.cuh"
#include "orient.cuh"

// Field order is the layout the host writes (CudaSubstep.writeWorld): all pointers first (8 bytes each), then ints,
// then floats (4 bytes each). Keep both in the same order; world_probe checks the ends of each group.
struct DeviceWorld {
    // particles
    float* px; float* py; float* prevX; float* prevY; float* vx; float* vy;
    const float* invMass; const float* radius; unsigned char* inContact; const int* boneOf; const float* contactRadius;
    unsigned char* blocked; unsigned char* boneHit; unsigned char* dirty;
    // buckets
    const int* firstParticle; const unsigned char* active;
    // links (rest length, cell scale, softness, fiber, muscle scale and growth target change with the tick input, piece 4)
    const int* conA; const int* conB; float* conRest; const int* conMuscle; const unsigned char* conDead;
    const unsigned char* conBoundary; float* conCellScale; float* conSoftness; float* conFiberC2;
    float* muscleScaleOf; float* conGrowTarget; const unsigned char* conTendon;
    const int* linkGroup; const int* linkGroupStart; const int* linkItems;
    // triangle areas (rest area, cell scale, softness and fiber - the same)
    const int* triA; const int* triB; const int* triC; float* triRest2; const int* triMuscle;
    float* triCellScale; float* triSoftness; const unsigned char* triAliveById; const int* triId;
    unsigned char* triFiberById;
    const int* areaGroup; const int* areaGroupStart; const int* areaItems;
    // bends
    const int* bendA; const int* bendB; const float* bendRest;
    const int* bendGroup; const int* bendGroupStart; const int* bendItems;
    // flaps
    const int* flapA; const int* flapB; const int* flapV; const float* flapRest; const float* contactRamp;
    const float* bodyX; const float* bodyY;
    const int* flapGroup; const int* flapGroupStart; const int* flapItems;
    // bones
    const int* boneStart; const int* boneList; const int* memberStart; const int* members;
    const float* boneQx; const float* boneQy; const float* matchWeight; float* boneDx; float* boneDy;
    // length limits: the list of each bucket (BlockIndex.dense order) at limStart[b]; its near list at the same offset
    const int* limStart; const int* limItems; int* nearItems; int* nearCount;
    // results
    int* err; int* eventAt; int* capHits;
    // velocities and medium (piece 2): awake particles, drag scale, grip, the momentum accounting of the tick, statistics
    const unsigned char* awake; const float* dragScale;
    const float* cellGrip; const float* cellHomeCompliance; const float* cellHomeX; const float* cellHomeY;
    float* beforeX; float* beforeY; double* targetX; double* targetY; double* targetL;
    int* speedCapHits; int* peakSpeed2;
    const int* viscGroup; const int* viscGroupStart; const int* viscItems;
    // medium drag once a tick (piece 2b): per particle, per organism, pairs "chunk x organism", contour edges by buckets
    const int* organismOf; float* jitterX; float* jitterY; float* anchorX; float* anchorY;
    const float* organismMass; float* flowVX; float* flowVY; float* comAccX; float* comAccY; const unsigned char* calmZero;
    float* orgDrift2;
    const int* pairOrg; const int* pairFrom; const int* pairTo; const int* orgPairStart;
    double* pairSumX; double* pairSumY; unsigned char* pairHas; float* pairDrift;
    const int* edgeGroup; const int* edgeGroupStart; const int* edgeItems; const int* boundA; const int* boundB;
    // momentum accounting of the tick (piece 3): groups (root per particle, first particle per organism), the group sums
    // by root particle as in TickMomentum, the partial sums of the pairs (6 momentum sums each, then inertia)
    const unsigned char* outside; int* parent; int* orgFirst;
    double* tmMass; double* tmCx; double* tmCy; double* tmDx; double* tmDy; double* tmDl; double* tmInertia;
    const double* minArm2; double* pairMom; double* pairInertia; unsigned char* pairBlocked;
    // orientation of the contour (piece 5a): edges with their inner vertex by buckets, in steps; turned triangles counted
    const int* orientGroup; const int* orientGroupStart; const int* orientItems; const int* boundOpp;
    const signed char* orientation; int* orientHits;
    // ---- ints
    int n; int blockCount; int seam; int bucketCount;
    int linkKind; int fiberSize; int growSize; int fiberByIdSize; int areaFlags;
    int cellScalesOn; int fibersOn; int areasOn; int bendOn; int rampOn; int bonesRigid;
    int tearingOn; int membranePassTear; int boundsOn; int cancelSpinOn; int maxlenEarly;
    int gripOn; int clampOn; int mediumOn; int gravityOn;
    int organismCount; int pairCount; int dragOn; int flowOn; int calmOn;
    int orientBones;
    // ---- floats
    float h; float linkAlpha; float fiberK; float areaAlpha; float areaAlphaInverted; float areaMaxStep; float areaPullCap;
    float bendAlpha; float flapAlpha; float boneCap;
    float muscleMaxPull; float linkMaxStretch; float relaxedDelta;
    float crushRatio; float nearHi2; float nearLo2; float tear; float tendonTear; float membraneTear; float sealMinR2;
    float linkStep; float gravity; float groundY; float groundFriction; float minX; float maxX; float minY; float maxY;
    float invH; float maxV; float maxV2; float gravityDv; float keep; float dragHTick; float viscK; float groundRestitution;
    float invDt; float hTick; float kf; float kd; float flowMass; float normalDrag; float normalDragQ; float tangentDrag;
};

__constant__ DeviceWorld W;

// The tick input (piece 4, SubstepExport.TickInputExport): what the muscle step and the growth of the tick - on the CPU,
// once a tick, before the solver - leave to the substeps. Written by CudaSubstep.tickInput with every tick input, the same
// way as DeviceWorld: pointers, then ints, then floats; the counts of the four lists go to zero after the last substep, as
// Kotlin empties its lists.
struct TickInput {
    const int* scaleLink; const float* scaleLinkFrom; const float* scaleLinkTo; const float* scaleLinkC2;
    const float* scaleLinkSoft;
    const int* scaleTri; const float* scaleTriFrom; const float* scaleTriTo; const int* scaleTriId;
    const unsigned char* scaleTriFiber; const float* scaleTriSoft;
    const int* growLink; const float* growLinkFrom; const float* growLinkTo; const float* growLinkTarget;
    const int* growTri; const float* growTriFrom; const float* growTriTo;
    const float* activationPrev; const float* activation;
    // ---- ints
    int scaleLinkN; int scaleTriN; int growLinkN; int growTriN; int muscleN; int fibersOn; int softnessOn;
    // ---- floats
    float contraction;
};

__constant__ TickInput T;

__device__ __forceinline__ LawConst law() {
    LawConst k; k.muscleMaxPull = W.muscleMaxPull; k.linkMaxStretch = W.linkMaxStretch; k.relaxedDelta = W.relaxedDelta;
    return k;
}

__device__ __forceinline__ LinkData linkData() {
    LinkData L;
    L.conA = W.conA; L.conB = W.conB; L.conRest = W.conRest; L.conMuscle = W.conMuscle; L.conDead = W.conDead;
    L.conBoundary = W.conBoundary; L.conCellScale = W.conCellScale; L.conSoftness = W.conSoftness;
    L.conFiberC2 = W.conFiberC2; L.muscleScaleOf = W.muscleScaleOf; L.fiberSize = W.fiberSize; L.kind = W.linkKind;
    L.alpha = W.linkAlpha; L.fiberK = W.fiberK; L.law = law();
    return L;
}

__device__ __forceinline__ AreaData areaData() {
    AreaData A;
    A.triA = W.triA; A.triB = W.triB; A.triC = W.triC; A.rest2 = W.triRest2; A.triMuscle = W.triMuscle;
    A.muscleScaleOf = W.muscleScaleOf; A.triCellScale = W.triCellScale; A.triSoftness = W.triSoftness;
    A.aliveById = W.triAliveById; A.triId = W.triId; A.fiberById = W.triFiberById; A.fiberByIdSize = W.fiberByIdSize;
    A.flags = W.areaFlags; A.fiberK = W.fiberK; A.alpha = W.areaAlpha; A.alphaInverted = W.areaAlphaInverted;
    A.maxStep = W.areaMaxStep; A.pullCap = W.areaPullCap;
    return A;
}

__device__ __forceinline__ BendData bendData() {
    BendData B; B.bendA = W.bendA; B.bendB = W.bendB; B.bendRest = W.bendRest; B.alpha = W.bendAlpha;
    return B;
}

__device__ __forceinline__ FlapData flapData() {
    FlapData F;
    F.flapA = W.flapA; F.flapB = W.flapB; F.flapV = W.flapV; F.flapRest = W.flapRest; F.ramp = W.contactRamp;
    F.bodyX = W.bodyX; F.bodyY = W.bodyY; F.rampOn = W.rampOn; F.alpha = W.flapAlpha;
    return F;
}

__device__ __forceinline__ BoneData boneData() {
    BoneData B;
    B.memberStart = W.memberStart; B.members = W.members; B.q0x = W.boneQx; B.q0y = W.boneQy;
    B.matchWeight = W.matchWeight; B.boneDx = W.boneDx; B.boneDy = W.boneDy; B.cap = W.boneCap;
    return B;
}

__device__ __forceinline__ LimitData limitData() {
    LimitData D;
    D.conA = W.conA; D.conB = W.conB; D.conRest = W.conRest; D.conMuscle = W.conMuscle; D.conDead = W.conDead;
    D.conCellScale = W.conCellScale; D.muscleScaleOf = W.muscleScaleOf; D.conFiberC2 = W.conFiberC2;
    D.conGrowTarget = W.conGrowTarget; D.conBoundary = W.conBoundary; D.conTendon = W.conTendon;
    D.contactRadius = W.contactRadius; D.boneOf = W.boneOf;
    D.cellScalesOn = W.cellScalesOn; D.fibersOn = W.fibersOn; D.fiberSize = W.fiberSize; D.growSize = W.growSize;
    D.tearingOn = W.tearingOn; D.membranePassTear = W.membranePassTear; D.bonesRigid = W.bonesRigid;
    D.fiberK = W.fiberK; D.crushRatio = W.crushRatio; D.nearHi2 = W.nearHi2; D.nearLo2 = W.nearLo2; D.tear = W.tear;
    D.tendonTear = W.tendonTear; D.membraneTear = W.membraneTear; D.sealMinR2 = W.sealMinR2; D.linkStep = W.linkStep;
    D.law = law();
    return D;
}

__device__ __forceinline__ IntegrateData integrateData() {
    IntegrateData I;
    I.px = W.px; I.py = W.py; I.prevX = W.prevX; I.prevY = W.prevY; I.vx = W.vx; I.vy = W.vy; I.invMass = W.invMass;
    I.radius = W.radius; I.inContact = W.inContact; I.boneOf = W.boneOf; I.blocked = W.blocked; I.boneHit = W.boneHit;
    I.boundsOn = W.boundsOn; I.bonesRigid = W.bonesRigid; I.cancelSpinOn = W.cancelSpinOn;
    I.h = W.h; I.gravity = W.gravity; I.groundY = W.groundY; I.groundFriction = W.groundFriction;
    I.minX = W.minX; I.maxX = W.maxX; I.minY = W.minY; I.maxY = W.maxY;
    return I;
}

// Stages of a bucket, in the order of solveConstraintBlockFrom; STAGE_INTEGRATE only for blocks.
#define STAGE_INTEGRATE 0
#define STAGE_LINKS 1
#define STAGE_FLAPS 2
#define STAGE_LIMITS_EARLY 3
#define STAGE_AREAS 4
#define STAGE_BENDS 5
#define STAGE_BONES 6
#define STAGE_LIMITS_LATE 7
#define STAGE_LIMITS_GLOBAL 8

template <class V>
__device__ __forceinline__ void stepsAreas(const V& v, int b) {
    const AreaData A = areaData();
    for (int g = W.areaGroup[b]; g < W.areaGroup[b + 1]; g++) {
        areaStep(v, W.areaItems, W.areaGroupStart[g], W.areaGroupStart[g + 1], A, W.err);
        __syncthreads();
    }
}

template <class V>
__device__ __forceinline__ void stepsBends(const V& v, int b) {
    const BendData B = bendData();
    for (int g = W.bendGroup[b]; g < W.bendGroup[b + 1]; g++) {
        bendStep(v, W.bendItems, W.bendGroupStart[g], W.bendGroupStart[g + 1], B);
        __syncthreads();
    }
}

template <class V>
__device__ __forceinline__ void stepsFlaps(const V& v, int b) {
    const FlapData F = flapData();
    for (int g = W.flapGroup[b]; g < W.flapGroup[b + 1]; g++) {
        flapStep(v, W.flapItems, W.flapGroupStart[g], W.flapGroupStart[g + 1], F);
        __syncthreads();
    }
}

// A length limit pass of bucket b: early (the whole list, collects the near list), late (the near list; the whole list
// when MAXLEN_EARLY is off) or global (the whole list). false - a topology event stopped it.
template <class V>
__device__ __forceinline__ bool limits(const V& v, int b, int stage, unsigned char* dirty, const LimitScratch& S) {
    const LimitData D = limitData();
    const int at = W.limStart[b];
    const int* items = W.limItems + at;
    int count = W.limStart[b + 1] - at;
    bool collect = false;
    if (stage == STAGE_LIMITS_EARLY) collect = true;
    else if (stage == STAGE_LIMITS_LATE) {
        if (W.maxlenEarly) { items = W.nearItems + at; count = W.nearCount[b]; }
        else collect = true;
    }
    return limitPass(v, items, count, collect, W.nearItems + at, W.nearCount + b, dirty, D, W.capHits, W.eventAt + b, S,
                     W.err);
}

// Shared scratch of the limit passes and the bones, declared in every kernel that runs the stages (about 23 KB).
struct Scratch { LimitScratch lim; BoneScratch bone; };
#define STAGE_SCRATCH                                                                                      \
    __shared__ unsigned char limFlags[MAX_THREADS];                                                        \
    __shared__ unsigned char limBits[MAX_THREADS];                                                         \
    __shared__ int limVi[MAX_THREADS];                                                                     \
    __shared__ int limVj[MAX_THREADS];                                                                     \
    __shared__ float limF[4 * MAX_THREADS];                                                                \
    __shared__ int limInts[3];                                                                             \
    __shared__ int boneIdx[BONE_CAP];                                                                      \
    __shared__ float boneF[7 * BONE_CAP + 9 + MAX_THREADS / 32];                                           \
    __shared__ int boneSkip;                                                                               \
    const Scratch S = {                                                                                    \
        {limFlags, limBits, limVi, limVj, limF, limF + MAX_THREADS, limF + 2 * MAX_THREADS, limF + 3 * MAX_THREADS, \
         limInts, limInts + 1, limInts + 2},                                                               \
        {boneIdx, boneF, boneF + BONE_CAP, boneF + 2 * BONE_CAP, boneF + 3 * BONE_CAP, boneF + 4 * BONE_CAP,   \
         boneF + 5 * BONE_CAP, boneF + 6 * BONE_CAP, boneF + 7 * BONE_CAP, boneF + 7 * BONE_CAP + 9, &boneSkip}};

// One stage of bucket b; false - a topology event stopped the bucket.
template <class V>
__device__ __forceinline__ bool stage(const V& v, int b, int which, bool backwards, unsigned char* dirty, const Scratch& S) {
    switch (which) {
        case STAGE_LINKS: {
            const LinkData L = linkData();
            linkSteps(v, W.linkGroup, W.linkGroupStart, W.linkItems, b, backwards, L, W.err);
            return true;
        }
        case STAGE_FLAPS: stepsFlaps(v, b); return true;
        case STAGE_AREAS: if (W.areasOn) stepsAreas(v, b); return true;
        case STAGE_BENDS: if (W.bendOn) stepsBends(v, b); return true;
        case STAGE_BONES: {
            const BoneData B = boneData();
            bonesCoop(v, W.boneList, W.boneStart[b], W.boneStart[b + 1], B, S.bone);
            return true;
        }
        case STAGE_LIMITS_EARLY: case STAGE_LIMITS_LATE: case STAGE_LIMITS_GLOBAL:
            return limits(v, b, which, dirty, S.lim);
    }
    return true;
}

// The stages of a bucket, as in solveConstraintBlockFrom from its start.
template <class V>
__device__ __forceinline__ void bucketStages(const V& v, int b, bool backwards, bool slow, unsigned char* dirty,
                                             const Scratch& S) {
    stage(v, b, STAGE_LINKS, backwards, dirty, S);
    stage(v, b, STAGE_FLAPS, backwards, dirty, S);
    if (W.maxlenEarly && !stage(v, b, STAGE_LIMITS_EARLY, backwards, dirty, S)) return;
    if (slow) {
        stage(v, b, STAGE_AREAS, backwards, dirty, S);
        stage(v, b, STAGE_BENDS, backwards, dirty, S);
    }
    stage(v, b, STAGE_BONES, backwards, dirty, S);
    stage(v, b, STAGE_LIMITS_LATE, backwards, dirty, S);
}

// Positions of block b into shared memory, integrated first when [integrate]. false - the block is too big.
__device__ __forceinline__ bool loadBlock(int b, bool integrate, float* sx, float* sy, float* sw, unsigned char* dirty,
                                          int* first, int* count) {
    *first = W.firstParticle[b];
    *count = W.firstParticle[b + 1] - *first;
    if (*count > MAX_BLOCK) {
        if (threadIdx.x == 0) atomicOr(W.err, ERR_BLOCK_TOO_BIG);
        return false;
    }
    const IntegrateData I = integrateData();
    for (int q = threadIdx.x; q < *count; q += blockDim.x) {
        const int g = *first + q;
        float x, y;
        if (integrate) integrateParticle(g, I, &x, &y); else { x = W.px[g]; y = W.py[g]; }
        sx[q] = x; sy[q] = y; sw[q] = W.invMass[g]; dirty[q] = 0;
    }
    __syncthreads();
    return true;
}

__device__ __forceinline__ void storeBlock(const float* sx, const float* sy, int first, int count) {
    __syncthreads();
    for (int q = threadIdx.x; q < count; q += blockDim.x) { W.px[first + q] = sx[q]; W.py[first + q] = sy[q]; }
}

// One stage over all awake solver blocks (grid = blockCount) or over all seam buckets (grid = bucketCount - seam).
extern "C" __global__ void bucket_stage(int which, int backwards, int seams) {
    __shared__ float sx[MAX_BLOCK];
    __shared__ float sy[MAX_BLOCK];
    __shared__ float sw[MAX_BLOCK];
    __shared__ unsigned char sdirty[MAX_BLOCK];
    STAGE_SCRATCH
    if (!seams) {
        const int b = blockIdx.x;
        if (!W.active[b]) return;
        int first, count;
        if (!loadBlock(b, which == STAGE_INTEGRATE, sx, sy, sw, sdirty, &first, &count)) return;
        const SharedView v = {sx, sy, sw, first};
        if (which != STAGE_INTEGRATE) stage(v, b, which, backwards != 0, sdirty, S);
        storeBlock(sx, sy, first, count);
    } else {
        const int b = W.seam + blockIdx.x;
        if (!W.active[b] || which == STAGE_INTEGRATE) return;
        const GlobalView v = {W.px, W.py, W.invMass};
        stage(v, b, which, backwards != 0, W.dirty, S);
    }
}

// The block part of the iteration: every awake solver block, integration ([integrate]) and all its stages in one launch;
// the particles stay in shared memory throughout. [slow] - the areas and bends substep (slowConstraintsNow).
extern "C" __global__ void block_pass(int backwards, int slow, int integrate) {
    __shared__ float sx[MAX_BLOCK];
    __shared__ float sy[MAX_BLOCK];
    __shared__ float sw[MAX_BLOCK];
    __shared__ unsigned char sdirty[MAX_BLOCK];
    STAGE_SCRATCH
    const int b = blockIdx.x;
    if (!W.active[b]) return;
    int first, count;
    if (!loadBlock(b, integrate != 0, sx, sy, sw, sdirty, &first, &count)) return;
    const SharedView v = {sx, sy, sw, first};
    bucketStages(v, b, backwards != 0, slow != 0, sdirty, S);
    storeBlock(sx, sy, first, count);
}

// The seam part: every seam bucket, all its stages in one launch, on global memory.
extern "C" __global__ void seam_pass(int backwards, int slow) {
    STAGE_SCRATCH
    const int b = W.seam + blockIdx.x;
    if (!W.active[b]) return;
    const GlobalView v = {W.px, W.py, W.invMass};
    bucketStages(v, b, backwards != 0, slow != 0, W.dirty, S);
}

// ---------------------------------------------------------------- velocities (piece 2)

__device__ __forceinline__ VelData velData() {
    VelData V;
    V.px = W.px; V.py = W.py; V.prevX = W.prevX; V.prevY = W.prevY; V.vx = W.vx; V.vy = W.vy; V.invMass = W.invMass;
    V.inContact = W.inContact; V.dragScale = W.dragScale;
    V.cellGrip = W.cellGrip; V.cellHomeCompliance = W.cellHomeCompliance; V.cellHomeX = W.cellHomeX; V.cellHomeY = W.cellHomeY;
    V.beforeX = W.beforeX; V.beforeY = W.beforeY; V.targetX = W.targetX; V.targetY = W.targetY; V.targetL = W.targetL;
    V.blocked = W.blocked;
    V.tmOn = W.cancelSpinOn; V.gripOn = W.gripOn; V.clampOn = W.clampOn; V.gravityOn = W.gravityOn;
    V.h = W.h; V.invH = W.invH; V.maxV = W.maxV; V.maxV2 = W.maxV2; V.gravityDv = W.gravityDv;
    V.groundRestitution = W.groundRestitution;
    return V;
}

// Start of the velocities of a substep, one thread per awake particle (the per-particle passes skip sleeping ones):
// fast = 0 - velocityPassBefore (with the snapshot for the momentum accounting), then applyGrip and applyGravity, which
// touch only the particle's own values, so in one thread they keep their order; fast = 1 - velocityPassFast without
// contacts (no particle of this substep's contacts to finish later).
extern "C" __global__ void velocity_begin(int fast) {
    const VelData V = velData();
    const int i = blockIdx.x * blockDim.x + threadIdx.x;
    int peak = -1, hits = 0;
    if (i < W.n && W.awake[i]) {
        float nvx = 0.0f, nvy = 0.0f;
        if (V.invMass[i] != 0.0f) {
            nvx = __fmul_rn(__fsub_rn(V.px[i], V.prevX[i]), V.invH);
            nvy = __fmul_rn(__fsub_rn(V.py[i], V.prevY[i]), V.invH);
        }
        V.vx[i] = nvx; V.vy[i] = nvy;
        if (!fast) {
            if (V.tmOn) { V.beforeX[i] = nvx; V.beforeY[i] = nvy; }
            if (V.gripOn && (V.cellGrip[i] > 0.0f || V.cellHomeCompliance[i] > 0.0f)) gripOne(i, V);
            if (V.gravityOn && V.invMass[i] > 0.0f) V.vy[i] = __fadd_rn(V.vy[i], V.gravityDv);
        } else {
            if (V.inContact[i]) {
                if (V.tmOn) { V.beforeX[i] = V.vx[i]; V.beforeY[i] = V.vy[i]; }
                if (V.vy[i] > 0.0f) V.vy[i] = __fmul_rn(V.vy[i], V.groundRestitution);
                if (V.tmOn) momentumExternal(i, V);
            }
            if (V.clampOn) clampOne(i, V, &peak, &hits);
        }
    }
    warpStats(peak, hits, W.peakSpeed2, W.speedCapHits);
}

// velocityPassAfter, one thread per awake particle: floor bounce, the isotropic medium on the last substep ([last]),
// the external impulse for the momentum accounting, the speed cap - in this order.
extern "C" __global__ void velocity_end(int last) {
    const VelData V = velData();
    const int i = blockIdx.x * blockDim.x + threadIdx.x;
    int peak = -1, hits = 0;
    if (i < W.n && W.awake[i]) {
        if (V.inContact[i] && V.vy[i] > 0.0f) V.vy[i] = __fmul_rn(V.vy[i], V.groundRestitution);
        if (last && W.mediumOn) {
            const float d = W.dragScale[i];
            float k = W.keep;
            if (d != 1.0f) {   // mediumKeep: 1 - mediumDrag * hTick * d, not below 0
                k = __fsub_rn(1.0f, __fmul_rn(W.dragHTick, d));
                if (k < 0.0f) k = 0.0f;
            }
            V.vx[i] = __fmul_rn(V.vx[i], k); V.vy[i] = __fmul_rn(V.vy[i], k);
        }
        if (V.tmOn) momentumExternal(i, V);
        if (V.clampOn) clampOne(i, V, &peak, &hits);
    }
    warpStats(peak, hits, W.peakSpeed2, W.speedCapHits);
}

// applyViscosity: the links of each awake bucket in the list order (not the colors: so goes viscousLinksOf), in steps of
// that order; blocks ([seams] = 0), then seams. Velocities stay in global memory: once a tick.
extern "C" __global__ void viscosity_pass(int seams) {
    const int b = seams ? W.seam + blockIdx.x : blockIdx.x;
    if (!W.active[b]) return;
    ViscData D;
    D.conA = W.conA; D.conB = W.conB; D.conDead = W.conDead; D.invMass = W.invMass; D.px = W.px; D.py = W.py;
    D.vx = W.vx; D.vy = W.vy; D.k = W.viscK;
    for (int g = W.viscGroup[b]; g < W.viscGroup[b + 1]; g++) {
        viscStep(W.viscItems, W.viscGroupStart[g], W.viscGroupStart[g + 1], D);
        __syncthreads();
    }
}

// ---------------------------------------------------------------- medium drag once a tick (piece 2b)

// The sums of the medium reserve run (applyNormalDrag on, FLOW_ENTRAIN and FLOW_MASS above zero).
__device__ __forceinline__ bool dragSums() { return W.dragOn && W.flowOn; }

#define DRAG_TICK_BEGIN 0
#define DRAG_RESTORE 1

// One thread per awake particle: DRAG_TICK_BEGIN - beginTickMotion (the position at the start of the tick, for the mean
// velocity of the tick); DRAG_RESTORE - restoreJitterRange (the jitter back into the velocity).
extern "C" __global__ void drag_particle(int which) {
    const int i = blockIdx.x * blockDim.x + threadIdx.x;
    if (i >= W.n || !W.awake[i]) return;
    if (which == DRAG_TICK_BEGIN) { W.jitterX[i] = W.px[i]; W.jitterY[i] = W.py[i]; }
    else { W.vx[i] = __fadd_rn(W.vx[i], W.jitterX[i]); W.vy[i] = __fadd_rn(W.vy[i], W.jitterY[i]); }
}

// removeTickJitter and the momentum sums of the medium reserve, one CUDA block per pair "chunk x organism": the threads
// take the particles of the pair (pairParticle: each touches only its own) and put m * v, widened to double, into shared
// memory; then one thread adds up the x terms and a thread of another warp the y terms, in index order - the order of
// comSumsSerial. The chain is at most PASS_CHUNK long and runs on the slow double unit of a consumer card: read from
// global memory one by one it cost 0.56 ms a tick (every load waited for the previous store), with float terms in shared
// memory and both chains in one thread 0.11 ms.
extern "C" __global__ void drag_pairs() {
    __shared__ double qx[PAIR_MAX];
    __shared__ double qy[PAIR_MAX];
    __shared__ float warpMax[MAX_THREADS / 32];
    const int p = blockIdx.x;
    const int o = W.pairOrg[p], from = W.pairFrom[p];
    const int count = W.pairTo[p] - from;
    if (count > PAIR_MAX) { if (threadIdx.x == 0) atomicOr(W.err, ERR_PAIR_TOO_LONG); return; }
    PairData P;
    P.organismOf = W.organismOf; P.invMass = W.invMass; P.px = W.px; P.py = W.py; P.vx = W.vx; P.vy = W.vy;
    P.jitterX = W.jitterX; P.jitterY = W.jitterY; P.anchorX = W.anchorX; P.anchorY = W.anchorY; P.calmZero = W.calmZero;
    P.calmOn = W.calmOn; P.invDt = W.invDt;
    const bool sums = dragSums();
    float drift = 0.0f;
    int any = 0;
    for (int k = threadIdx.x; k < count; k += blockDim.x) {
        const int i = from + k;
        float x = 0.0f, y = 0.0f;
        bool on = false;
        if (W.organismOf[i] == o) pairParticle(i, o, sums, P, &drift, &x, &y, &on);
        qx[k] = on ? (double)x : 0.0; qy[k] = on ? (double)y : 0.0; // +0.0 adds nothing: see pairParticle
        if (on) any = 1;
    }
    const int has = __syncthreads_or(any);
    drift = blockMaxDrift(drift, warpMax); // its barrier also orders the shared writes above before the sums below
    if (threadIdx.x == 0) {
        double s = 0.0;
#pragma unroll 8
        for (int k = 0; k < count; k++) s = __dadd_rn(s, qx[k]);
        W.pairSumX[p] = s; W.pairHas[p] = (unsigned char)(has != 0); W.pairDrift[p] = drift;
    } else if (threadIdx.x == 32) {
        double s = 0.0;
#pragma unroll 8
        for (int k = 0; k < count; k++) s = __dadd_rn(s, qy[k]);
        W.pairSumY[p] = s;
    }
}

// One thread per organism: its sleep drift (the largest of its pairs; zero without awake particles - the fill of
// removeTickJitter), its momentum (the partial sums of its pairs to float, added in chunk order - comSumsSerial), flowStep.
extern "C" __global__ void drag_flow() {
    const int o = blockIdx.x * blockDim.x + threadIdx.x;
    if (o >= W.organismCount) return;
    float drift = 0.0f, ax = 0.0f, ay = 0.0f;
    for (int p = W.orgPairStart[o]; p < W.orgPairStart[o + 1]; p++) {
        if (W.pairDrift[p] > drift) drift = W.pairDrift[p];
        if (W.pairHas[p]) {
            ax = __fadd_rn(ax, __double2float_rn(W.pairSumX[p]));
            ay = __fadd_rn(ay, __double2float_rn(W.pairSumY[p]));
        }
    }
    W.orgDrift2[o] = drift;
    if (!dragSums()) return;
    W.comAccX[o] = ax; W.comAccY[o] = ay;
    const float mo = W.organismMass[o];
    if (mo <= 0.0f) return;
    const float comVX = __fdiv_rn(ax, mo), comVY = __fdiv_rn(ay, mo);
    const float dfx = __fmul_rn(__fsub_rn(comVX, W.flowVX[o]), W.kf);
    const float dfy = __fmul_rn(__fsub_rn(comVY, W.flowVY[o]), W.kf);
    float fx = __fadd_rn(W.flowVX[o], dfx), fy = __fadd_rn(W.flowVY[o], dfy);
    W.comAccX[o] = dfx; W.comAccY[o] = dfy; // the payment: Kotlin reuses the sums array for it
    fx = __fsub_rn(fx, __fmul_rn(fx, W.kd)); fy = __fsub_rn(fy, __fmul_rn(fy, W.kd));
    W.flowVX[o] = fx; W.flowVY[o] = fy;
}

__device__ __forceinline__ EdgeData edgeData() {
    EdgeData D;
    D.boundA = W.boundA; D.boundB = W.boundB; D.organismOf = W.organismOf; D.flowVX = W.flowVX; D.flowVY = W.flowVY;
    D.h = W.hTick; D.normalDrag = W.normalDrag; D.normalDragQ = W.normalDragQ; D.tangentDrag = W.tangentDrag;
    return D;
}

// The payment and the contour edges of every awake solver block. A block holds all the particles of its edges (an edge
// across blocks lies in the seam bucket), so its particles go to shared memory: each one first pays for what the reserve
// of its organism gained (flowPaymentRange - every awake particle is in an awake block), then the edges run in the dense
// order of the block (edgesByBlocksSerial), in steps of that order. On global memory the edges of blocks cost 0.056 ms,
// and the payment one more launch.
extern "C" __global__ void drag_edges_blocks() {
    __shared__ float sx[MAX_BLOCK];
    __shared__ float sy[MAX_BLOCK];
    __shared__ float svx[MAX_BLOCK];
    __shared__ float svy[MAX_BLOCK];
    const int b = blockIdx.x;
    if (!W.dragOn || !W.active[b]) return;
    const int first = W.firstParticle[b];
    const int count = W.firstParticle[b + 1] - first;
    if (count > MAX_BLOCK) { if (threadIdx.x == 0) atomicOr(W.err, ERR_BLOCK_TOO_BIG); return; }
    const bool pay = dragSums();
    for (int q = threadIdx.x; q < count; q += blockDim.x) {
        const int g = first + q;
        float vx = W.vx[g], vy = W.vy[g];
        if (pay && W.awake[g]) {
            const int o = W.organismOf[g];
            vx = __fsub_rn(vx, __fmul_rn(W.flowMass, W.comAccX[o]));
            vy = __fsub_rn(vy, __fmul_rn(W.flowMass, W.comAccY[o]));
        }
        sx[q] = W.px[g]; sy[q] = W.py[g]; svx[q] = vx; svy[q] = vy;
    }
    __syncthreads();
    const EdgeShared v = {sx, sy, svx, svy, first};
    const EdgeData D = edgeData();
    for (int s = W.edgeGroup[b]; s < W.edgeGroup[b + 1]; s++) {
        dragEdgeStep(v, W.edgeItems, W.edgeGroupStart[s], W.edgeGroupStart[s + 1], D);
        __syncthreads();
    }
    for (int q = threadIdx.x; q < count; q += blockDim.x) { W.vx[first + q] = svx[q]; W.vy[first + q] = svy[q]; }
}

// The contour edges of every seam bucket (after all blocks: their particles are paid), on global memory.
extern "C" __global__ void drag_edges_seams() {
    const int b = W.seam + blockIdx.x;
    if (!W.dragOn || !W.active[b]) return;
    const EdgeGlobal v = {W.px, W.py, W.vx, W.vy};
    const EdgeData D = edgeData();
    for (int s = W.edgeGroup[b]; s < W.edgeGroup[b + 1]; s++) {
        dragEdgeStep(v, W.edgeItems, W.edgeGroupStart[s], W.edgeGroupStart[s + 1], D);
        __syncthreads();
    }
}

// ---------------------------------------------------------------- momentum accounting of the tick (piece 3)
//
// Groups without contacts and joints are the organisms: the live awake particles of organism o, root - the smallest of them
// (first[o]); a dead cell is a group by itself (TickMomentum.beginGroups). The group sums go by the pairs "chunk x
// organism" of the medium reserve: a pair adds up the particles of its group in index order - the GroupSums of the chunk.

// One thread per organism: first[o] - its smallest live awake particle (-1 - none), as beginGroups finds it going over the
// awake spans in order; the pairs of the organism lie in chunk order, so the first one met is the smallest.
extern "C" __global__ void momentum_first() {
    const int o = blockIdx.x * blockDim.x + threadIdx.x;
    if (o >= W.organismCount) return;
    int first = -1;
    for (int p = W.orgPairStart[o]; p < W.orgPairStart[o + 1] && first < 0; p++) {
        for (int i = W.pairFrom[p]; i < W.pairTo[p]; i++) {
            if (W.organismOf[i] == o && !W.outside[i]) { first = i; break; }
        }
    }
    W.orgFirst[o] = first;
}

// One thread per awake particle: its group (beginGroups: a live particle of an organism hangs under its first, others are
// roots of their own) and its targets (beginTargets).
extern "C" __global__ void momentum_begin() {
    const int i = blockIdx.x * blockDim.x + threadIdx.x;
    if (i >= W.n || !W.awake[i]) return;
    const int o = W.organismOf[i];
    W.parent[i] = (o >= 0 && !W.outside[i]) ? W.orgFirst[o] : i;
    beginTargets(i, W.px, W.py, W.vx, W.vy, W.invMass, W.targetX, W.targetY, W.targetL, W.blocked);
}

// Particles of a pair per round of its sums in shared memory: 6 sums x 256 doubles = 12 KB.
#define MOM_SEG 256

// The partial sums of one pair "chunk x organism": [phase] 0 - the six momentum sums of momentumRange (a blocked or
// massless member blocks the group: the flag goes to the pair and the organism thread sets it on the root after the pass -
// in Kotlin's one-thread order the root is met before any member, so it never sees the flag of its own pass); 1 - the
// inertia sum of inertiaRange about the centre of the group. All threads put the terms of a round into shared memory,
// then lane c of warp 0 adds up sum c in index order (a member that is not summed adds +0.0: see pairParticle in
// drag.cuh). The chains go in lanes of one warp, not in six warps: a consumer card has a couple of double units per SM,
// and six warps queued for them (0.090 ms a tick against 0.041 for the single inertia chain, ~100 cycles an addition).
// Rows are one double longer, so the lanes reading q[c][k] fall into different banks.
// A dead cell with mass would be a group with sums of its own: not ported - the flag ERR_SINGLETON.
extern "C" __global__ void momentum_pairs(int phase) {
    __shared__ double q[6][MOM_SEG + 1];
    const int p = blockIdx.x;
    const int o = W.pairOrg[p], from = W.pairFrom[p];
    const int count = W.pairTo[p] - from;
    const int root = W.orgFirst[o];
    const int chains = phase == 0 ? 6 : 1;
    const int lane = threadIdx.x;
    const bool chainThread = lane < chains;
    double cx = 0.0, cy = 0.0;
    if (phase == 1 && root >= 0) { cx = W.tmCx[root]; cy = W.tmCy[root]; }
    int blockedAny = 0, single = 0;
    double s = 0.0;
    for (int seg = 0; seg < count; seg += MOM_SEG) {
        const int len = min(MOM_SEG, count - seg);
        for (int k = threadIdx.x; k < len; k += blockDim.x) {
            const int i = from + seg + k;
            double t[6] = {0.0, 0.0, 0.0, 0.0, 0.0, 0.0};
            if (W.organismOf[i] == o) {
                const float w = W.invMass[i];
                if (root >= 0 && W.parent[i] == root) {
                    if (phase == 0) {
                        if (W.blocked[i] || w <= 0.0f) blockedAny = 1;
                        else momentumTerms(i, w, W.px, W.py, W.vx, W.vy, W.targetX, W.targetY, W.targetL, t);
                    } else if (!(w <= 0.0f)) t[0] = inertiaTerm(W.px[i], W.py[i], w, cx, cy);
                } else if (phase == 0 && !(W.blocked[i] || w <= 0.0f)) single = 1;
            }
            for (int c = 0; c < chains; c++) q[c][k] = t[c];
        }
        __syncthreads();
        if (chainThread) {
#pragma unroll 8
            for (int k = 0; k < len; k++) s = __dadd_rn(s, q[lane][k]);
        }
        __syncthreads();
    }
    blockedAny = __syncthreads_or(blockedAny);
    single = __syncthreads_or(single);
    if (chainThread) { if (phase == 0) W.pairMom[6 * p + lane] = s; else W.pairInertia[p] = s; }
    if (threadIdx.x == 0) {
        if (phase == 0) W.pairBlocked[p] = (unsigned char)(blockedAny != 0);
        if (single) atomicOr(W.err, ERR_SINGLETON);
    }
}

// One thread per organism with a group: [phase] 0 - its momentum sums (the pairs added up in chunk order - mergeMomentum
// starts from the zeros of clearRange), the blocking of the pass, centreRange; 1 - its inertia (mergeInertia), spinRange.
extern "C" __global__ void momentum_groups(int phase) {
    const int o = blockIdx.x * blockDim.x + threadIdx.x;
    if (o >= W.organismCount) return;
    const int g = W.orgFirst[o];
    if (g < 0) return;
    const int p0 = W.orgPairStart[o], p1 = W.orgPairStart[o + 1];
    if (phase == 0) {
        double s[6] = {0.0, 0.0, 0.0, 0.0, 0.0, 0.0};
        int blocked = 0;
        for (int p = p0; p < p1; p++) {
            for (int c = 0; c < 6; c++) s[c] = __dadd_rn(s[c], W.pairMom[6 * p + c]);
            blocked |= W.pairBlocked[p];
        }
        if (blocked) W.blocked[g] = 1;
        groupCentre(s);
        W.tmMass[g] = s[0]; W.tmCx[g] = s[1]; W.tmCy[g] = s[2]; W.tmDx[g] = s[3]; W.tmDy[g] = s[4]; W.tmDl[g] = s[5];
    } else {
        double inertia = 0.0;
        for (int p = p0; p < p1; p++) inertia = __dadd_rn(inertia, W.pairInertia[p]);
        W.tmInertia[g] = inertia;
        W.tmDl[g] = inertia > __dmul_rn(W.tmMass[g], *W.minArm2) ? __ddiv_rn(W.tmDl[g], inertia) : 0.0;
    }
}

// One thread per awake particle: applyRange (a particle of a group that is not blocked, with mass), then clampSpeed.
extern "C" __global__ void momentum_apply() {
    const VelData V = velData();
    const int i = blockIdx.x * blockDim.x + threadIdx.x;
    int peak = -1, hits = 0;
    if (i < W.n && W.awake[i]) {
        const int g = W.parent[i];
        if (!(W.blocked[g] || W.invMass[i] <= 0.0f))
            applyCancel(i, W.vx, W.vy, W.px, W.py, W.tmDx[g], W.tmDy[g], W.tmDl[g], W.tmCx[g], W.tmCy[g]);
        if (V.clampOn) clampOne(i, V, &peak, &hits);
    }
    warpStats(peak, hits, W.peakSpeed2, W.speedCapHits);
}

// ---------------------------------------------------------------- muscles and growth by substeps (piece 4)

// The part of the tick input that applies at once (the muscle step of Kotlin wrote it before the substeps): fiber and
// softness of the links and triangles around the cells that moved, the growth targets of the growing links. One thread
// per entry; a link, a triangle and a growing link are each in their list once.
extern "C" __global__ void tick_input() {
    const int k = blockIdx.x * blockDim.x + threadIdx.x;
    if (k < T.scaleLinkN) {
        const int c = T.scaleLink[k];
        if (T.fibersOn) W.conFiberC2[c] = T.scaleLinkC2[k];
        if (T.softnessOn) W.conSoftness[c] = T.scaleLinkSoft[k];
    }
    if (k < T.scaleTriN) {
        if (T.fibersOn) W.triFiberById[T.scaleTriId[k]] = T.scaleTriFiber[k];
        if (T.softnessOn) W.triSoftness[T.scaleTri[k]] = T.scaleTriSoft[k];
    }
    if (k < T.growLinkN) W.conGrowTarget[T.growLink[k]] = T.growLinkTarget[k];
}

// The way from "was" to "will be" at the share f of the tick; on the last substep exactly "will be".
__device__ __forceinline__ float lerpTo(float from, float to, float f, bool last) {
    return last ? to : __fadd_rn(from, __fmul_rn(__fsub_rn(to, from), f));
}

// Start of substep [step] of [count], one thread per entry: updateMuscleScale (the muscle clusters), applyCellScaleLerp
// (cell scales of links and triangles), applyGrowthLerp (rest lengths and rest areas of the young tissue). Each writes its
// own entry of its own array, so the order between them does not matter.
extern "C" __global__ void substep_lerps(int step, int count) {
    const int k = blockIdx.x * blockDim.x + threadIdx.x;
    const bool last = step == count - 1;
    const float f = __fdiv_rn((float)(step + 1), (float)count);
    if (k < T.muscleN) {
        const float prev = T.activationPrev[k];
        const float a = __fadd_rn(prev, __fmul_rn(__fsub_rn(T.activation[k], prev), f));
        W.muscleScaleOf[k] = __fsub_rn(1.0f, __fmul_rn(a, __fsub_rn(1.0f, T.contraction)));
    }
    if (k < T.scaleLinkN) W.conCellScale[T.scaleLink[k]] = lerpTo(T.scaleLinkFrom[k], T.scaleLinkTo[k], f, last);
    if (k < T.scaleTriN) W.triCellScale[T.scaleTri[k]] = lerpTo(T.scaleTriFrom[k], T.scaleTriTo[k], f, last);
    if (k < T.growLinkN) W.conRest[T.growLink[k]] = lerpTo(T.growLinkFrom[k], T.growLinkTo[k], f, last);
    if (k < T.growTriN) W.triRest2[T.growTri[k]] = lerpTo(T.growTriFrom[k], T.growTriTo[k], f, last);
}

// ---------------------------------------------------------------- orientation of the contour (piece 5a)

__device__ __forceinline__ OrientData orientData() {
    OrientData D;
    D.a = W.boundA; D.b = W.boundB; D.opp = W.boundOpp; D.orientation = W.orientation; D.boneOf = W.boneOf;
    D.bonesOn = W.orientBones; D.hits = W.orientHits;
    return D;
}

// solveBoundaryOrientationStage over every awake solver block: the block's particles in shared memory, its contour edges in
// the dense order (edgesByBlocksSerial), in steps of that order.
extern "C" __global__ void orient_blocks() {
    __shared__ float sx[MAX_BLOCK];
    __shared__ float sy[MAX_BLOCK];
    __shared__ float sw[MAX_BLOCK];
    __shared__ unsigned char sdirty[MAX_BLOCK];
    const int b = blockIdx.x;
    if (!W.active[b]) return;
    int first, count;
    if (!loadBlock(b, false, sx, sy, sw, sdirty, &first, &count)) return;
    const SharedView v = {sx, sy, sw, first};
    const OrientData D = orientData();
    for (int s = W.orientGroup[b]; s < W.orientGroup[b + 1]; s++) {
        orientStep(v, W.orientItems, W.orientGroupStart[s], W.orientGroupStart[s + 1], D);
        __syncthreads();
    }
    storeBlock(sx, sy, first, count);
}

// The same over every seam bucket (after the blocks), on global memory.
extern "C" __global__ void orient_seams() {
    const int b = W.seam + blockIdx.x;
    if (!W.active[b]) return;
    const GlobalView v = {W.px, W.py, W.invMass};
    const OrientData D = orientData();
    for (int s = W.orientGroup[b]; s < W.orientGroup[b + 1]; s++) {
        orientStep(v, W.orientItems, W.orientGroupStart[s], W.orientGroupStart[s + 1], D);
        __syncthreads();
    }
}

// Layout check of TickInput (CudaSubstep.writeTick), as world_probe.
extern "C" __global__ void tick_probe(long long* out) {
    out[0] = (long long)T.scaleLink;
    out[1] = (long long)T.activation;
    out[2] = T.scaleLinkN;
    out[3] = T.softnessOn;
    out[4] = __float_as_int(T.contraction);
    out[5] = __float_as_int(T.contraction);
    out[6] = (long long)sizeof(TickInput);
}

// Layout check of DeviceWorld (CudaSubstep.writeWorld): the ends of each group of fields as the card reads them.
extern "C" __global__ void world_probe(long long* out) {
    out[0] = (long long)W.px;
    out[1] = (long long)W.orientHits;
    out[2] = W.n;
    out[3] = W.orientBones;
    out[4] = __float_as_int(W.h);
    out[5] = __float_as_int(W.tangentDrag);
    out[6] = (long long)sizeof(DeviceWorld);
}
