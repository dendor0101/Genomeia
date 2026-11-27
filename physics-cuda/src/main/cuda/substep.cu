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
#include "block.cuh"
#include "velocity.cuh"

// Field order is the layout the host writes (CudaSubstep.writeWorld): all pointers first (8 bytes each), then ints,
// then floats (4 bytes each). Keep both in the same order; world_probe checks the ends of each group.
struct DeviceWorld {
    // particles
    float* px; float* py; float* prevX; float* prevY; float* vx; float* vy;
    const float* invMass; const float* radius; unsigned char* inContact; const int* boneOf; const float* contactRadius;
    unsigned char* blocked; unsigned char* boneHit; unsigned char* dirty;
    // buckets
    const int* firstParticle; const unsigned char* active;
    // links
    const int* conA; const int* conB; const float* conRest; const int* conMuscle; const unsigned char* conDead;
    const unsigned char* conBoundary; const float* conCellScale; const float* conSoftness; const float* conFiberC2;
    const float* muscleScaleOf; const float* conGrowTarget; const unsigned char* conTendon;
    const int* linkGroup; const int* linkGroupStart; const int* linkItems;
    // triangle areas
    const int* triA; const int* triB; const int* triC; const float* triRest2; const int* triMuscle;
    const float* triCellScale; const float* triSoftness; const unsigned char* triAliveById; const int* triId;
    const unsigned char* triFiberById;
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
    // ---- ints
    int n; int blockCount; int seam; int bucketCount;
    int linkKind; int fiberSize; int growSize; int fiberByIdSize; int areaFlags;
    int cellScalesOn; int fibersOn; int areasOn; int bendOn; int rampOn; int bonesRigid;
    int tearingOn; int membranePassTear; int boundsOn; int cancelSpinOn; int maxlenEarly;
    int gripOn; int clampOn; int mediumOn; int gravityOn;
    // ---- floats
    float h; float linkAlpha; float fiberK; float areaAlpha; float areaAlphaInverted; float areaMaxStep; float areaPullCap;
    float bendAlpha; float flapAlpha; float boneCap;
    float muscleMaxPull; float linkMaxStretch; float relaxedDelta;
    float crushRatio; float nearHi2; float nearLo2; float tear; float tendonTear; float membraneTear; float sealMinR2;
    float linkStep; float gravity; float groundY; float groundFriction; float minX; float maxX; float minY; float maxY;
    float invH; float maxV; float maxV2; float gravityDv; float keep; float dragHTick; float viscK; float groundRestitution;
};

__constant__ DeviceWorld W;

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

// Layout check of DeviceWorld (CudaSubstep.writeWorld): the ends of each group of fields as the card reads them.
extern "C" __global__ void world_probe(long long* out) {
    out[0] = (long long)W.px;
    out[1] = (long long)W.viscItems;
    out[2] = W.n;
    out[3] = W.gravityOn;
    out[4] = __float_as_int(W.h);
    out[5] = __float_as_int(W.groundRestitution);
    out[6] = (long long)sizeof(DeviceWorld);
}
