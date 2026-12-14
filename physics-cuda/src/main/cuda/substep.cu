// The block iteration of a substep on CUDA (stage 2, docs/CUDA_PORT.md): BlockedIteration.solveBlockedIteration with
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
// momentum_note with the contacts of a substep (piece 5e: groups merged, immovable touches blocking); at the end of the
// last substep momentum_chunks and momentum_merge twice (the roots and the momentum sums, then the centre; the inertia
// sums, then the spin), momentum_apply (the correction and the speed cap).
#include "block.cuh"
#include "velocity.cuh"
#include "drag.cuh"
#include "momentum.cuh"
#include "orient.cuh"
#include "contact.cuh"

// Field order is the layout the host writes (CudaSubstep.writeWorld): all pointers first (8 bytes each), then ints,
// then floats (4 bytes each). Keep both in the same order; world_probe checks the ends of each group.
//
// A span of a bucket (the steps of a stage, the limit list, the bones) or of an organism (its pairs) is X[b] until
// XEnd[b]. With the contiguous layout of a whole upload XEnd is X shifted by one; the plans of the buckets can also lie on
// the card in places of their own, then XEnd is an array of its own (the world is patched bucket by bucket, 29.11).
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
    const int* linkGroup; const int* linkGroupEnd; const int* linkGroupStart; const int* linkItems;
    // triangle areas (rest area, cell scale, softness and fiber - the same)
    const int* triA; const int* triB; const int* triC; float* triRest2; const int* triMuscle;
    float* triCellScale; float* triSoftness; const unsigned char* triAliveById; const int* triId;
    unsigned char* triFiberById;
    const int* areaGroup; const int* areaGroupEnd; const int* areaGroupStart; const int* areaItems;
    // bends
    const int* bendA; const int* bendB; const float* bendRest;
    const int* bendGroup; const int* bendGroupEnd; const int* bendGroupStart; const int* bendItems;
    // flaps
    const int* flapA; const int* flapB; const int* flapV; const float* flapRest; const float* contactRamp;
    const float* bodyX; const float* bodyY;
    const int* flapGroup; const int* flapGroupEnd; const int* flapGroupStart; const int* flapItems;
    // bones
    const int* boneStart; const int* boneEnd; const int* boneList; const int* memberStart; const int* members;
    const float* boneQx; const float* boneQy; const float* matchWeight; float* boneDx; float* boneDy;
    // length limits: the list of each bucket (BlockIndex.dense order) at limStart[b]; its near list at the same offset
    const int* limStart; const int* limEnd; const int* limItems; int* nearItems; int* nearCount;
    // results
    int* err; int* eventAt; int* capHits;
    // velocities and medium (piece 2): awake particles, drag scale, grip, the momentum accounting of the tick, statistics
    const unsigned char* awake; const float* dragScale;
    const float* cellGrip; const float* cellHomeCompliance; const float* cellHomeX; const float* cellHomeY;
    float* beforeX; float* beforeY; double* targetX; double* targetY; double* targetL;
    int* speedCapHits; int* peakSpeed2;
    const int* viscGroup; const int* viscGroupEnd; const int* viscGroupStart; const int* viscItems;
    // medium drag once a tick (piece 2b): per particle, per organism, pairs "chunk x organism", contour edges by buckets
    const int* organismOf; float* jitterX; float* jitterY; float* anchorX; float* anchorY;
    const float* organismMass; float* flowVX; float* flowVY; float* comAccX; float* comAccY; const unsigned char* calmZero;
    float* orgDrift2;
    const int* pairOrg; const int* pairFrom; const int* pairTo; const int* orgPairStart; const int* orgPairEnd;
    double* pairSumX; double* pairSumY; unsigned char* pairHas; float* pairDrift;
    const int* edgeGroup; const int* edgeGroupEnd; const int* edgeGroupStart; const int* edgeItems; const int* boundA; const int* boundB;
    // momentum accounting of the tick (piece 3; groups merged by contacts - piece 5e): groups (root per particle, first
    // particle per organism), the group sums by root particle as in TickMomentum; the chunks of the sums (PassChunks) with
    // the runs "chunk x group" (root, 6 momentum sums - then the inertia in the first, blocking), the last particle of
    // every group
    const unsigned char* outside; int* parent; int* orgFirst;
    double* tmMass; double* tmCx; double* tmCy; double* tmDx; double* tmDy; double* tmDl; double* tmInertia;
    const double* minArm2;
    const int* chunkFrom; const int* chunkTo; int* chunkRuns; int* runRoot; double* runSum; unsigned char* runBlocked;
    int* groupLast;
    // orientation of the contour (piece 5a): edges with their inner vertex by buckets, in steps; turned triangles counted
    const int* orientGroup; const int* orientGroupEnd; const int* orientGroupStart; const int* orientItems; const int* boundOpp;
    const signed char* orientation; int* orientHits;
    // particles of the contacts of this substep and their whole bones (markVelocityTouched, piece 5d): the fast velocity
    // pass finishes them after the restitution
    unsigned char* touched;
    // ---- ints
    int n; int blockCount; int seam; int bucketCount;
    int linkKind; int fiberSize; int growSize; int fiberByIdSize; int areaFlags;
    int cellScalesOn; int fibersOn; int areasOn; int bendOn; int rampOn; int bonesRigid;
    int tearingOn; int membranePassTear; int boundsOn; int cancelSpinOn; int maxlenEarly;
    int gripOn; int clampOn; int mediumOn; int gravityOn;
    int organismCount; int pairCount; int dragOn; int flowOn; int calmOn;
    int chunkCount;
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

// Variant B of the events in the middle of a tick (block.cuh, LimitData; docs/CUDA_PORT.md): the list of the events of a
// substep and what the card needs to do an event at once - the edge of a link, the links of an edge (a chain by link), the
// triangles of an edge (by id), the "gone" marks of the plasticity. Written by CudaSubstep.writeEvents with every upload;
// on = 0 - the old way (an event stops the bucket).
// The wakes (variant B, piece 3): contacts of this substep that wake a sleeper - pairs (contact index, sleeper) in the list
// [wakes] (unordered, the host sorts them by contact as noteSleepContacts walks them); the substep stops after the build of
// the contacts (halt_wake), Kotlin wakes the sleepers and the card prepares the contacts of the substep again.
struct EventWorld {
    int* events; int* eventCount;
    const int* conEdge; const int* conOfEdge; const int* conNext; const int* edgeTriStart; const int* edgeTris;
    unsigned char* plasticGone;
    int* wakes; int* wakeCount;
    int on; int cap; int wakeCap;
};

__constant__ EventWorld EV;

// The stop of the tick after a substep (variant B; CudaTick.tickB): err_at sets haltAt = step + 1 at the end of a substep
// with events of variant B or with flags, and every kernel of the tick returns at once while it is set (HALT_GUARD, its
// first statement). The rest of a graph of the tick is then idle nodes (about a microsecond each); the host reads haltAt,
// clears it, lets Kotlin do the bookkeeping of the events, patches the topology and runs the tick on from the next substep.
// A tick without events pays one load of a cached int per thread. Not guarded: the probes, the uploads (scatter_segments,
// tick_input), the gather of the results, the snapshot of the broad phase - they run between the ticks.
__device__ int haltAt;
#define HALT_GUARD if (haltAt != 0) return;

// The layout of EventWorld as the card sees it: the offsets of its first int and of the end (the host checks them).
extern "C" __global__ void events_probe(int* out) {
    if (blockIdx.x == 0 && threadIdx.x == 0) {
        out[0] = (int)((const char*)&EV.on - (const char*)&EV);
        out[1] = (int)sizeof(EventWorld);
    }
}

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

// The contacts of a substep for the position pass (piece 5c, SubstepExport.ContactExport): written by
// CudaSubstep.contactUpload, the same way as DeviceWorld. Per contact, per particle, per bone; the table "bone -
// neighbour" (countBoneContacts) by open addressing. The list of the contacts comes from Kotlin or from the build on the
// card (piece 5f, cb_*: then the arrays per contact have the room of the near pairs).
struct ContactWorld {
    int* cI; int* cJ; float* nx; float* ny; float* rr; float* lamTot; float* lamInit; float* lam;
    unsigned char* kind; unsigned char* bone; float* ax; float* ay; float* wi; float* wj; unsigned char* moved;
    const float* radius; const int* orgKey; const unsigned char* immune; unsigned char* kill;
    int* cnt; int* start; int* fill; int* list; float* frcX; float* frcY; float* frcW; float* frcS; int* rank;
    float* pressure; int* pressureN;
    float* boneM; float* boneCx; float* boneCy; float* boneI;
    unsigned long long* btKeys; int* btVals;
    int* btUsed; int* btUsedN;   // the slots taken since the last clear and their number (piece 20)
    const int* startDeep;
    // restitution (piece 5d): approach speeds of the build, the rounds, the impulses of the contacts, the bone sums
    float* vn; int* minPending; int* rsPend; float* rsP; float* rsNx; float* rsNy; unsigned char* rsFlag;
    int* rsList; float* rsX; float* rsY; float* rsT; unsigned char* boneTouched; int* rsHits;
    // the bone entries for rs_bones (piece 18): the bone of each entry, their number, per bone - its first and last entry
    int* rsKey; int* rsN; int* rsFirst; int* rsLast;
    // fixed contacts (piece 5j): the list of the stops (contacts with an immovable end, in contact order) and its count, the
    // stops of a soft cell this sweep (its mass is split between them); for their restitution - the stops that pushed, the
    // impulse, the normal and the ends of each (bits: 1 - pushes, 2 - end i a bone, 4 - end j a bone)
    int* fxList; int* fxCount; int* fxZ; int* fx2List; float* fxP; float* fxNx; float* fxNy; unsigned char* fxFlag;
    // build of the list (piece 5f): the near pairs of the broad phase, the rest records of the cells (RestPairs; spacing -
    // the pair stops at the rest distance), per pair - touching, its contact distance and the place of its contact, the
    // number of contacts
    const int* nearA; const int* nearB; const int* nearRestSlot;
    const int* restStart; const int* restOther; const float* restDist; const unsigned char* restSpacing;
    int* cbFlag; float* cbRR; int* cbStart; int* cbCount;
    // CCD (piece 5g): the contour cells in their order; per cell - the time of impact, the island tree, the mark "deep from
    // the start"; the hit cells in contour order; per bone - its time of impact, its representative cell, the order of
    // the hit bones; the island sums; the state (any impact, clamped cells, hit cells, hit bones)
    const int* verts; float* toi; int* ccdParent; unsigned char* deep; int* hitList; float* boneT; int* boneRep;
    int* boneHit; float* islM; float* islX; float* islY; int* ccdState;
    // the parallel finish (piece 18): per bone - its first hit cell (place in the hit list); per hit cell - the root of its
    // island; per island root - its first and last hit cell
    int* boneFirst; int* hitRoot; int* islFirst; int* islLast;
    // pierce search (piece 5h): the contour edges of each cell ([bndStart, bndEnd) in bndOther, the inner vertex bndOpp),
    // the movable contour cells, the bounds of the search (kept between substeps), the touch groups and the cells without
    // contacts; per pair - the number and the place of its pierced edges; the edges found; the list of the pierced edges;
    // the state (edges found, length of the list)
    const int* bndStart; const int* bndEnd; const int* bndOther; const int* bndOpp; const int* movers;
    float* pReach; float* pMove; const int* cellGroup; const unsigned char* noContact;
    int* pcCount; int* pcStart; int* pcFound; int* pierceA; int* pierceB; int* pierceState;
    // counts on the card (the tick chain): the contacts (the build writes them: cbCount), the near pairs (the pairs of the
    // broad phase) and the direction of the pass (ct_set_dir) - the kernels read them, the host does not; m and nearN
    // below are the room
    const int* mCount; const int* nearCount; int* dir;
    // the tile sums of the multi-block scans (scan_tiles, tick.cuh)
    int* scanPart;
    // ---- ints
    int m; int backwards; int killOn; int bonesOn; int pressureOn; int startDeepN; int btMask; int nb;
    int nearN; int restOn; int orgOn; int rampOn; int vertCount;
    int pierceOn; int boundsNow; int moverN; int groupOn; int noContactOn; int pierceN0; int pcCap;
    // ---- floats
    float killDepth; float minBoneArm2; float cap; float omegaPair; float compliance; float h; float restitution;
    float ccdCore; float ccdGate; float minMove;
};

__constant__ ContactWorld C;

// Grid-stride over [0, count): a kernel of the tick chain runs on a modest fixed grid (CudaSubstep.GRID_CAP blocks) and each
// thread takes its elements up to the count on the card - a launch costs the same whatever the room. Each element on its
// own, as one thread per element did: the same arithmetic, the same results.
#define GRID_EACH(var, count) for (int var = blockIdx.x * blockDim.x + threadIdx.x, var##End = (count); var < var##End; var += gridDim.x * blockDim.x)

// The counts of the contacts, of the near pairs and the direction of the pass, read on the card.
__device__ __forceinline__ int ctM() { return *C.mCount; }
__device__ __forceinline__ int ctNear() { return *C.nearCount; }
__device__ __forceinline__ bool ctBack() { return *C.dir != 0; }

// The broad phase of the contacts (piece 5i): its own PairWorld P, reads W.
#include "pairs.cuh"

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
    D.eventsOn = EV.on; D.eventCap = EV.cap; D.events = EV.events; D.eventCount = EV.eventCount;
    D.conEdge = EV.conEdge; D.conOfEdge = EV.conOfEdge; D.conNext = EV.conNext;
    D.edgeTriStart = EV.edgeTriStart; D.edgeTris = EV.edgeTris;
    // The kill writes the same arrays the stages read as const (they live on the card between uploads).
    D.conDeadW = (unsigned char*)W.conDead; D.triAliveW = (unsigned char*)W.triAliveById; D.plasticGone = EV.plasticGone;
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
    for (int g = W.areaGroup[b]; g < W.areaGroupEnd[b]; g++) {
        areaStep(v, W.areaItems, W.areaGroupStart[g], W.areaGroupStart[g + 1], A, W.err);
        __syncthreads();
    }
}

template <class V>
__device__ __forceinline__ void stepsBends(const V& v, int b) {
    const BendData B = bendData();
    for (int g = W.bendGroup[b]; g < W.bendGroupEnd[b]; g++) {
        bendStep(v, W.bendItems, W.bendGroupStart[g], W.bendGroupStart[g + 1], B);
        __syncthreads();
    }
}

template <class V>
__device__ __forceinline__ void stepsFlaps(const V& v, int b) {
    const FlapData F = flapData();
    for (int g = W.flapGroup[b]; g < W.flapGroupEnd[b]; g++) {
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
    int count = W.limEnd[b] - at;
    bool collect = false;
    if (stage == STAGE_LIMITS_EARLY) collect = true;
    else if (stage == STAGE_LIMITS_LATE) {
        if (W.maxlenEarly) { items = W.nearItems + at; count = W.nearCount[b]; }
        else collect = true;
    }
    return limitPass(v, items, count, collect, W.nearItems + at, W.nearCount + b, dirty, D, W.capHits, W.eventAt + b, S,
                     W.err);
}

// Shared scratch of the limit passes and the bones, declared in every kernel that runs the stages. The two never run at
// the same time (stage() puts a barrier before each), so they share one piece of shared memory (piece 19): 16.5 KB
// instead of 23. On a big world the block pass is bound by how many blocks fit on an SM at once - shared memory: 29.8 KB
// a block let 3 in, 23.1 KB lets 4 (RTX 5070, 100 KB a SM, 1 KB of it reserved per block; 28.11).
struct Scratch { LimitScratch lim; BoneScratch bone; };
// limits: hi2, lo2, max, restL (floats), vi, vj (ints), first, stop, nearBase, then flags and bits (bytes)
#define LIM_SCRATCH_WORDS (6 * MAX_THREADS + 3 + (2 * MAX_THREADS + 3) / 4)
// bones: idx (ints), w, qx, qy, x, y, dx, dy (floats), vals (9), partial (per warp), skip
#define BONE_SCRATCH_WORDS (8 * BONE_CAP + 9 + MAX_THREADS / 32 + 1)
#define STAGE_SCRATCH_WORDS (LIM_SCRATCH_WORDS > BONE_SCRATCH_WORDS ? LIM_SCRATCH_WORDS : BONE_SCRATCH_WORDS)

__device__ __forceinline__ Scratch stageScratch(int* s) {
    float* f = reinterpret_cast<float*>(s);
    unsigned char* bytes = reinterpret_cast<unsigned char*>(s + 6 * MAX_THREADS + 3);
    Scratch S;
    S.lim.hi2 = f; S.lim.lo2 = f + MAX_THREADS; S.lim.max = f + 2 * MAX_THREADS; S.lim.restL = f + 3 * MAX_THREADS;
    S.lim.vi = s + 4 * MAX_THREADS; S.lim.vj = s + 5 * MAX_THREADS;
    S.lim.first = s + 6 * MAX_THREADS; S.lim.stop = s + 6 * MAX_THREADS + 1; S.lim.nearBase = s + 6 * MAX_THREADS + 2;
    S.lim.flags = bytes; S.lim.bits = bytes + MAX_THREADS;
    S.bone.idx = s; S.bone.w = f + BONE_CAP; S.bone.qx = f + 2 * BONE_CAP; S.bone.qy = f + 3 * BONE_CAP;
    S.bone.x = f + 4 * BONE_CAP; S.bone.y = f + 5 * BONE_CAP; S.bone.dx = f + 6 * BONE_CAP; S.bone.dy = f + 7 * BONE_CAP;
    S.bone.vals = f + 8 * BONE_CAP; S.bone.partial = f + 8 * BONE_CAP + 9; S.bone.skip = s + 8 * BONE_CAP + 9 + MAX_THREADS / 32;
    return S;
}

#define STAGE_SCRATCH                                                                                      \
    __shared__ int stageWords[STAGE_SCRATCH_WORDS];                                                        \
    const Scratch S = stageScratch(stageWords);

// One stage of bucket b; false - a topology event stopped the bucket.
template <class V>
__device__ __forceinline__ bool stage(const V& v, int b, int which, bool backwards, unsigned char* dirty, const Scratch& S) {
    switch (which) {
        case STAGE_LINKS: {
            const LinkData L = linkData();
            linkSteps(v, W.linkGroup, W.linkGroupEnd, W.linkGroupStart, W.linkItems, b, backwards, L, W.err);
            return true;
        }
        case STAGE_FLAPS: stepsFlaps(v, b); return true;
        case STAGE_AREAS: if (W.areasOn) stepsAreas(v, b); return true;
        case STAGE_BENDS: if (W.bendOn) stepsBends(v, b); return true;
        case STAGE_BONES: {
            const BoneData B = boneData();
            __syncthreads(); // the scratch of the bones is the scratch of the limits: the last limit pass is read out
            bonesCoop(v, W.boneList, W.boneStart[b], W.boneEnd[b], B, S.bone);
            return true;
        }
        case STAGE_LIMITS_EARLY: case STAGE_LIMITS_LATE: case STAGE_LIMITS_GLOBAL:
            __syncthreads(); // ... and the bones are done with it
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
    HALT_GUARD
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
    HALT_GUARD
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
    HALT_GUARD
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
    HALT_GUARD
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
        } else if (W.touched[i]) {
            // A particle of the contacts: only the snapshot now, the rest after the restitution (finishVelocityTouched).
            if (V.tmOn) { V.beforeX[i] = V.vx[i]; V.beforeY[i] = V.vy[i]; }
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
// the external impulse for the momentum accounting, the speed cap - in this order. [onlyTouched] - finishVelocityTouched
// after the fast pass: the same for the particles of the contacts only (never on the last substep - no medium).
extern "C" __global__ void velocity_end(int last, int onlyTouched) {
    HALT_GUARD
    const VelData V = velData();
    const int i = blockIdx.x * blockDim.x + threadIdx.x;
    int peak = -1, hits = 0;
    if (i < W.n && W.awake[i] && (!onlyTouched || W.touched[i])) {
        if (V.inContact[i] && V.vy[i] > 0.0f) V.vy[i] = __fmul_rn(V.vy[i], V.groundRestitution);
        if (last && W.mediumOn) {
            const float d = W.dragScale[i];
            float k = W.keep;
            if (d != 1.0f) {   // mediumKeep: 1 - mediumDrag * hTick * d, not below 0
                k = __fsub_rn(1.0f, __fmul_rn(W.dragHTick, d));
                if (k < 0.0f) k = 0.0f;
            }
            V.vx[i] = __fmul_rn(V.vx[i], k); V.vy[i] = __fmul_rn(V.vy[i], k);
            // Match velocityAfterRange: extra drag acts on the mean velocity over the tick.
            if (k < W.keep) {
                const float extra = __fsub_rn(W.keep, k);
                V.vx[i] = __fadd_rn(V.vx[i], __fmul_rn(extra, W.jitterX[i]));
                V.vy[i] = __fadd_rn(V.vy[i], __fmul_rn(extra, W.jitterY[i]));
            }
        }
        if (V.tmOn) momentumExternal(i, V);
        if (V.clampOn) clampOne(i, V, &peak, &hits);
    }
    warpStats(peak, hits, W.peakSpeed2, W.speedCapHits);
}

// applyViscosity: the links of each awake bucket in the list order (not the colors: so goes viscousLinksOf), in steps of
// that order; blocks ([seams] = 0), then seams. Velocities stay in global memory: once a tick.
extern "C" __global__ void viscosity_pass(int seams) {
    HALT_GUARD
    const int b = seams ? W.seam + blockIdx.x : blockIdx.x;
    if (!W.active[b]) return;
    ViscData D;
    D.conA = W.conA; D.conB = W.conB; D.conDead = W.conDead; D.invMass = W.invMass; D.px = W.px; D.py = W.py;
    D.vx = W.vx; D.vy = W.vy; D.k = W.viscK;
    for (int g = W.viscGroup[b]; g < W.viscGroupEnd[b]; g++) {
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
    HALT_GUARD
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
    HALT_GUARD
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
    HALT_GUARD
    const int o = blockIdx.x * blockDim.x + threadIdx.x;
    if (o >= W.organismCount) return;
    float drift = 0.0f, ax = 0.0f, ay = 0.0f;
    for (int p = W.orgPairStart[o]; p < W.orgPairEnd[o]; p++) {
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
    HALT_GUARD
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
    for (int s = W.edgeGroup[b]; s < W.edgeGroupEnd[b]; s++) {
        dragEdgeStep(v, W.edgeItems, W.edgeGroupStart[s], W.edgeGroupStart[s + 1], D);
        __syncthreads();
    }
    for (int q = threadIdx.x; q < count; q += blockDim.x) { W.vx[first + q] = svx[q]; W.vy[first + q] = svy[q]; }
}

// The contour edges of every seam bucket (after all blocks: their particles are paid), on global memory.
extern "C" __global__ void drag_edges_seams() {
    HALT_GUARD
    const int b = W.seam + blockIdx.x;
    if (!W.dragOn || !W.active[b]) return;
    const EdgeGlobal v = {W.px, W.py, W.vx, W.vy};
    const EdgeData D = edgeData();
    for (int s = W.edgeGroup[b]; s < W.edgeGroupEnd[b]; s++) {
        dragEdgeStep(v, W.edgeItems, W.edgeGroupStart[s], W.edgeGroupStart[s + 1], D);
        __syncthreads();
    }
}

// ---------------------------------------------------------------- momentum accounting of the tick (piece 3)
//
// Groups at the start of the tick are the organisms: the live awake particles of organism o, root - the smallest of them
// (first[o]); a dead cell is a group by itself (TickMomentum.beginGroups). The contacts of the substeps merge groups
// (momentum_note, piece 5e). The group sums go by the chunks of the sums (PassChunks), as the GroupSums of a Kotlin chunk:
// in a chunk the particles of a group add up in index order, the partial sums of the chunks - in chunk order.

// One thread per organism: first[o] - its smallest live awake particle (-1 - none), as beginGroups finds it going over the
// awake spans in order; the pairs of the organism lie in chunk order, so the first one met is the smallest.
extern "C" __global__ void momentum_first() {
    HALT_GUARD
    const int o = blockIdx.x * blockDim.x + threadIdx.x;
    if (o >= W.organismCount) return;
    int first = -1;
    for (int p = W.orgPairStart[o]; p < W.orgPairEnd[o] && first < 0; p++) {
        for (int i = W.pairFrom[p]; i < W.pairTo[p]; i++) {
            if (W.organismOf[i] == o && !W.outside[i]) { first = i; break; }
        }
    }
    W.orgFirst[o] = first;
}

// One thread per awake particle: its group (beginGroups: a live particle of an organism hangs under its first, others are
// roots of their own) and its targets (beginTargets).
extern "C" __global__ void momentum_begin() {
    HALT_GUARD
    const int i = blockIdx.x * blockDim.x + threadIdx.x;
    if (i >= W.n || !W.awake[i]) return;
    const int o = W.organismOf[i];
    W.parent[i] = (o >= 0 && !W.outside[i]) ? W.orgFirst[o] : i;
    beginTargets(i, W.px, W.py, W.vx, W.vy, W.invMass, W.targetX, W.targetY, W.targetL, W.blocked);
}

// Particles of a chunk per round of its sums in shared memory: 6 sums x 256 doubles = 12 KB.
#define MOM_SEG 256
// The longest chunk of the sums: PASS_CHUNK (PassChunks.kt), never longer by construction.
#define MOM_CHUNK 1024

// The parent of x read past the L1 cache: the unions of momentum_note hook roots from many SMs at once, and an L1 line of
// this SM could keep an old parent - a failed CAS would then repeat on the same stale root forever.
__device__ __forceinline__ int momParent(const int* parent, int x) { return ((const volatile int*)parent)[x]; }

__device__ __forceinline__ int momRoot(const int* parent, int x) {
    int p = momParent(parent, x);
    while (p != x) { x = p; p = momParent(parent, x); }
    return x;
}

// TickMomentum.union without a lock: the larger root hangs under the smaller one (atomicCAS on the root's own entry), so a
// parent is never larger than its child, and the root of a group is its smallest particle whatever the order of the
// unions - the groups and roots of Kotlin, whose organism level (orgParent, then mergeOrgGroups) ends in the same
// components. A failed CAS means the root got a parent meanwhile: go on from above it.
__device__ void momUnite(int* parent, int a, int b) {
    a = momRoot(parent, a); b = momRoot(parent, b);
    while (a != b) {
        if (a > b) { const int t = a; a = b; b = t; }
        const int old = atomicCAS(parent + b, b, a);
        if (old == b) return;
        a = momRoot(parent, a); b = momRoot(parent, old);
    }
}

// TickMomentum.noteContacts, one thread per contact of the substep (piece 5e): a touch of an immovable particle (no mass:
// asleep, dead, fixed) blocks both groups; otherwise the touch merges the groups - of the organisms when both particles
// belong to organisms with a group this tick (unionOrg: a dead cell stays alone, its touch merges its organism), of the
// particles else. The groups do not depend on the order of the contacts, the blocking neither.
__device__ __forceinline__ void momNotePair(int i, int j) {
    if (W.invMass[i] <= 0.0f || W.invMass[j] <= 0.0f) { W.blocked[i] = 1; W.blocked[j] = 1; return; }
    const int oi = W.organismOf[i], oj = W.organismOf[j];
    if (oi >= 0 && oj >= 0 && W.orgFirst[oi] >= 0 && W.orgFirst[oj] >= 0) {
        if (oi != oj) momUnite(W.parent, W.orgFirst[oi], W.orgFirst[oj]);
    } else momUnite(W.parent, i, j);
}

__device__ __forceinline__ void momentum_note_one(int c) {
    momNotePair(C.cI[c], C.cJ[c]);
}

// ---------------------------------------------------------------- joints (piece 6)
//
// The temporary links between particles of different bodies (sticky: BodyState.solveJoints), the active ones of the tick
// (prepareJoints) in their order: a soft XPBD distance constraint each, one after another - a joint sees the positions the
// joints before it left (Gauss-Seidel), so one thread goes through them all (they are units to hundreds). A joint stretched
// over tear x its rest length breaks: it is marked dead and goes to the list of the torn in order (freeJoint - the host
// frees their slots in that order). noteJointsMomentum: at the start of the tick a live joint merges the groups of its ends
// as a contact does (momentum_note).
struct JointWorld {
    const int* a; const int* b; const float* rest; const float* compliance; unsigned char* live; int* torn; int* state;
    // ---- ints
    int n;
    // ---- floats
    float tear;
};

__constant__ JointWorld J;

extern "C" __global__ void joint_solve() {
    HALT_GUARD
    if (blockIdx.x != 0 || threadIdx.x != 0) return;
    const float inv = __fdiv_rn(1.0f, __fmul_rn(W.h, W.h));
    for (int q = 0; q < J.n; q++) {
        if (!J.live[q]) continue;
        const int i = J.a[q], j = J.b[q];
        const float wi = W.invMass[i], wj = W.invMass[j];
        const float w = __fadd_rn(wi, wj);
        if (w == 0.0f) continue;
        float dx = __fsub_rn(W.px[i], W.px[j]), dy = __fsub_rn(W.py[i], W.py[j]);
        const float len = __fsqrt_rn(__fadd_rn(__fmul_rn(dx, dx), __fmul_rn(dy, dy)));
        const float rest = J.rest[q];
        if (len > __fmul_rn(J.tear, rest)) { J.live[q] = 0; J.torn[J.state[0]++] = q; continue; }
        if (len < 1e-12f) continue;
        dx = __fdiv_rn(dx, len); dy = __fdiv_rn(dy, len);
        const float dL = __fdiv_rn(-__fsub_rn(len, rest), __fadd_rn(w, __fmul_rn(J.compliance[q], inv)));
        const float sx = __fmul_rn(dx, dL), sy = __fmul_rn(dy, dL);
        W.px[i] = __fadd_rn(W.px[i], __fmul_rn(sx, wi)); W.py[i] = __fadd_rn(W.py[i], __fmul_rn(sy, wi));
        W.px[j] = __fsub_rn(W.px[j], __fmul_rn(sx, wj)); W.py[j] = __fsub_rn(W.py[j], __fmul_rn(sy, wj));
    }
}

extern "C" __global__ void joint_note() {
    HALT_GUARD
    const int q = blockIdx.x * blockDim.x + threadIdx.x;
    if (q >= J.n || !J.live[q]) return;
    momNotePair(J.a[q], J.b[q]);
}

// Layout check of JointWorld (CudaSubstep.joints), as world_probe.
extern "C" __global__ void joint_probe(long long* out) {
    out[0] = (long long)J.a;
    out[1] = (long long)J.state;
    out[2] = J.n;
    out[3] = J.n;
    out[4] = __float_as_int(J.tear);
    out[5] = __float_as_int(J.tear);
    out[6] = (long long)sizeof(JointWorld);
}

// flattenGroups for awake particle i, in phase 0 of momentum_chunks by the block of its chunk (the chunks cover the awake
// particles; a launch of its own cost 0.010 ms): parent[i] - the root of its group (the organism merges are in the particle
// tree already: momentum_note makes them there at once); the last particle of every group for momentum_merge (groupLast,
// back to -1 in momentum_apply). A chain read while other blocks rewrite their links still ends at the same root: they
// write only the true root (flattenRange).
__device__ __forceinline__ int flattenOne(int i) {
    int r = i;
    while (W.parent[r] != r) r = W.parent[r];
    W.parent[i] = r;
    atomicMax(W.groupLast + r, i);
    return r;
}

// The sums of one chunk of the sums (PassChunks), one CUDA block per chunk - the GroupSums of a Kotlin chunk: [phase] 0 -
// the six sums of momentumRange per group of the chunk, 1 - the inertia sum of inertiaRange about the centre of the group.
//  1. The keys (root, particle) of the chunk in shared memory (in phase 0 the block finds the roots of its particles right
//     there: flattenOne), sorted (bitonic) when they are not in order already: the particles of a group stand together,
//     in index order - the order of the Kotlin chunk. In order they come when the groups of the chunk do not interleave
//     (organisms in their arenas, no dead cell inside): then no sort.
//  2. Runs - the groups of the chunk, ascending by root; run r keeps its sums at slot chunkFrom + r (chunkRuns - their
//     number), so the merge finds a group in a chunk by binary search. runOf - the run of every sorted position.
//  3. Rounds of MOM_SEG sorted positions: all threads put the terms into shared memory, then the lanes of warp 0 add them
//     up, a chain (run, sum) from +0.0 in sorted order. Lanes of one warp, not warps: a consumer card has a couple of
//     double units per SM, and the six chains of piece 3 in six warps queued for them - 0.090 ms a tick against 0.045 in
//     the lanes of one warp (~100 cycles an addition). A run going on into the next round passes its sums over (carry,
//     two buffers by round parity: the run that ends a round and the run that starts it may be different chains).
// A member that is not summed (blocked or without mass in phase 0, without mass in phase 1) adds +0.0, the identity here:
// a sum that starts at +0.0 never becomes -0.0 in round-to-nearest (pairParticle in drag.cuh). In phase 0 such a member
// blocks its group: the flag goes to its run (runOf) and the merge sets it on the root, so the terms read the flags of
// before the pass - as Kotlin in one thread, where the root of a group (its smallest particle) comes before its members.
// The inertia of phase 1 takes the first sum of the slot: the merge of phase 0 has used the momentum sums by then.
// Cost (RTX 5070, 20 thousand particles; the machine busy, +-5%): phase 0 with the roots 0.059 ms, phase 1 0.054-0.057, the
// whole cancel 0.140 ms against 0.105 with the pairs "chunk x organism" of piece 3 (0.044-0.046 a phase, organism groups
// only). Without the check "keys in order" the sort ran always: 0.061-0.064 a phase; the roots in a launch of their own
// cost 0.010 more. The blocking flag read in the chain loop, without unrolling, made no difference.
extern "C" __global__ void momentum_chunks(int phase) {
    HALT_GUARD
    __shared__ unsigned long long key[MOM_CHUNK];
    __shared__ int runStart[MOM_CHUNK + 1];
    __shared__ short runOf[MOM_CHUNK];
    __shared__ unsigned char runFlag[MOM_CHUNK];
    __shared__ double q[6][MOM_SEG + 1];
    __shared__ double carry[2][6];
    __shared__ int runCount;
    const int k = blockIdx.x;
    const int from = W.chunkFrom[k];
    const int len = W.chunkTo[k] - from;
    if (len > MOM_CHUNK) { if (threadIdx.x == 0) atomicOr(W.err, ERR_CHUNK_TOO_LONG); return; }
    int size = 1;
    while (size < len) size <<= 1;
    for (int t = threadIdx.x; t < size; t += blockDim.x) {
        unsigned long long kt = ~0ULL;
        if (t < len) {
            const int i = from + t;
            kt = ((unsigned long long)(unsigned)(phase == 0 ? flattenOne(i) : W.parent[i]) << 32) | (unsigned)i;
        }
        key[t] = kt;
        runFlag[t] = 0;
    }
    __syncthreads();
    int ordered = 1;
    for (int t = threadIdx.x; t + 1 < len; t += blockDim.x) if (key[t] > key[t + 1]) ordered = 0;
    if (!__syncthreads_and(ordered)) for (int s = 2; s <= size; s <<= 1) {
        for (int j = s >> 1; j > 0; j >>= 1) {
            for (int t = threadIdx.x; t < size; t += blockDim.x) {
                const int u = t ^ j;
                if (u > t) {
                    const unsigned long long a = key[t], b = key[u];
                    if ((a > b) == ((t & s) == 0)) { key[t] = b; key[u] = a; }
                }
            }
            __syncthreads();
        }
    }
    const int lane = threadIdx.x;
    if (threadIdx.x < 32) {
        int count = 0;
        for (int base = 0; base < len; base += 32) {
            const int s = base + lane;
            const bool start = s < len && (s == 0 || (key[s] >> 32) != (key[s - 1] >> 32));
            const unsigned mask = __ballot_sync(0xffffffffu, start);
            // the run of position s: the starts up to s and at s, less one ((2 << 31) - 1 wraps to all lanes)
            const int r = count + __popc(mask & ((2u << lane) - 1u)) - 1;
            if (s < len) runOf[s] = (short)r;
            if (start) {
                runStart[r] = s;
                if (phase == 0) W.runRoot[from + r] = (int)(key[s] >> 32);
            }
            count += __popc(mask);
        }
        if (lane == 0) {
            runCount = count; runStart[count] = len;
            if (phase == 0) W.chunkRuns[k] = count;
        }
    }
    __syncthreads();
    const int runs = runCount;
    const int chains = phase == 0 ? 6 : 1;
    for (int seg = 0, round = 0; seg < len; seg += MOM_SEG, round++) {
        const int L = min(MOM_SEG, len - seg);
        for (int t = threadIdx.x; t < L; t += blockDim.x) {
            const unsigned long long kk = key[seg + t];
            const int i = (int)(unsigned)kk;
            const float w = W.invMass[i];
            double v[6] = {0.0, 0.0, 0.0, 0.0, 0.0, 0.0};
            if (phase == 0) {
                if (W.blocked[i] || w <= 0.0f) runFlag[runOf[seg + t]] = 1;
                else momentumTerms(i, w, W.px, W.py, W.vx, W.vy, W.targetX, W.targetY, W.targetL, v);
            } else if (!(w <= 0.0f)) {
                const int g = (int)(kk >> 32);
                v[0] = inertiaTerm(W.px[i], W.py[i], w, W.tmCx[g], W.tmCy[g]);
            }
            for (int c = 0; c < chains; c++) q[c][t] = v[c];
        }
        __syncthreads();
        if (threadIdx.x < 32) {
            const int rA = runOf[seg], rB = runOf[seg + L - 1];
            const int in = round & 1, out = in ^ 1;
            for (int x = lane; x < (rB - rA + 1) * chains; x += 32) {
                const int r = rA + x / chains, c = x % chains;
                const int s0 = runStart[r], s1 = runStart[r + 1];
                double acc = s0 < seg ? carry[in][c] : 0.0;
                const double* qc = q[c];
                const int b = max(s0, seg) - seg, e = min(s1, seg + L) - seg;
#pragma unroll 8
                for (int s = b; s < e; s++) acc = __dadd_rn(acc, qc[s]);
                if (s1 <= seg + L) W.runSum[6 * (from + r) + c] = acc; else carry[out][c] = acc;
            }
        }
        __syncthreads();
    }
    if (phase == 0) for (int r = threadIdx.x; r < runs; r += blockDim.x) W.runBlocked[from + r] = runFlag[r];
}

// The chunk of awake particle i: the last chunk starting at or before it (the chunks cover the awake particles in order).
__device__ __forceinline__ int chunkAt(int i) {
    int lo = 0, hi = W.chunkCount - 1;
    while (lo < hi) {
        const int mid = (lo + hi + 1) >> 1;
        if (W.chunkFrom[mid] <= i) lo = mid; else hi = mid - 1;
    }
    return lo;
}

// The merge of the chunk sums, one thread per awake particle that is the root of a group: [phase] 0 - mergeMomentum (the
// run sums of the group added in chunk order to the zeros of clearRange), the blocking of its runs, centreRange; 1 -
// mergeInertia, spinRange. The runs of a group lie in the chunks from the one of its root (its smallest particle) to the
// one of its last particle (groupLast); in each a binary search over the roots of the runs finds it or not.
extern "C" __global__ void momentum_merge(int phase) {
    HALT_GUARD
    const int g = blockIdx.x * blockDim.x + threadIdx.x;
    if (g >= W.n || !W.awake[g] || W.parent[g] != g) return;
    const int kLast = chunkAt(W.groupLast[g]);
    double s[6] = {0.0, 0.0, 0.0, 0.0, 0.0, 0.0};
    int blocked = 0;
    for (int k = chunkAt(g); k <= kLast; k++) {
        const int from = W.chunkFrom[k];
        int lo = 0, hi = W.chunkRuns[k] - 1, slot = -1;
        while (lo <= hi) {
            const int mid = (lo + hi) >> 1;
            const int root = W.runRoot[from + mid];
            if (root == g) { slot = from + mid; break; }
            if (root < g) lo = mid + 1; else hi = mid - 1;
        }
        if (slot < 0) continue;
        if (phase == 0) {
            for (int c = 0; c < 6; c++) s[c] = __dadd_rn(s[c], W.runSum[6 * slot + c]);
            blocked |= W.runBlocked[slot];
        } else s[0] = __dadd_rn(s[0], W.runSum[6 * slot]);
    }
    if (phase == 0) {
        if (blocked) W.blocked[g] = 1;
        groupCentre(s);
        W.tmMass[g] = s[0]; W.tmCx[g] = s[1]; W.tmCy[g] = s[2]; W.tmDx[g] = s[3]; W.tmDy[g] = s[4]; W.tmDl[g] = s[5];
    } else {
        W.tmInertia[g] = s[0];
        W.tmDl[g] = s[0] > __dmul_rn(W.tmMass[g], *W.minArm2) ? __ddiv_rn(W.tmDl[g], s[0]) : 0.0;
    }
}

// One thread per awake particle: applyRange (a particle of a group that is not blocked, with mass), then clampSpeed; the
// last particle of its group (if it is a root) back to -1 for the next tick.
extern "C" __global__ void momentum_apply() {
    HALT_GUARD
    const VelData V = velData();
    const int i = blockIdx.x * blockDim.x + threadIdx.x;
    int peak = -1, hits = 0;
    if (i < W.n && W.awake[i]) {
        const int g = W.parent[i];
        if (!(W.blocked[g] || W.invMass[i] <= 0.0f))
            applyCancel(i, W.vx, W.vy, W.px, W.py, W.tmDx[g], W.tmDy[g], W.tmDl[g], W.tmCx[g], W.tmCy[g]);
        if (V.clampOn) clampOne(i, V, &peak, &hits);
        W.groupLast[i] = -1;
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

// Start of substep [step] of [count], each entry on its own: updateMuscleScale (the muscle clusters), applyCellScaleLerp
// (cell scales of links and triangles), applyGrowthLerp (rest lengths and rest areas of the young tissue). Each writes its
// own entry of its own array, so the order between them does not matter. Grid-stride up to the longest list of this tick
// (TickInput, on the card): the tick graph launches it once for every tick, and one thread per link of the world - ~2
// million on a world of a million particles, almost all idle - cost 60 us a substep (piece 20, 28.11).
extern "C" __global__ void substep_lerps(int step, int count) {
    HALT_GUARD
    const bool last = step == count - 1;
    const float f = __fdiv_rn((float)(step + 1), (float)count);
    const int n = max(max(T.muscleN, T.scaleLinkN), max(max(T.scaleTriN, T.growLinkN), T.growTriN));
    GRID_EACH(k, n) {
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
}

// ---------------------------------------------------------------- orientation of the contour (piece 5a)

__device__ __forceinline__ OrientData orientData() {
    OrientData D;
    D.a = W.boundA; D.b = W.boundB; D.opp = W.boundOpp; D.orientation = W.orientation; D.boneOf = W.boneOf;
    D.bonesOn = W.orientBones; D.hits = W.orientHits;
    return D;
}

// Does a contour edge of bucket b want turning from the positions now (the test of orientStep, NaN included)? Only a turn
// moves particles, and only particles of the bucket's own edges, so without one the steps of the bucket change nothing: the
// block is neither loaded nor stored (piece 20; on a world of a million almost no block has a turn in a substep, and the
// steps cost a barrier each: orient_blocks 3.8 ms a tick, 28.11).
__device__ __forceinline__ bool orientAny(int b, const OrientData& D) {
    int any = 0;
    const int from = W.orientGroupStart[W.orientGroup[b]], to = W.orientGroupStart[W.orientGroupEnd[b]];
    for (int x = from + threadIdx.x; x < to && !any; x += blockDim.x) {
        const int k = W.orientItems[x];
        const int gc = D.opp[k];
        if (gc < 0) continue;
        const int ga = D.a[k], gb = D.b[k];
        const float area = __fsub_rn(__fmul_rn(__fsub_rn(W.px[gb], W.px[ga]), __fsub_rn(W.py[gc], W.py[ga])),
                                     __fmul_rn(__fsub_rn(W.py[gb], W.py[ga]), __fsub_rn(W.px[gc], W.px[ga])));
        if (!(__fmul_rn(area, (float)D.orientation[k]) >= 0.0f)) any = 1;
    }
    return __syncthreads_or(any) != 0;
}

// solveBoundaryOrientationStage over every awake solver block: the block's particles in shared memory, its contour edges in
// the dense order (edgesByBlocksSerial), in steps of that order.
extern "C" __global__ void orient_blocks() {
    HALT_GUARD
    __shared__ float sx[MAX_BLOCK];
    __shared__ float sy[MAX_BLOCK];
    __shared__ float sw[MAX_BLOCK];
    __shared__ unsigned char sdirty[MAX_BLOCK];
    const int b = blockIdx.x;
    if (!W.active[b]) return;
    if (!orientAny(b, orientData())) return;
    int first, count;
    if (!loadBlock(b, false, sx, sy, sw, sdirty, &first, &count)) return;
    const SharedView v = {sx, sy, sw, first};
    const OrientData D = orientData();
    for (int s = W.orientGroup[b]; s < W.orientGroupEnd[b]; s++) {
        orientStep(v, W.orientItems, W.orientGroupStart[s], W.orientGroupStart[s + 1], D);
        __syncthreads();
    }
    storeBlock(sx, sy, first, count);
}

// The same over every seam bucket (after the blocks), on global memory.
extern "C" __global__ void orient_seams() {
    HALT_GUARD
    const int b = W.seam + blockIdx.x;
    if (!W.active[b]) return;
    const OrientData D = orientData();
    if (!orientAny(b, D)) return;
    const GlobalView v = {W.px, W.py, W.invMass};
    for (int s = W.orientGroup[b]; s < W.orientGroupEnd[b]; s++) {
        orientStep(v, W.orientItems, W.orientGroupStart[s], W.orientGroupStart[s + 1], D);
        __syncthreads();
    }
}

// ---------------------------------------------------------------- contacts: the position pass (piece 5c)
//
// BoundaryContacts.solveContacts without the fixed contacts (their own passes - piece 5k), as ParallelContactSolve does it
// bit for bit: every contact from the state on entry (ct_solve), the forces summed on a particle in the order of the pass
// (ascending contact numbers, or descending when the pass goes backwards), capped per particle, the multiplier of a capped
// contact trimmed, the capped forces summed again in ascending order and applied; a bone takes the forces of its cells as
// one rigid body, in the order of their first touch.

// BoundaryContacts.boneIdx: the rigid bone of particle i for the contacts, or -1.
__device__ __forceinline__ int ctBoneIdx(int i) {
    if (!C.bonesOn) return -1;
    const int b = W.boneOf[i];
    if (b < 0 || b >= C.nb || C.boneM[b] <= 0.0f) return -1;
    return b;
}

// boneTouchKey: bone b and the neighbour of particle [other] - its bone, all the fixed ones at once, or its organism.
__device__ __forceinline__ unsigned long long ctBoneKey(int b, int other) {
    const int ob = ctBoneIdx(other);
    const int partner = ob >= 0 ? ob : (W.invMass[other] <= 0.0f ? -2 : -3 - C.orgKey[other]);
    return ((unsigned long long)(unsigned)b << 32) | (unsigned long long)(unsigned)partner;
}

#define BT_EMPTY 0xFFFFFFFFFFFFFFFFull

__device__ __forceinline__ int ctBtHash(unsigned long long key) {
    return (int)((key * 0x9E3779B97F4A7C15ull) >> 40) & C.btMask;
}

// The counts are sums: the order of the increments does not matter.
// The table is sized by the bone cells (CudaSubstep.contactUpload); a full table - the flag ERR_BT_ROOM, not an endless probe.
__device__ __forceinline__ void ctBtBump(unsigned long long key) {
    int h = ctBtHash(key);
    for (int probe = 0; probe <= C.btMask; probe++) {
        const unsigned long long prev = atomicCAS(&C.btKeys[h], BT_EMPTY, key);
        if (prev == BT_EMPTY) C.btUsed[atomicAdd(C.btUsedN, 1)] = h; // a new key: its slot goes to the list for ct_bt_clear
        if (prev == BT_EMPTY || prev == key) { atomicAdd(&C.btVals[h], 1); return; }
        h = (h + 1) & C.btMask;
    }
    atomicOr(W.err, ERR_BT_ROOM);
}

__device__ __forceinline__ int ctBtCount(unsigned long long key) {
    int h = ctBtHash(key);
    for (int probe = 0; probe <= C.btMask; probe++) {
        const unsigned long long k = C.btKeys[h];
        if (k == key) return C.btVals[h];
        if (k == BT_EMPTY) return 0;
        h = (h + 1) & C.btMask;
    }
    return 0; // full table: ERR_BT_ROOM is set by the bump that did not fit
}

// effInvMassSplit: the inverse mass of i along the normal - of its whole bone with the turn, split between the touches of the
// bone with the same neighbour.
__device__ __forceinline__ float ctInvMassSplit(int i, int other, float nx, float ny) {
    if (!C.bonesOn) return W.invMass[i];
    const int b = W.boneOf[i];
    if (b < 0 || b >= C.nb || C.boneM[b] <= 0.0f) return W.invMass[i];
    const float rx = __fsub_rn(W.px[i], C.boneCx[b]), ry = __fsub_rn(W.py[i], C.boneCy[b]);
    const float rn = __fsub_rn(__fmul_rn(rx, ny), __fmul_rn(ry, nx));
    const float rot = C.boneI[b] > __fmul_rn(C.boneM[b], C.minBoneArm2) ? __fdiv_rn(__fmul_rn(rn, rn), C.boneI[b]) : 0.0f;
    const int z = ctBtCount(ctBoneKey(b, other));
    const float base = __fadd_rn(__fdiv_rn(1.0f, C.boneM[b]), rot);
    return z > 1 ? __fmul_rn(base, (float)z) : base;
}

__device__ __forceinline__ void ctKill(int i, int j) {
    if (C.immune[i] || C.immune[j]) return; // killImmune
    if (ctBoneIdx(i) < 0) C.kill[i] = 1;
    if (ctBoneIdx(j) < 0) C.kill[j] = 1;
}

// Per particle: the lists of this pass are empty, nobody is killed yet, nobody touched by the contacts of the velocities.
extern "C" __global__ void ct_clear() {
    HALT_GUARD
    const int i = blockIdx.x * blockDim.x + threadIdx.x;
    if (i >= W.n) return;
    C.cnt[i] = 0; C.fill[i] = 0; C.kill[i] = 0; W.touched[i] = 0;
}

// updateBone for every bone: mass, centre and moment of its enabled cells, sums in member order (a bone without mass keeps
// its old centre, as there). A warp per bone (one warp per CUDA block, bones grid-stride): the lanes read 32 members at a
// time and work out each member's terms, then every lane adds the terms up in member order (shuffles) - the same sums in
// the same order as one thread walking the members. That thread waited on memory at every member: 210 us a launch on 256
// creatures packed in one world (28.11), the time of the largest bone.
extern "C" __global__ void ct_bones() {
    HALT_GUARD
    const int lane = threadIdx.x;
    // updateBones does nothing without contacts and cells deep from the start (ccdState[4]): the centres stay as they were.
    if (ctM() == 0 && C.ccdState[4] == 0) return;
    for (int b = blockIdx.x; b < C.nb; b += gridDim.x) {
        const int q0 = W.memberStart[b], q1 = W.memberStart[b + 1];
        float m = 0.0f, cx = 0.0f, cy = 0.0f;
        for (int base = q0; base < q1; base += 32) {
            const int q = base + lane;
            int on = 0;
            float w = 0.0f, wx = 0.0f, wy = 0.0f;
            if (q < q1) {
                const int k = W.members[q];
                if (!(W.invMass[k] <= 0.0f || W.boneOf[k] != b)) {
                    on = 1;
                    w = __fdiv_rn(1.0f, W.invMass[k]); wx = __fmul_rn(w, W.px[k]); wy = __fmul_rn(w, W.py[k]);
                }
            }
            const int n = min(32, q1 - base);
            for (int j = 0; j < n; j++) {
                const int onJ = __shfl_sync(0xffffffffu, on, j);
                const float wJ = __shfl_sync(0xffffffffu, w, j), xJ = __shfl_sync(0xffffffffu, wx, j);
                const float yJ = __shfl_sync(0xffffffffu, wy, j);
                if (onJ) { m = __fadd_rn(m, wJ); cx = __fadd_rn(cx, xJ); cy = __fadd_rn(cy, yJ); }
            }
        }
        if (lane == 0) C.boneM[b] = m;
        if (m <= 0.0f) { if (lane == 0) C.boneI[b] = 0.0f; continue; }
        cx = __fdiv_rn(cx, m); cy = __fdiv_rn(cy, m);
        if (lane == 0) { C.boneCx[b] = cx; C.boneCy[b] = cy; }
        float inert = 0.0f;
        for (int base = q0; base < q1; base += 32) {
            const int q = base + lane;
            int on = 0;
            float t = 0.0f;
            if (q < q1) {
                const int k = W.members[q];
                if (!(W.invMass[k] <= 0.0f || W.boneOf[k] != b)) {
                    on = 1;
                    const float rx = __fsub_rn(W.px[k], cx), ry = __fsub_rn(W.py[k], cy);
                    t = __fdiv_rn(__fadd_rn(__fmul_rn(rx, rx), __fmul_rn(ry, ry)), W.invMass[k]);
                }
            }
            const int n = min(32, q1 - base);
            for (int j = 0; j < n; j++) {
                const int onJ = __shfl_sync(0xffffffffu, on, j);
                const float tJ = __shfl_sync(0xffffffffu, t, j);
                if (onJ) inert = __fadd_rn(inert, tJ);
            }
        }
        if (lane == 0) C.boneI[b] = inert;
    }
}

// The table empty again, one block: only the slots taken since the last clear (the table is filled empty at the upload).
// Before: every slot every substep - on a world of a million the table has millions of slots for a few thousand keys
// (ct_bt_clear 1.4 ms a tick, piece 20, 28.11). The keys and counts after a clear are the same as after clearing everything.
extern "C" __global__ void ct_bt_clear() {
    HALT_GUARD
    const int n = *C.btUsedN;
    for (int k = threadIdx.x; k < n; k += blockDim.x) { const int s = C.btUsed[k]; C.btKeys[s] = BT_EMPTY; C.btVals[s] = 0; }
    __syncthreads();
    if (threadIdx.x == 0) *C.btUsedN = 0;
}

// countBoneContacts: the overlapped contacts with a bone cell, by pairs "bone - neighbour".
__device__ __forceinline__ void ct_bt_count_one(int c) {
    if (!C.bone[c]) return;
    const int i = C.cI[c], j = C.cJ[c];
    const float dx = __fsub_rn(W.px[i], W.px[j]), dy = __fsub_rn(W.py[i], W.py[j]);
    const float rr = C.rr[c];
    if (__fadd_rn(__fmul_rn(dx, dx), __fmul_rn(dy, dy)) >= __fmul_rn(rr, rr)) return;
    const int bi = ctBoneIdx(i), bj = ctBoneIdx(j);
    if (bi >= 0) ctBtBump(ctBoneKey(bi, j));
    if (bj >= 0) ctBtBump(ctBoneKey(bj, i));
}

// The cells deep in another one already at the start of the substep (startDeep): a bone cell survives.
extern "C" __global__ void ct_start_deep() {
    HALT_GUARD
    const int k = blockIdx.x * blockDim.x + threadIdx.x;
    if (k >= C.startDeepN) return;
    const int v = C.startDeep[k];
    if (ctBoneIdx(v) < 0) C.kill[v] = 1;
}

// solveContactPair for the general pass (XPBD, without the fixed contacts): the contact from the state on entry, its own
// fields only.
__device__ __forceinline__ void ct_solve_one(int c) {
    const int i = C.cI[c], j = C.cJ[c];
    const float dx = __fsub_rn(W.px[i], W.px[j]), dy = __fsub_rn(W.py[i], W.py[j]);
    const float d = __fsqrt_rn(__fadd_rn(__fmul_rn(dx, dx), __fmul_rn(dy, dy)));
    const float rr = C.rr[c];
    float nx, ny, cc;
    if (d < 1e-12f) { nx = C.nx[c]; ny = C.ny[c]; cc = -rr; }
    else { nx = __fdiv_rn(dx, d); ny = __fdiv_rn(dy, d); cc = __fsub_rn(d, rr); }
    C.nx[c] = nx; C.ny[c] = ny; C.lam[c] = 0.0f; C.ax[c] = 0.0f; C.ay[c] = 0.0f; C.moved[c] = 0;
    // The pair has parted: the accumulated multiplier goes to zero.
    if (cc >= 0.0f) { C.lamTot[c] = 0.0f; C.lamInit[c] = 0.0f; return; }
    const unsigned char kind = C.kind[c];
    if (kind == KIND_FIXED || kind == KIND_PUSHED) return; // the fixed contacts have their own passes
    const float wi = ctInvMassSplit(i, j, nx, ny), wj = ctInvMassSplit(j, i, nx, ny);
    const float w = __fadd_rn(wi, wj);
    if (w <= 0.0f) return;
    if (C.killOn && d < __fmul_rn(C.killDepth, fmaxf(C.radius[i], C.radius[j]))) ctKill(i, j);
    const float alphaT = C.omegaPair > 0.0f ? __fdiv_rn(w, __fmul_rn(C.omegaPair, C.omegaPair))
                                            : __fdiv_rn(C.compliance, __fmul_rn(C.h, C.h));
    float l = C.lamTot[c];
    if (C.lamInit[c] < 0.0f) {
        // The ceiling: what is carried over is no more than the overlap now holds.
        const float capL = __fdiv_rn(-cc, alphaT);
        if (l > capL) l = capL;
        C.lamInit[c] = l;
    }
    float dLam = __fdiv_rn(__fsub_rn(-cc, __fmul_rn(alphaT, l)), __fadd_rn(w, alphaT));
    // The floor: only the push of this substep may be taken back.
    const float floorL = C.lamInit[c];
    if (__fadd_rn(l, dLam) < floorL) dLam = __fsub_rn(floorL, l);
    l = __fadd_rn(l, dLam);
    C.lamTot[c] = l;
    C.lam[c] = dLam > 0.0f ? dLam : 0.0f;
    if (dLam == 0.0f) return;
    if (dLam > 0.0f && kind == KIND_OWN) C.kind[c] = KIND_OWN_PUSHED;
    C.ax[c] = __fmul_rn(dLam, nx); C.ay[c] = __fmul_rn(dLam, ny);
    C.wi[c] = wi; C.wj[c] = wj;
    // solveContactPair returned true: addForce on both ends, even when dLam * n rounded to zero (its inverse mass and its
    // place in the first-touch order count).
    C.moved[c] = 1;
}

__device__ __forceinline__ bool ctHasForce(int c) { return C.ax[c] != 0.0f || C.ay[c] != 0.0f; }

// A sweep of the fixed contacts ([fixedPass] 1) with no stop in the list (fx_list): every kernel of the sweep returns at
// once - Kotlin does no sweep then, and the lists of the general pass stay as they are.
__device__ __forceinline__ bool fxIdle(int fixedPass) { return fixedPass && C.fxCount[0] == 0; }

// The lists of the particles: counts (any order: sums), offsets (ct_scan), entries (ct_fill), then each list sorted. In a
// list - the contacts that moved (addForce), the second sum skips those whose force is zero (applyForces).
__device__ __forceinline__ void ct_count_one(int c) {
    if (!C.moved[c]) return;
    atomicAdd(&C.cnt[C.cI[c]], 1); atomicAdd(&C.cnt[C.cJ[c]], 1);
}

// Exclusive prefix sum of cnt into start[0..n], one block (1024 threads): integer sums, any order.
extern "C" __global__ void ct_scan(int fixedPass) {
    HALT_GUARD
    if (fxIdle(fixedPass)) return;
    __shared__ int part[1024];
    const int n = W.n, t = threadIdx.x, T = blockDim.x;
    const int per = (n + T - 1) / T;
    const int from = min(t * per, n), to = min(from + per, n);
    int s = 0;
    for (int i = from; i < to; i++) s += C.cnt[i];
    part[t] = s;
    __syncthreads();
    for (int off = 1; off < T; off <<= 1) {
        const int v = t >= off ? part[t - off] : 0;
        __syncthreads();
        part[t] += v;
        __syncthreads();
    }
    int run = t > 0 ? part[t - 1] : 0;
    for (int i = from; i < to; i++) { C.start[i] = run; run += C.cnt[i]; }
    if (t == T - 1) C.start[n] = part[T - 1];
}

__device__ __forceinline__ void ct_fill_one(int c) {
    if (!C.moved[c]) return;
    const int i = C.cI[c], j = C.cJ[c];
    C.list[C.start[i] + atomicAdd(&C.fill[i], 1)] = c;
    C.list[C.start[j] + atomicAdd(&C.fill[j], 1)] = c;
}

// Per particle with forces: its list sorted ascending (the fill went in any order), the forces summed in the order of the pass
// (addForce: from zero, the largest inverse mass), the rank of the first touch (the frcList order of one thread: 2 * position
// in the pass, +1 for the second end) and the share left by the ceiling (the first two steps of applyForces). [fixedPass] 1 -
// a sweep of the fixed contacts (solveFixedContacts): their list goes in ascending contact order, never backwards.
__device__ __forceinline__ void ct_accumulate_one(int k, int fixedPass) {
    if (C.cnt[k] == 0) return;
    const bool back = ctBack() && !fixedPass;
    const int s0 = C.start[k], s1 = C.start[k + 1];
    for (int q = s0 + 1; q < s1; q++) {
        const int c = C.list[q];
        int r = q - 1;
        while (r >= s0 && C.list[r] > c) { C.list[r + 1] = C.list[r]; r--; }
        C.list[r + 1] = c;
    }
    float fx = 0.0f, fy = 0.0f, fw = 0.0f;
    int rank = -1;
    for (int t = 0; t < s1 - s0; t++) {
        const int c = C.list[back ? s1 - 1 - t : s0 + t];
        const bool first = C.cI[c] == k;
        const float ax = first ? C.ax[c] : -C.ax[c], ay = first ? C.ay[c] : -C.ay[c];
        const float w = first ? C.wi[c] : C.wj[c];
        if (rank < 0) rank = (back ? ctM() - 1 - c : c) * 2 + (first ? 0 : 1);
        fx = __fadd_rn(fx, ax); fy = __fadd_rn(fy, ay);
        if (w > fw) fw = w;
    }
    float s = 1.0f;
    if (fw > 0.0f) {
        const float d2 = __fmul_rn(__fmul_rn(__fadd_rn(__fmul_rn(fx, fx), __fmul_rn(fy, fy)), fw), fw);
        if (d2 > __fmul_rn(C.cap, C.cap)) s = __fdiv_rn(C.cap, __fsqrt_rn(d2));
    }
    C.frcS[k] = s; C.rank[k] = rank;
}

// The multiplier of a contact the ceiling trimmed: otherwise the next pass counts work that was not done.
__device__ __forceinline__ void ct_cap_one(int c) {
    // Only the contacts that moved in this pass (in the general pass a force implies it; in a sweep of the fixed contacts
    // the others keep the forces of the general pass, which applyForces of that sweep does not see).
    if (!C.moved[c] || !ctHasForce(c)) return;
    const float si = C.frcS[C.cI[c]], sj = C.frcS[C.cJ[c]];
    const float s = si < sj ? si : sj;
    if (s < 1.0f) {
        const float ax = C.ax[c], ay = C.ay[c];
        C.lamTot[c] = __fsub_rn(C.lamTot[c], __fmul_rn(__fsub_rn(1.0f, s), __fadd_rn(__fmul_rn(ax, C.nx[c]), __fmul_rn(ay, C.ny[c]))));
        C.lam[c] = __fmul_rn(C.lam[c], s);
    }
}

// Per particle with forces: the capped forces summed in ascending contact order, the contact pressure, then the move of a
// soft particle; a bone cell keeps its force for ct_rigid (the last two steps of applyForces).
__device__ __forceinline__ void ct_apply_one(int k) {
    if (C.cnt[k] == 0) return;
    float fx = 0.0f, fy = 0.0f;
    float pr = C.pressureOn ? C.pressure[k] : 0.0f;
    int pn = C.pressureOn ? C.pressureN[k] : 0;
    const float wk = W.invMass[k];
    for (int q = C.start[k]; q < C.start[k + 1]; q++) {
        const int c = C.list[q];
        if (!ctHasForce(c)) continue;
        const float si = C.frcS[C.cI[c]], sj = C.frcS[C.cJ[c]];
        const float s = si < sj ? si : sj;
        if (s <= 0.0f) continue;
        const float ax = C.ax[c], ay = C.ay[c];
        if (C.cI[c] == k) { fx = __fadd_rn(fx, __fmul_rn(ax, s)); fy = __fadd_rn(fy, __fmul_rn(ay, s)); }
        else { fx = __fsub_rn(fx, __fmul_rn(ax, s)); fy = __fsub_rn(fy, __fmul_rn(ay, s)); }
        if (C.pressureOn) {
            const float push = __fmul_rn(__fsqrt_rn(__fadd_rn(__fmul_rn(ax, ax), __fmul_rn(ay, ay))), s);
            pr = __fadd_rn(pr, __fmul_rn(push, wk));
            pn++;
        }
    }
    if (C.pressureOn) { C.pressure[k] = pr; C.pressureN[k] = pn; }
    C.frcX[k] = fx; C.frcY[k] = fy;
    if (fx == 0.0f && fy == 0.0f) return;
    if (ctBoneIdx(k) >= 0) return; // the whole bone moves in ct_rigid
    W.px[k] = __fadd_rn(W.px[k], __fmul_rn(wk, fx));
    W.py[k] = __fadd_rn(W.py[k], __fmul_rn(wk, fy));
}

// How many touched cells of one bone ct_rigid lists in shared memory (more - lane 0 walks the members for each rank).
#define RIGID_TOUCHED 128

// The force of touched cell [i] of a bone into its sums: shift ([x], [y]) and torque about the centre ([cx], [cy]).
__device__ __forceinline__ void rigidAdd(int i, float cx, float cy, float& x, float& y, float& torque) {
    const float jx = C.frcX[i], jy = C.frcY[i];
    const float rx = __fsub_rn(W.px[i], cx), ry = __fsub_rn(W.py[i], cy);
    x = __fadd_rn(x, jx); y = __fadd_rn(y, jy);
    torque = __fadd_rn(torque, __fsub_rn(__fmul_rn(rx, jy), __fmul_rn(ry, jx)));
}

// RigidContactBatch: per bone, the forces of its touched cells in the order of their first touch (frcList), then the rigid
// move of all its cells - the shift and the turn by StrictMath sin/cos (fdlibm), the centre follows the shift.
//
// One block of 32 (a warp) per bone, the bones by block stride: the whole warp walks the members (the touched ones into a
// shared list), lane 0 sorts them by rank (unique - the order of the first touch) and sums in that order (the arithmetic of
// one thread), then all lanes move the members (each on its own). One thread per bone walked its members alone at ~9%
// occupancy: ~1.8 ms a substep on a world of a million (28.11). More touched cells than the list holds: lane 0 walks the
// members for each next rank, as before.
extern "C" __global__ void ct_rigid(int fixedPass) {
    HALT_GUARD
    __shared__ int tIdx[RIGID_TOUCHED], tRank[RIGID_TOUCHED];
    __shared__ int tn, sMove;
    __shared__ float sTx, sTy, sSn, sCm1;
    if (fxIdle(fixedPass)) return;
    const int lane = threadIdx.x;
    for (int b = blockIdx.x; b < C.nb; b += gridDim.x) {
        if (C.boneM[b] <= 0.0f) continue;
        const int q0 = W.memberStart[b], q1 = W.memberStart[b + 1];
        const float cx = C.boneCx[b], cy = C.boneCy[b];
        if (lane == 0) tn = 0;
        __syncthreads();
        for (int q = q0 + lane; q < q1; q += blockDim.x) {
            const int i = W.members[q];
            if (W.boneOf[i] != b || C.cnt[i] == 0 || (C.frcX[i] == 0.0f && C.frcY[i] == 0.0f)) continue;
            const int slot = atomicAdd(&tn, 1);
            if (slot < RIGID_TOUCHED) { tIdx[slot] = i; tRank[slot] = C.rank[i]; }
        }
        __syncthreads();
        if (lane == 0) {
            float x = 0.0f, y = 0.0f, torque = 0.0f;
            const int count = tn;
            if (count <= RIGID_TOUCHED) {
                for (int k = 1; k < count; k++) {
                    const int r = tRank[k], i = tIdx[k];
                    int p = k;
                    while (p > 0 && tRank[p - 1] > r) { tRank[p] = tRank[p - 1]; tIdx[p] = tIdx[p - 1]; p--; }
                    tRank[p] = r; tIdx[p] = i;
                }
                for (int k = 0; k < count; k++) rigidAdd(tIdx[k], cx, cy, x, y, torque);
            } else {
                int lastRank = -1;
                while (true) {
                    int next = -1, nextRank = 0x7fffffff;
                    for (int q = q0; q < q1; q++) {
                        const int i = W.members[q];
                        if (W.boneOf[i] != b || C.cnt[i] == 0 || (C.frcX[i] == 0.0f && C.frcY[i] == 0.0f)) continue;
                        const int r = C.rank[i];
                        if (r > lastRank && r < nextRank) { nextRank = r; next = i; }
                    }
                    if (next < 0) break;
                    lastRank = nextRank;
                    rigidAdd(next, cx, cy, x, y, torque);
                }
            }
            sMove = 0;
            if (!(x == 0.0f && y == 0.0f && torque == 0.0f)) {
                const float mass = C.boneM[b], inertia = C.boneI[b];
                const float tx = __fdiv_rn(x, mass), ty = __fdiv_rn(y, mass);
                const float angle = inertia > __fmul_rn(mass, C.minBoneArm2) ? __fdiv_rn(torque, inertia) : 0.0f;
                const double a = (double)angle;
                if (!fdlibmSmall(a)) atomicOr(W.err, ERR_BIG_ANGLE);
                else {
                    sTx = tx; sTy = ty;
                    sSn = __double2float_rn(fdlibmKernelSin(a));
                    sCm1 = __fsub_rn(__double2float_rn(fdlibmKernelCos(a)), 1.0f);
                    sMove = 1;
                }
            }
        }
        __syncthreads();
        if (sMove) {
            const float tx = sTx, ty = sTy, sn = sSn, cm1 = sCm1;
            for (int q = q0 + lane; q < q1; q += blockDim.x) {
                const int i = W.members[q];
                if (W.invMass[i] <= 0.0f) continue;
                const float rx = __fsub_rn(W.px[i], cx), ry = __fsub_rn(W.py[i], cy);
                W.px[i] = __fadd_rn(W.px[i], __fsub_rn(__fadd_rn(tx, __fmul_rn(cm1, rx)), __fmul_rn(sn, ry)));
                W.py[i] = __fadd_rn(W.py[i], __fadd_rn(__fadd_rn(ty, __fmul_rn(sn, rx)), __fmul_rn(cm1, ry)));
            }
            if (lane == 0) { C.boneCx[b] = __fadd_rn(cx, tx); C.boneCy[b] = __fadd_rn(cy, ty); }
        }
        __syncthreads();
    }
}

// fdlibm sin and cos of the angles in[0..n) (|x| <= pi/4) into out[2k], out[2k + 1]: the check against StrictMath.
extern "C" __global__ void fdlibm_probe(const double* in, double* out, int n) {
    const int k = blockIdx.x * blockDim.x + threadIdx.x;
    if (k >= n) return;
    out[2 * k] = fdlibmKernelSin(in[k]); out[2 * k + 1] = fdlibmKernelCos(in[k]);
}

// ---------------------------------------------------------------- contacts: the fixed ones (piece 5j)
//
// solveFixedContacts: the contacts with an immovable end (terrain, a wall, a dead or asleep cell) after the general pass,
// in their own sweeps (FIXED_CONTACT_SWEEPS): the overlap taken almost whole (FIXED_CONTACT_OMEGA), the mass of a soft cell
// split between its stops (z - how many of its stops overlap in this sweep, counted with the arithmetic of the solve), the
// forces summed and capped as in the general pass (ct_count .. ct_rigid over the contacts moved in the sweep, in ascending
// order). Kotlin stops when a sweep moved nothing; the card runs all sweeps: a sweep after that writes what it wrote before
// (the same positions, the same multipliers), so the result is the same. fixedRestitution: the stops that pushed leave
// with the separation speed due, in Jacobi sweeps (all from the velocities of the sweep start), see fx_restitution.

#define FIXED_SWEEPS 4       // BoundaryContacts.FIXED_CONTACT_SWEEPS
#define FIXED_OMEGA 8.0f     // BoundaryContacts.FIXED_CONTACT_OMEGA

// The stops of the substep: the contacts of kind KIND_FIXED after the general pass, in contact order (one block).
extern "C" __global__ void fx_list() {
    HALT_GUARD
    __shared__ int part[1024];
    const int m = ctM(), t = threadIdx.x, T = blockDim.x;
    const int per = (m + T - 1) / T;
    const int from = min(t * per, m), to = min(from + per, m);
    int s = 0;
    for (int c = from; c < to; c++) s += C.kind[c] == KIND_FIXED ? 1 : 0;
    part[t] = s;
    __syncthreads();
    for (int off = 1; off < T; off <<= 1) {
        const int v = t >= off ? part[t - off] : 0;
        __syncthreads();
        part[t] += v;
        __syncthreads();
    }
    int at = t > 0 ? part[t - 1] : 0;
    for (int c = from; c < to; c++) if (C.kind[c] == KIND_FIXED) C.fxList[at++] = c;
    if (t == T - 1) { C.fxCount[0] = part[T - 1]; C.fxCount[1] = 0; }
}

// Before a sweep: no particle lists, no contact moved (the others keep their forces of the general pass, not seen here).
extern "C" __global__ void fx_sweep_clear() {
    HALT_GUARD
    if (fxIdle(1)) return;
    GRID_EACH(k, W.n) { C.cnt[k] = 0; C.fill[k] = 0; }
    GRID_EACH(k, ctM()) C.moved[k] = 0;
}

// bumpZ: the stops of a soft cell overlapping now ([count] 0 - cleared, 1 - counted).
__device__ __forceinline__ void fx_z_one(int k, int count) {
    const int c = C.fxList[k];
    const int i = C.cI[c], j = C.cJ[c];
    if (!count) { C.fxZ[i] = 0; C.fxZ[j] = 0; return; }
    const float dx = __fsub_rn(W.px[i], W.px[j]), dy = __fsub_rn(W.py[i], W.py[j]);
    const float d = __fsqrt_rn(__fadd_rn(__fmul_rn(dx, dx), __fmul_rn(dy, dy)));
    const float cc = d < 1e-12f ? -C.rr[c] : __fsub_rn(d, C.rr[c]);
    if (cc >= 0.0f) return;
    if (ctBoneIdx(i) < 0) atomicAdd(&C.fxZ[i], 1);
    if (ctBoneIdx(j) < 0) atomicAdd(&C.fxZ[j], 1);
}

__device__ __forceinline__ float fxZOf(int i) { const int z = C.fxZ[i]; return (float)(z < 1 ? 1 : z); }

// solveContactPair for a stop in sweep [sweep]: as ct_solve, with the mass of a soft end split between its stops, the
// stiffness of a stop and the death check on the first sweep only (later sweeps push the same pair apart).
__device__ __forceinline__ void fx_solve_one(int k, int sweep) {
    const int c = C.fxList[k];
    const int i = C.cI[c], j = C.cJ[c];
    const float dx = __fsub_rn(W.px[i], W.px[j]), dy = __fsub_rn(W.py[i], W.py[j]);
    const float d = __fsqrt_rn(__fadd_rn(__fmul_rn(dx, dx), __fmul_rn(dy, dy)));
    const float rr = C.rr[c];
    float nx, ny, cc;
    if (d < 1e-12f) { nx = C.nx[c]; ny = C.ny[c]; cc = -rr; }
    else { nx = __fdiv_rn(dx, d); ny = __fdiv_rn(dy, d); cc = __fsub_rn(d, rr); }
    C.nx[c] = nx; C.ny[c] = ny; C.lam[c] = 0.0f; C.ax[c] = 0.0f; C.ay[c] = 0.0f;
    if (cc >= 0.0f) { C.lamTot[c] = 0.0f; C.lamInit[c] = 0.0f; return; }
    float wi = ctInvMassSplit(i, j, nx, ny), wj = ctInvMassSplit(j, i, nx, ny);
    if (ctBoneIdx(i) < 0) wi = __fmul_rn(wi, fxZOf(i));
    if (ctBoneIdx(j) < 0) wj = __fmul_rn(wj, fxZOf(j));
    const float w = __fadd_rn(wi, wj);
    if (w <= 0.0f) return;
    if (C.killOn && sweep == 0 && d < __fmul_rn(C.killDepth, fmaxf(C.radius[i], C.radius[j]))) ctKill(i, j);
    const float alphaT = __fdiv_rn(w, __fmul_rn(FIXED_OMEGA, FIXED_OMEGA));
    float l = C.lamTot[c];
    if (C.lamInit[c] < 0.0f) {
        const float capL = __fdiv_rn(-cc, alphaT);
        if (l > capL) l = capL;
        C.lamInit[c] = l;
    }
    float dLam = __fdiv_rn(__fsub_rn(-cc, __fmul_rn(alphaT, l)), __fadd_rn(w, alphaT));
    const float floorL = C.lamInit[c];
    if (__fadd_rn(l, dLam) < floorL) dLam = __fsub_rn(floorL, l);
    l = __fadd_rn(l, dLam);
    C.lamTot[c] = l;
    C.lam[c] = dLam > 0.0f ? dLam : 0.0f;
    if (dLam == 0.0f) return;
    if (dLam > 0.0f) C.kind[c] = KIND_PUSHED;
    C.ax[c] = __fmul_rn(dLam, nx); C.ay[c] = __fmul_rn(dLam, ny);
    C.wi[c] = wi; C.wj[c] = wj;
    C.moved[c] = 1;
}

// fixedRestitution in one block: the stops that pushed (in list order), then FIXED_SWEEPS Jacobi sweeps - every stop from
// the velocities of the sweep start: the normal along the centres within 60 degrees of the remembered one, the mass of a soft
// end split between all its listed stops, the separation speed due; a soft cell takes the impulses of its stops summed in
// list order (end i, then end j of each), a bone - all its impulses in list order as one rigid velocity. Kotlin stops when a
// sweep changes nothing; a sweep after that changes nothing either, so the card runs all of them.
extern "C" __global__ void fx_restitution() {
    HALT_GUARD
    __shared__ int part[1024];
    __shared__ int m2;
    const int m = C.fxCount[0], t = threadIdx.x, T = blockDim.x;
    {
        const int per = (m + T - 1) / T;
        const int from = min(t * per, m), to = min(from + per, m);
        int s = 0;
        for (int k = from; k < to; k++) s += C.kind[C.fxList[k]] == KIND_PUSHED ? 1 : 0;
        part[t] = s;
        __syncthreads();
        for (int off = 1; off < T; off <<= 1) {
            const int v = t >= off ? part[t - off] : 0;
            __syncthreads();
            part[t] += v;
            __syncthreads();
        }
        int at = t > 0 ? part[t - 1] : 0;
        for (int k = from; k < to; k++) { const int c = C.fxList[k]; if (C.kind[c] == KIND_PUSHED) C.fx2List[at++] = c; }
        if (t == T - 1) { m2 = part[T - 1]; C.fxCount[1] = part[T - 1]; }
        __syncthreads();
    }
    const int n2 = m2;
    if (n2 == 0) return;
    for (int sweep = 0; sweep < FIXED_SWEEPS; sweep++) {
        for (int k = t; k < n2; k += T) { const int c = C.fx2List[k]; C.fxZ[C.cI[c]] = 0; C.fxZ[C.cJ[c]] = 0; }
        for (int b = t; b < C.nb; b += T) { C.rsX[b] = 0.0f; C.rsY[b] = 0.0f; C.rsT[b] = 0.0f; }
        __syncthreads();
        for (int k = t; k < n2; k += T) {
            const int c = C.fx2List[k];
            if (ctBoneIdx(C.cI[c]) < 0) atomicAdd(&C.fxZ[C.cI[c]], 1);
            if (ctBoneIdx(C.cJ[c]) < 0) atomicAdd(&C.fxZ[C.cJ[c]], 1);
        }
        __syncthreads();
        for (int k = t; k < n2; k += T) {
            const int c = C.fx2List[k];
            const int i = C.cI[c], j = C.cJ[c];
            C.fxFlag[k] = 0;
            float nx = __fsub_rn(W.px[i], W.px[j]), ny = __fsub_rn(W.py[i], W.py[j]);
            const float nl = __fsqrt_rn(__fadd_rn(__fmul_rn(nx, nx), __fmul_rn(ny, ny)));
            if (nl > 1e-12f && __fadd_rn(__fmul_rn(nx, C.nx[c]), __fmul_rn(ny, C.ny[c])) > __fmul_rn(0.5f, nl)) {
                nx = __fdiv_rn(nx, nl); ny = __fdiv_rn(ny, nl);
            } else { nx = C.nx[c]; ny = C.ny[c]; }
            float wi = ctInvMassSplit(i, j, nx, ny), wj = ctInvMassSplit(j, i, nx, ny);
            if (ctBoneIdx(i) < 0) wi = __fmul_rn(wi, fxZOf(i));
            if (ctBoneIdx(j) < 0) wj = __fmul_rn(wj, fxZOf(j));
            const float w = __fadd_rn(wi, wj);
            if (w <= 0.0f) continue;
            const float approach = C.vn[c];
            const float vn = __fadd_rn(__fmul_rn(__fsub_rn(W.vx[i], W.vx[j]), nx), __fmul_rn(__fsub_rn(W.vy[i], W.vy[j]), ny));
            const float dvn = __fsub_rn(approach < 0.0f ? __fmul_rn(-C.restitution, approach) : approach, vn);
            if (dvn == 0.0f) continue;
            C.fxP[k] = __fdiv_rn(dvn, w); C.fxNx[k] = nx; C.fxNy[k] = ny;
            C.fxFlag[k] = 1 | (ctBoneIdx(i) >= 0 ? 2 : 0) | (ctBoneIdx(j) >= 0 ? 4 : 0);
        }
        __syncthreads();
        // A soft cell: its impulses summed in list order (addForce of end i, then of end j), by the thread of its first one.
        for (int k = t; k < n2; k += T) {
            if (!(C.fxFlag[k] & 1)) continue;
            const int c = C.fx2List[k];
            for (int e = 0; e < 2; e++) {
                if (C.fxFlag[k] & (e == 0 ? 2 : 4)) continue;
                const int v = e == 0 ? C.cI[c] : C.cJ[c];
                bool earlier = false;
                for (int q = 0; q < k && !earlier; q++) {
                    if (!(C.fxFlag[q] & 1)) continue;
                    const int cq = C.fx2List[q];
                    earlier = (C.cI[cq] == v && !(C.fxFlag[q] & 2)) || (C.cJ[cq] == v && !(C.fxFlag[q] & 4));
                }
                if (earlier || (e == 1 && C.cI[c] == v && !(C.fxFlag[k] & 2))) continue;
                float fx = 0.0f, fy = 0.0f;
                const float wv = W.invMass[v];
                for (int q = k; q < n2; q++) {
                    if (!(C.fxFlag[q] & 1)) continue;
                    const int cq = C.fx2List[q];
                    const float p = C.fxP[q];
                    if (C.cI[cq] == v && !(C.fxFlag[q] & 2)) {
                        fx = __fadd_rn(fx, __fmul_rn(__fmul_rn(p, C.fxNx[q]), wv)); fy = __fadd_rn(fy, __fmul_rn(__fmul_rn(p, C.fxNy[q]), wv));
                    }
                    if (C.cJ[cq] == v && !(C.fxFlag[q] & 4)) {
                        fx = __fadd_rn(fx, __fmul_rn(__fmul_rn(-p, C.fxNx[q]), wv)); fy = __fadd_rn(fy, __fmul_rn(__fmul_rn(-p, C.fxNy[q]), wv));
                    }
                }
                W.vx[v] = __fadd_rn(W.vx[v], fx); W.vy[v] = __fadd_rn(W.vy[v], fy);
            }
        }
        // The bones: all their impulses in list order (end i, then end j), one thread.
        if (t == 0) {
            for (int k = 0; k < n2; k++) {
                if (!(C.fxFlag[k] & 1)) continue;
                const int c = C.fx2List[k];
                for (int e = 0; e < 2; e++) {
                    if (!(C.fxFlag[k] & (e == 0 ? 2 : 4))) continue;
                    const int v = e == 0 ? C.cI[c] : C.cJ[c];
                    const int b = ctBoneIdx(v);
                    const float p = e == 0 ? C.fxP[k] : -C.fxP[k];
                    const float jx = __fmul_rn(p, C.fxNx[k]), jy = __fmul_rn(p, C.fxNy[k]);
                    const float rx = __fsub_rn(W.px[v], C.boneCx[b]), ry = __fsub_rn(W.py[v], C.boneCy[b]);
                    C.rsX[b] = __fadd_rn(C.rsX[b], jx); C.rsY[b] = __fadd_rn(C.rsY[b], jy);
                    C.rsT[b] = __fadd_rn(C.rsT[b], __fsub_rn(__fmul_rn(rx, jy), __fmul_rn(ry, jx)));
                }
            }
        }
        __syncthreads();
        for (int b = t; b < C.nb; b += T) {
            const float mass = C.boneM[b];
            const float x = C.rsX[b], y = C.rsY[b], torque = C.rsT[b];
            if (mass <= 0.0f || (x == 0.0f && y == 0.0f && torque == 0.0f)) continue;
            const float tx = __fdiv_rn(x, mass), ty = __fdiv_rn(y, mass);
            const float inertia = C.boneI[b];
            const float sn = inertia > __fmul_rn(mass, C.minBoneArm2) ? __fdiv_rn(torque, inertia) : 0.0f;
            const float cm1 = 0.0f; // RigidContactBatch with velocities: the same expression as rs_solve (signs of zero)
            const float cx = C.boneCx[b], cy = C.boneCy[b];
            for (int q = W.memberStart[b]; q < W.memberStart[b + 1]; q++) {
                const int i = W.members[q];
                if (W.invMass[i] <= 0.0f) continue;
                const float rx = __fsub_rn(W.px[i], cx), ry = __fsub_rn(W.py[i], cy);
                W.vx[i] = __fadd_rn(W.vx[i], __fsub_rn(__fadd_rn(tx, __fmul_rn(cm1, rx)), __fmul_rn(sn, ry)));
                W.vy[i] = __fadd_rn(W.vy[i], __fadd_rn(__fadd_rn(ty, __fmul_rn(sn, rx)), __fmul_rn(cm1, ry)));
            }
        }
        __syncthreads();
    }
}

// Layout check of ContactWorld (CudaSubstep.contactUpload), as world_probe.
extern "C" __global__ void contact_probe(long long* out) {
    out[0] = (long long)C.cI;
    out[1] = (long long)C.scanPart;
    out[2] = C.m;
    out[3] = C.pcCap;
    out[4] = __float_as_int(C.killDepth);
    out[5] = __float_as_int(C.minMove);
    out[6] = (long long)sizeof(ContactWorld);
}

// ---------------------------------------------------------------- contacts: CCD (piece 5g)
//
// BoundaryContacts.ccdClamp, before the build of the list. Every near pair in parallel (ccd_pairs): the mark "deep in the
// other one from the start of the substep" (startDeep: the position pass kills such a cell) and the time of the first
// impact along the relative path of the substep (from the start positions prevX, prevY); a pair with an impact unites its
// cells into an island (lock-free, as momentum_note: the islands do not depend on the order) and lowers their times. When
// there was an impact, the clamp (finishCcd) goes over the hit cells in contour order (ccd_list, then ccd_bones_first ...
// ccd_islands): the hit bones (each clamped whole at its first impact), every cell back to its time of impact, the momentum
// taken from an island given back evenly per mass. Its float sums go in the order of Kotlin - the soft cells in contour
// order, then the cells of the hit bones - per island; one thread over all the hits kept that order for free while impacts
// were rare (3 substeps of 3200 on 34 worms, 10.11), but a world of a million has impacts every substep (~1 ms a substep in
// one thread, 28.11), so a warp per island keeps it now (piece 18).

// A new CCD pass, one thread per contour cell and per bone: no impact, an island of its own, no mark, the bone not hit (no
// first hit cell, its time 1 - above every time of impact); thread 0 zeroes the state.
extern "C" __global__ void ccd_reset() {
    HALT_GUARD
    const int k = blockIdx.x * blockDim.x + threadIdx.x;
    if (k == 0) { C.ccdState[0] = 0; C.ccdState[1] = 0; C.ccdState[2] = 0; C.ccdState[3] = 0; C.ccdState[4] = 0; }
    if (k < C.vertCount) {
        const int v = C.verts[k];
        C.toi[v] = 1.0f; C.ccdParent[v] = v; C.deep[v] = 0;
    }
    if (k < C.nb) { C.boneRep[k] = -1; C.boneFirst[k] = 0x7fffffff; C.boneT[k] = 1.0f; }
}

// ccdPair for near pair p, the tests and the arithmetic of Kotlin in its order: the mark of a deep start, the skip of a
// pair too far for its path, the core already reached (the solver's job), parting pairs, the earlier root of the
// quadratic equation within the substep.
__device__ __forceinline__ void ccd_pairs_one(int p) {
    const int a = C.nearA[p], j = C.nearB[p];
    const float qax = W.prevX[a], qay = W.prevY[a], qjx = W.prevX[j], qjy = W.prevY[j];
    const float d0x = __fsub_rn(qax, qjx), d0y = __fsub_rn(qay, qjy);
    const float dvx = __fsub_rn(__fsub_rn(W.px[a], qax), __fsub_rn(W.px[j], qjx));
    const float dvy = __fsub_rn(__fsub_rn(W.py[a], qay), __fsub_rn(W.py[j], qjy));
    const float ra = C.radius[a], rj = C.radius[j];
    const float rc = __fmul_rn(C.ccdCore, __fadd_rn(ra, rj));
    const float d02 = __fadd_rn(__fmul_rn(d0x, d0x), __fmul_rn(d0y, d0y));
    if (C.killOn) {
        const float depth = __fmul_rn(C.killDepth, jmax(ra, rj));
        if (d02 < __fmul_rn(depth, depth) && __fadd_rn(W.invMass[a], W.invMass[j]) > 0.0f && !(C.immune[a] || C.immune[j])) {
            C.deep[a] = 1; C.deep[j] = 1; C.ccdState[4] = 1;
        }
    }
    const float move2 = __fadd_rn(__fmul_rn(dvx, dvx), __fmul_rn(dvy, dvy));
    const float gate = __fmul_rn(C.ccdGate, __fadd_rn(ra, rj));
    if (move2 <= __fmul_rn(gate, gate)) {
        if (d02 > __fmul_rn(4.0f, __fadd_rn(__fmul_rn(rc, rc), move2))) return;
        const float reach = __fadd_rn(rc, __fsqrt_rn(move2));
        if (d02 >= __fmul_rn(reach, reach)) return;
    }
    const float c = __fsub_rn(d02, __fmul_rn(rc, rc));
    if (c <= 0.0f) return;
    const float aa = __fadd_rn(__fmul_rn(dvx, dvx), __fmul_rn(dvy, dvy));
    if (aa < 1e-18f) return;
    const float bb = __fmul_rn(2.0f, __fadd_rn(__fmul_rn(d0x, dvx), __fmul_rn(d0y, dvy)));
    if (bb >= 0.0f) return;
    const float disc = __fsub_rn(__fmul_rn(bb, bb), __fmul_rn(__fmul_rn(4.0f, aa), c));
    if (disc < 0.0f) return;
    const float t = __fdiv_rn(__fsub_rn(-bb, __fsqrt_rn(disc)), __fmul_rn(2.0f, aa));
    if (t < 0.0f || t >= 1.0f) return;
    // A time in [0, 1) lowers the times of both cells: non-negative floats order as their bits. A NaN time (from a NaN
    // path) lowers nothing, as "t < toi" in Kotlin, but the pair still makes an island and starts the clamp.
    if (t < 1.0f) {
        atomicMin(reinterpret_cast<int*>(C.toi) + a, __float_as_int(t));
        atomicMin(reinterpret_cast<int*>(C.toi) + j, __float_as_int(t));
    }
    momUnite(C.ccdParent, a, j);
    C.ccdState[0] = 1;
}

// The hit cells (time of impact below 1) in contour order into hitList, their number into ccdState[2]: the flags
// (ccd_flags; none without an impact), their scan (gscan_*, the total into ccdState[2]), the writes at their places
// (ccd_write). Before: one block of 1024 threads over the whole contour - 0.5 ms a substep on a world of a million.
extern "C" __global__ void ccd_flags(int* flag) {
    HALT_GUARD
    const bool any = C.ccdState[0] != 0;
    GRID_EACH(k, C.vertCount) flag[k] = any && C.toi[C.verts[k]] < 1.0f ? 1 : 0;
}

extern "C" __global__ void ccd_write(const int* flag, const int* start) {
    HALT_GUARD
    GRID_EACH(k, C.vertCount) if (flag[k]) C.hitList[start[k]] = C.verts[k];
}

__device__ __forceinline__ int ccdRoot(int v) {
    while (C.ccdParent[v] != v) v = C.ccdParent[v];
    return v;
}

// finishCcd with gatherCcdBones in four passes over the hit cells (piece 18; before: ccd_finish, one thread over all the
// hits). Each cell is moved by one thread; only the float sums of an island need an order - the soft cells in contour
// order, then the cells of the hit bones (bones in the order of their first hit cell, cells in member order) - and one warp
// per island keeps it:
//  ccd_bones_first - per hit bone, its first hit cell (the smallest place in the hit list) and its time (the smallest time
//    of its hit cells: toi starts at 1 and only valid times lower it, so it is never NaN; -0 and +0 may come in another
//    order than in one thread, but only 1 - time is used, the same for both);
//  ccd_bones_unite - every other hit cell of a bone joins the island of the first one (momUnite: the islands and their
//    roots - the smallest cell - do not depend on the order of the unions; one thread linked the roots its own way, but a
//    root is only the key of the sums of an island and lives until the next CCD pass); the number of hit bones;
//  ccd_roots - per hit cell, the root of its island; per island, its first and last hit cell;
//  ccd_islands - a warp per island (the warp of its first hit cell): the soft cells back (contour order), then the cells of
//    its hit bones (at their first hit cells, in contour order), the sums from zero in that order; when the island took mass
//    (Kotlin: when anything was clamped and the island sum is above zero), its momentum back evenly per mass. The clamped
//    cells into ccdState[1], the hit bones into ccdState[3].

extern "C" __global__ void ccd_bones_first() {
    HALT_GUARD
    if (C.ccdState[0] == 0 || !C.bonesOn || C.nb <= 0) return;
    GRID_EACH(k, C.ccdState[2]) {
        const int v = C.hitList[k];
        const int b = W.boneOf[v];
        if (b < 0 || b >= C.nb) continue;
        atomicMin(&C.boneFirst[b], k);
        atomicMin(reinterpret_cast<int*>(C.boneT) + b, __float_as_int(C.toi[v]));
    }
}

extern "C" __global__ void ccd_bones_unite() {
    HALT_GUARD
    if (C.ccdState[0] == 0 || !C.bonesOn || C.nb <= 0) return;
    GRID_EACH(k, C.ccdState[2]) {
        const int v = C.hitList[k];
        const int b = W.boneOf[v];
        if (b < 0 || b >= C.nb) continue;
        const int first = C.boneFirst[b];
        if (first == k) { C.boneRep[b] = v; atomicAdd(&C.ccdState[3], 1); }
        else momUnite(C.ccdParent, v, C.hitList[first]);
    }
}

extern "C" __global__ void ccd_roots() {
    HALT_GUARD
    if (C.ccdState[0] == 0) return;
    GRID_EACH(k, C.ccdState[2]) {
        const int r = ccdRoot(C.hitList[k]);
        C.hitRoot[k] = r;
        atomicMin(&C.islFirst[r], k); atomicMax(&C.islLast[r], k);
    }
}

// ccdBack for one lane: the cell back by [back] of its path of the substep; true and its mass and moves (m, m ex, m ey)
// for the sums of the island when it has mass (a cell without mass moves, but adds nothing).
__device__ __forceinline__ bool ccdBackLane(int v, float back, float& m, float& mx, float& my) {
    const float ex = __fmul_rn(__fsub_rn(W.px[v], W.prevX[v]), back);
    const float ey = __fmul_rn(__fsub_rn(W.py[v], W.prevY[v]), back);
    W.px[v] = __fsub_rn(W.px[v], ex); W.py[v] = __fsub_rn(W.py[v], ey);
    const float w = W.invMass[v];
    if (w <= 0.0f) return false;
    m = __fdiv_rn(1.0f, w); mx = __fmul_rn(m, ex); my = __fmul_rn(m, ey);
    return true;
}

// The terms of the lanes in [mask] added to the island sums (sm, sx, sy) in lane order (every lane keeps the same sums).
__device__ __forceinline__ void ccdFold(unsigned mask, float m, float mx, float my, float& sm, float& sx, float& sy) {
    while (mask) {
        const int l = __ffs(mask) - 1;
        sm = __fadd_rn(sm, __shfl_sync(0xffffffffu, m, l));
        sx = __fadd_rn(sx, __shfl_sync(0xffffffffu, mx, l));
        sy = __fadd_rn(sy, __shfl_sync(0xffffffffu, my, l));
        mask &= mask - 1;
    }
}

// The bone whose first hit cell is at place q of the hit list when q belongs to island r (else -1).
__device__ __forceinline__ int ccdBoneAt(int q, int from, int last, int r) {
    if (q < from || q > last || C.hitRoot[q] != r) return -1;
    const int b = W.boneOf[C.hitList[q]];
    return b >= 0 && b < C.nb && C.boneFirst[b] == q ? b : -1;
}

extern "C" __global__ void ccd_islands() {
    HALT_GUARD
    if (C.ccdState[0] == 0) return;
    const int lane = threadIdx.x & 31;
    const int warp = (blockIdx.x * blockDim.x + threadIdx.x) >> 5, warps = (gridDim.x * blockDim.x) >> 5;
    const int hits = C.ccdState[2];
    const bool bonesHit = C.ccdState[3] > 0;
    for (int k = warp; k < hits; k += warps) {
        const int r = C.hitRoot[k];
        if (C.islFirst[r] != k) continue;
        const int last = C.islLast[r];
        float sm = 0.0f, sx = 0.0f, sy = 0.0f;
        int clamps = 0;
        // the soft cells of the island, contour order
        for (int base = k & ~31; base <= last; base += 32) {
            const int q = base + lane;
            bool soft = false, massive = false;
            float m = 0.0f, mx = 0.0f, my = 0.0f;
            if (q >= k && q <= last && C.hitRoot[q] == r) {
                const int v = C.hitList[q];
                if (!(bonesHit && W.boneOf[v] >= 0)) { soft = true; massive = ccdBackLane(v, __fsub_rn(1.0f, C.toi[v]), m, mx, my); }
            }
            clamps += __popc(__ballot_sync(0xffffffffu, soft));
            ccdFold(__ballot_sync(0xffffffffu, massive), m, mx, my, sm, sx, sy);
        }
        // the cells of the hit bones of the island: each bone at its first hit cell, its cells in member order
        if (bonesHit) for (int base = k & ~31; base <= last; base += 32) {
            const int b = ccdBoneAt(base + lane, k, last, r);
            unsigned firsts = __ballot_sync(0xffffffffu, b >= 0);
            while (firsts) {
                const int bone = __shfl_sync(0xffffffffu, b, __ffs(firsts) - 1);
                firsts &= firsts - 1;
                const float cut = __fsub_rn(1.0f, C.boneT[bone]);
                const int s1 = W.memberStart[bone + 1];
                for (int s0 = W.memberStart[bone]; s0 < s1; s0 += 32) {
                    const int s = s0 + lane;
                    bool own = false, massive = false;
                    float m = 0.0f, mx = 0.0f, my = 0.0f;
                    if (s < s1) {
                        const int i = W.members[s];
                        if (W.boneOf[i] == bone) { own = true; massive = ccdBackLane(i, cut, m, mx, my); }
                    }
                    clamps += __popc(__ballot_sync(0xffffffffu, own));
                    ccdFold(__ballot_sync(0xffffffffu, massive), m, mx, my, sm, sx, sy);
                }
            }
        }
        if (lane == 0) {
            C.islM[r] = sm; C.islX[r] = sx; C.islY[r] = sy;
            if (clamps > 0) atomicAdd(&C.ccdState[1], clamps);
            C.islFirst[r] = 0x7fffffff; C.islLast[r] = -1;
        }
        // The momentum of the island back evenly per mass - the same lanes as above for the same cells.
        if (sm <= 0.0f) continue;
        for (int base = k & ~31; base <= last; base += 32) {
            const int q = base + lane;
            if (q >= k && q <= last && C.hitRoot[q] == r) {
                const int v = C.hitList[q];
                if (W.invMass[v] > 0.0f && !(bonesHit && W.boneOf[v] >= 0)) {
                    W.px[v] = __fadd_rn(W.px[v], __fdiv_rn(sx, sm));
                    W.py[v] = __fadd_rn(W.py[v], __fdiv_rn(sy, sm));
                }
            }
        }
        if (!bonesHit) continue;
        const float bx = __fdiv_rn(sx, sm), by = __fdiv_rn(sy, sm);
        for (int base = k & ~31; base <= last; base += 32) {
            const int b = ccdBoneAt(base + lane, k, last, r);
            unsigned firsts = __ballot_sync(0xffffffffu, b >= 0);
            while (firsts) {
                const int bone = __shfl_sync(0xffffffffu, b, __ffs(firsts) - 1);
                firsts &= firsts - 1;
                const int s1 = W.memberStart[bone + 1];
                for (int s = W.memberStart[bone] + lane; s < s1; s += 32) {
                    const int i = W.members[s];
                    if (W.boneOf[i] == bone && W.invMass[i] > 0.0f) { W.px[i] = __fadd_rn(W.px[i], bx); W.py[i] = __fadd_rn(W.py[i], by); }
                }
            }
        }
    }
}

// ---------------------------------------------------------------- contacts: the pierce search (piece 5h)
//
// BoundaryContacts.findPierce after CCD: the centre of a cell of another organism that went from outside to inside through
// a contour edge within the substep (inward: the sign in the frame of the edge, at the start and at the end of the
// substep) pierced the membrane; the edge goes to the list, and the body owner tears its link (a topology event, not done
// on the card). The bounds of the cut by distance (pierceBoundsRange: half the longest edge of a movable contour cell plus
// thrice the largest move around it) are made when the list of pairs is renewed and serve two substeps. Per candidate pair
// of different organisms, in parallel: the cut (the bound of the neighbour plus the own move), then the edges of the
// neighbour; the edges found keep the pair order (count, places by prefix sum, write) and go into the list without repeats
// in one thread - pierces are rare (once in 3840 substeps on the push stand), and the order of the list is the order of
// the tears.

// pierceBoundsRange, one thread per movable contour cell: its own move and the bound of the search around it.
__device__ __forceinline__ void pcBoundsOf(int v);

extern "C" __global__ void pc_bounds() {
    HALT_GUARD
    const int a = blockIdx.x * blockDim.x + threadIdx.x;
    if (a >= C.moverN) return;
    pcBoundsOf(C.movers[a]);
}

__device__ __forceinline__ void pcBoundsOf(int v) {
    const float mx = __fsub_rn(W.px[v], W.prevX[v]), my = __fsub_rn(W.py[v], W.prevY[v]);
    const float own2 = __fadd_rn(__fmul_rn(mx, mx), __fmul_rn(my, my));
    float maxMove2 = own2, maxLen2 = 0.0f;
    for (int s = C.bndStart[v]; s < C.bndEnd[v]; s++) {
        const int o = C.bndOther[s];
        const float ex = __fsub_rn(W.px[o], W.px[v]), ey = __fsub_rn(W.py[o], W.py[v]);
        const float len2 = __fadd_rn(__fmul_rn(ex, ex), __fmul_rn(ey, ey));
        if (len2 > maxLen2) maxLen2 = len2;
        const float ox = __fsub_rn(W.px[o], W.prevX[o]), oy = __fsub_rn(W.py[o], W.prevY[o]);
        const float move2 = __fadd_rn(__fmul_rn(ox, ox), __fmul_rn(oy, oy));
        if (move2 > maxMove2) maxMove2 = move2;
    }
    C.pMove[v] = __fsqrt_rn(own2);
    C.pReach[v] = __fadd_rn(__fmul_rn(0.5f, __fsqrt_rn(maxLen2)), __fmul_rn(3.0f, __fsqrt_rn(maxMove2)));
}

// staticReach: the bound of an immovable contour cell, half its longest edge (its neighbours do not move either).
__device__ __forceinline__ float pcStaticReach(int v) {
    float maxLen2 = 0.0f;
    for (int s = C.bndStart[v]; s < C.bndEnd[v]; s++) {
        const int o = C.bndOther[s];
        const float ex = __fsub_rn(W.px[o], W.px[v]), ey = __fsub_rn(W.py[o], W.py[v]);
        const float len2 = __fadd_rn(__fmul_rn(ex, ex), __fmul_rn(ey, ey));
        if (len2 > maxLen2) maxLen2 = len2;
    }
    return __fmul_rn(0.5f, __fsqrt_rn(maxLen2));
}

// inward: cell i went through edge (a, b) from outside to inside within the substep - the outer normal of the edge from
// its inner vertex [opp], at the start and at the end, and the crossing across the edge, not past its ends.
__device__ bool pcInward(int i, int a, int b, int opp) {
    if (opp < 0) return false;
    const float ex0 = __fsub_rn(W.prevX[b], W.prevX[a]), ey0 = __fsub_rn(W.prevY[b], W.prevY[a]);
    const float ex1 = __fsub_rn(W.px[b], W.px[a]), ey1 = __fsub_rn(W.py[b], W.py[a]);
    if (__fadd_rn(__fmul_rn(ex0, ex0), __fmul_rn(ey0, ey0)) < 1e-18f ||
        __fadd_rn(__fmul_rn(ex1, ex1), __fmul_rn(ey1, ey1)) < 1e-18f) return false;
    float n0x = -ey0, n0y = ex0;
    if (__fadd_rn(__fmul_rn(n0x, __fsub_rn(W.prevX[opp], W.prevX[a])), __fmul_rn(n0y, __fsub_rn(W.prevY[opp], W.prevY[a]))) > 0.0f) {
        n0x = -n0x; n0y = -n0y;
    }
    float n1x = -ey1, n1y = ex1;
    if (__fadd_rn(__fmul_rn(n1x, __fsub_rn(W.px[opp], W.px[a])), __fmul_rn(n1y, __fsub_rn(W.py[opp], W.py[a]))) > 0.0f) {
        n1x = -n1x; n1y = -n1y;
    }
    const float s0 = __fadd_rn(__fmul_rn(n0x, __fsub_rn(W.prevX[i], W.prevX[a])), __fmul_rn(n0y, __fsub_rn(W.prevY[i], W.prevY[a])));
    const float s1 = __fadd_rn(__fmul_rn(n1x, __fsub_rn(W.px[i], W.px[a])), __fmul_rn(n1y, __fsub_rn(W.py[i], W.py[a])));
    const float el2 = __fadd_rn(__fmul_rn(ex1, ex1), __fmul_rn(ey1, ey1));
    const float t = __fdiv_rn(__fadd_rn(__fmul_rn(__fsub_rn(W.px[i], W.px[a]), ex1), __fmul_rn(__fsub_rn(W.py[i], W.py[a]), ey1)), el2);
    if (s0 <= 0.0f || s1 >= 0.0f) return false;
    return t > -0.1f && t < 1.1f;
}

// pierceAround(i, j): the edges of contour cell j that cell i pierced, counted, or written to [out] (two ends each) when
// it is not null.
__device__ int pcAround(int i, int j, int* out) {
    if (C.orgKey[i] == C.orgKey[j]) return 0;
    if (C.groupOn && C.cellGroup[j] != 0) return 0;
    int c = 0;
    for (int s = C.bndStart[j]; s < C.bndEnd[j]; s++) {
        const int o = C.bndOther[s];
        if (C.noContactOn && C.noContact[o]) continue;
        if (o != i && C.orgKey[o] == C.orgKey[j] && pcInward(i, j, o, C.bndOpp[s])) {
            if (out) { out[2 * c] = j; out[2 * c + 1] = o; }
            c++;
        }
    }
    return c;
}

// The length of the path of cell v within the substep.
__device__ __forceinline__ float pcMove(int v) {
    const float dx = __fsub_rn(W.px[v], W.prevX[v]), dy = __fsub_rn(W.py[v], W.prevY[v]);
    return __fsqrt_rn(__fadd_rn(__fmul_rn(dx, dx), __fmul_rn(dy, dy)));
}

// findPierceRange for candidate pair p: its pierced edges counted, or written to [out] when it is not null.
__device__ int pcPair(int p, int* out) {
    const int i = C.nearA[p], j = C.nearB[p];
    if (C.orgKey[i] == C.orgKey[j]) return 0;
    if (C.groupOn && (C.cellGroup[i] != 0 || C.cellGroup[j] != 0)) return 0;
    const float dx = __fsub_rn(W.px[i], W.px[j]), dy = __fsub_rn(W.py[i], W.py[j]);
    const float d2 = __fadd_rn(__fmul_rn(dx, dx), __fmul_rn(dy, dy));
    const float mi = pcMove(i), mj = pcMove(j);
    int c = 0;
    const float ri = __fadd_rn(W.invMass[j] > 0.0f ? C.pReach[j] : pcStaticReach(j), mi);
    if (mi > C.minMove && d2 <= __fmul_rn(ri, ri)) c += pcAround(i, j, out);
    const float rj = __fadd_rn(W.invMass[i] > 0.0f ? C.pReach[i] : pcStaticReach(i), mj);
    if (mj > C.minMove && d2 <= __fmul_rn(rj, rj)) c += pcAround(j, i, out ? out + 2 * c : nullptr);
    return c;
}

__device__ __forceinline__ void pc_count_one(int p) {
    C.pcCount[p] = pcPair(p, nullptr);
}

// Exclusive prefix sum of the counts into pcStart, the edges found into pierceState[0]: one block of 1024 threads.
extern "C" __global__ void pc_scan() {
    HALT_GUARD
    __shared__ int part[1024];
    const int n = ctNear(), t = threadIdx.x, T = blockDim.x;
    const int per = (n + T - 1) / T;
    const int from = min(t * per, n), to = min(from + per, n);
    int s = 0;
    for (int p = from; p < to; p++) s += C.pcCount[p];
    part[t] = s;
    __syncthreads();
    for (int off = 1; off < T; off <<= 1) {
        const int v = t >= off ? part[t - off] : 0;
        __syncthreads();
        part[t] += v;
        __syncthreads();
    }
    int run = t > 0 ? part[t - 1] : 0;
    for (int p = from; p < to; p++) { C.pcStart[p] = run; run += C.pcCount[p]; }
    if (t == T - 1) C.pierceState[0] = part[T - 1];
}

__device__ __forceinline__ void pc_write_one(int p) {
    if (C.pcCount[p] == 0) return;
    const int at = C.pcStart[p];
    if (at + C.pcCount[p] > C.pcCap) { atomicOr(W.err, ERR_PIERCE_ROOM); return; }
    pcPair(p, C.pcFound + 2 * at);
}

// addPierces / pierce, one thread: the edges found in pair order into the list after the ones already there (pierceN0),
// an edge met before (either way round) skipped; the length of the list into pierceState[1].
extern "C" __global__ void pc_list() {
    HALT_GUARD
    if (blockIdx.x != 0 || threadIdx.x != 0) return;
    int n = C.pierceN0;
    const int found = min(C.pierceState[0], C.pcCap);
    for (int k = 0; k < found; k++) {
        const int a = C.pcFound[2 * k], b = C.pcFound[2 * k + 1];
        bool seen = false;
        for (int q = 0; q < n && !seen; q++) seen = (C.pierceA[q] == a && C.pierceB[q] == b) || (C.pierceA[q] == b && C.pierceB[q] == a);
        if (seen) continue;
        C.pierceA[n] = a; C.pierceB[n] = b; n++;
    }
    C.pierceState[1] = n;
}

// ---------------------------------------------------------------- contacts: the build of the list (piece 5f)
//
// BoundaryContacts.buildContacts over the near pairs of the broad phase (after CCD and the pierce search - the list that
// goes into the build): a pair touches when it is closer than the sum of the contact radii and than its contact distance
// (contactTouches: the rest distance of former neighbours, the soft start of the newborn); its contact (writeContact) goes
// to the place of the pair among the touching ones, so the list keeps the pair order, as the one-thread Kotlin and its
// ParallelBuild: cb_flags (per pair), cb_scan (the places, one block), cb_write (per touching pair). The carried
// multipliers (CT_WARM=1) are not ported: a new contact starts from zero.

// pairRestDistance: former neighbours stop at the rest distance when it is the closer one. The rest record of the pair is
// looked up here when the broad phase left it for later (slot -2: Kotlin finds it on the first touch and keeps it).
__device__ __forceinline__ float cbRestDistance(int p, int i, int j, float rr) {
    if (!C.restOn) return rr;
    int s = C.nearRestSlot[p];
    if (s == -2) {
        s = -1;
        for (int k = C.restStart[i]; k < C.restStart[i + 1]; k++) if (C.restOther[k] == j) { s = k; break; }
    }
    if (s < 0 || !C.restSpacing[s]) return rr;
    const float d = C.restDist[s];
    return d < rr ? d : rr;
}

// ramped: the soft start of a newborn cell (the smaller ramp of the two), only against its own organism and not against an
// immovable cell.
__device__ __forceinline__ float cbRamped(int i, int j, float rr) {
    if (!C.rampOn) return rr;
    if (W.invMass[i] <= 0.0f || W.invMass[j] <= 0.0f) return rr;
    if (C.orgOn && C.orgKey[i] != C.orgKey[j]) return rr;
    const float f = jmin(W.contactRamp[i], W.contactRamp[j]);
    return f < 1.0f ? __fmul_rn(rr, f) : rr;
}

// contactKind: immune to death - plain; an immovable end - a stop; one organism - own; else plain.
__device__ __forceinline__ unsigned char cbKind(int i, int j) {
    if (C.immune[i] || C.immune[j]) return KIND_SOFT;
    if (W.invMass[i] <= 0.0f || W.invMass[j] <= 0.0f) return KIND_FIXED;
    if (!C.orgOn) return KIND_SOFT;
    return C.orgKey[i] == C.orgKey[j] ? KIND_OWN : KIND_SOFT;
}

// contactTouches, one thread per near pair: the flag of the pair and its contact distance for cb_write. The first test
// is written as Kotlin writes it ("not >=", then "<"): a NaN distance fails both the same way.
__device__ __forceinline__ void cb_flags_one(int p) {
    const int i = C.nearA[p], j = C.nearB[p];
    const float dx = __fsub_rn(W.px[i], W.px[j]), dy = __fsub_rn(W.py[i], W.py[j]);
    const float d2 = __fadd_rn(__fmul_rn(dx, dx), __fmul_rn(dy, dy));
    const float rr0 = __fadd_rn(C.radius[i], C.radius[j]);
    int touches = 0;
    float rr = rr0;
    if (!(d2 >= __fmul_rn(rr0, rr0))) {
        rr = cbRamped(i, j, cbRestDistance(p, i, j, rr0));
        touches = d2 < __fmul_rn(rr, rr) ? 1 : 0;
    }
    C.cbFlag[p] = touches;
    C.cbRR[p] = rr;
}

// Exclusive prefix sum of the flags into cbStart (the place of the contact of each touching pair), the number of contacts
// into cbCount: one block of 1024 threads, as ct_scan.
extern "C" __global__ void cb_scan() {
    HALT_GUARD
    __shared__ int part[1024];
    const int n = ctNear(), t = threadIdx.x, T = blockDim.x;
    const int per = (n + T - 1) / T;
    const int from = min(t * per, n), to = min(from + per, n);
    int s = 0;
    for (int p = from; p < to; p++) s += C.cbFlag[p];
    part[t] = s;
    __syncthreads();
    for (int off = 1; off < T; off <<= 1) {
        const int v = t >= off ? part[t - off] : 0;
        __syncthreads();
        part[t] += v;
        __syncthreads();
    }
    int run = t > 0 ? part[t - 1] : 0;
    for (int p = from; p < to; p++) { C.cbStart[p] = run; run += C.cbFlag[p]; }
    if (t == T - 1) *C.cbCount = part[T - 1];
}

// writeContact, one thread per touching near pair: the normal (along x for pairs in one point), the contact distance, the
// bone and kind marks, the approach speed - taken before the position pass, it sets the restitution - and the multipliers
// of a new contact.
__device__ __forceinline__ void cb_write_one(int p) {
    if (!C.cbFlag[p]) return;
    const int c = C.cbStart[p];
    const int i = C.nearA[p], j = C.nearB[p];
    const float dx = __fsub_rn(W.px[i], W.px[j]), dy = __fsub_rn(W.py[i], W.py[j]);
    const float d2 = __fadd_rn(__fmul_rn(dx, dx), __fmul_rn(dy, dy));
    const float d = __fsqrt_rn(d2);
    float nx = 1.0f, ny = 0.0f;
    if (d > 1e-12f) { nx = __fdiv_rn(dx, d); ny = __fdiv_rn(dy, d); }
    C.cI[c] = i; C.cJ[c] = j; C.nx[c] = nx; C.ny[c] = ny; C.rr[c] = C.cbRR[p];
    C.bone[c] = C.bonesOn && (W.boneOf[i] >= 0 || W.boneOf[j] >= 0) ? 1 : 0;
    C.kind[c] = cbKind(i, j);
    C.vn[c] = __fadd_rn(__fmul_rn(__fsub_rn(W.vx[i], W.vx[j]), nx), __fmul_rn(__fsub_rn(W.vy[i], W.vy[j]), ny));
    C.lam[c] = 0.0f; C.lamTot[c] = 0.0f; C.lamInit[c] = -1.0f;
}

// ---------------------------------------------------------------- contacts: restitution and the touched (piece 5d)

// markVelocityTouched: the ends of every contact of the substep and, with rigid bones, every cell of a bone one of them
// belongs to (BodyState.boneOf - any bone, as markTouched). Flags: the order does not matter.
__device__ __forceinline__ void rs_touched_one(int c) {
    const int i = C.cI[c], j = C.cJ[c];
    W.touched[i] = 1; W.touched[j] = 1;
    if (!W.bonesRigid) return;
    if (W.boneOf[i] >= 0) C.boneTouched[W.boneOf[i]] = 1;
    if (W.boneOf[j] >= 0) C.boneTouched[W.boneOf[j]] = 1;
}

extern "C" __global__ void rs_touched_bones() {
    HALT_GUARD
    const int b = blockIdx.x * blockDim.x + threadIdx.x;
    if (b >= C.nb || !C.boneTouched[b]) return;
    for (int q = W.memberStart[b]; q < W.memberStart[b + 1]; q++) W.touched[W.members[q]] = 1;
    C.boneTouched[b] = 0;
}

// One contact of solveRestitution: the normal along the present centres while it stays within 60 degrees of the remembered
// one, the masses split as in the position pass, the separation speed due - a share of the approach, or the old one; a soft
// end takes the impulse at once, a bone end leaves it to the bone sum (flags: 2 - end i, 4 - end j).
__device__ __forceinline__ void rsContact(int c) {
    const int i = C.cI[c], j = C.cJ[c];
    const float approach = C.vn[c];
    const bool own = C.kind[c] == KIND_OWN_PUSHED;
    float nx = __fsub_rn(W.px[i], W.px[j]), ny = __fsub_rn(W.py[i], W.py[j]);
    const float nl = __fsqrt_rn(__fadd_rn(__fmul_rn(nx, nx), __fmul_rn(ny, ny)));
    if (nl > 1e-12f && __fadd_rn(__fmul_rn(nx, C.nx[c]), __fmul_rn(ny, C.ny[c])) > __fmul_rn(0.5f, nl)) {
        nx = __fdiv_rn(nx, nl); ny = __fdiv_rn(ny, nl);
    } else { nx = C.nx[c]; ny = C.ny[c]; }
    const float wi = ctInvMassSplit(i, j, nx, ny), wj = ctInvMassSplit(j, i, nx, ny);
    const float w = __fadd_rn(wi, wj);
    if (w <= 0.0f) return;
    const float vn = __fadd_rn(__fmul_rn(__fsub_rn(W.vx[i], W.vx[j]), nx), __fmul_rn(__fsub_rn(W.vy[i], W.vy[j]), ny));
    const float due = approach < 0.0f ? __fmul_rn(-C.restitution, approach) : approach;
    const float dvn = __fsub_rn(due, vn);
    if (own ? dvn == 0.0f : dvn <= 0.0f) return;
    const float p = __fdiv_rn(dvn, w);
    const float jx = __fmul_rn(p, nx), jy = __fmul_rn(p, ny);
    atomicAdd(C.rsHits, 1); // for the check: how many contacts the restitution pushed
    unsigned char flag = 0;
    if (ctBoneIdx(i) >= 0) flag |= 2;
    else { W.vx[i] = __fadd_rn(W.vx[i], __fmul_rn(jx, W.invMass[i])); W.vy[i] = __fadd_rn(W.vy[i], __fmul_rn(jy, W.invMass[i])); }
    if (ctBoneIdx(j) >= 0) flag |= 4;
    else { W.vx[j] = __fsub_rn(W.vx[j], __fmul_rn(jx, W.invMass[j])); W.vy[j] = __fsub_rn(W.vy[j], __fmul_rn(jy, W.invMass[j])); }
    C.rsP[c] = p; C.rsNx[c] = nx; C.rsNy[c] = ny; C.rsFlag[c] = flag;
}

// A bone entry of the restitution at place [e] of the list: the contact end ([code] - 2c or 2c + 1) and its bone [b]; per
// bone, its first and last place (rs_bones goes over that stretch only).
__device__ __forceinline__ void rsEntry(int e, int code, int b) {
    C.rsList[e] = code; C.rsKey[e] = b;
    atomicMin(&C.rsFirst[b], e); atomicMax(&C.rsLast[b], e);
}

// solveRestitution in one CUDA block. The contacts go in rounds: a pending contact is solved once none of its soft ends has
// an earlier pending contact (the smallest pending number at each soft end - atomicMin); so every soft particle meets its
// contacts in the list order, as in the one-thread pass, and the contacts of one round share no soft particle. A bone end
// takes nothing during the pass (its cells keep the velocity they entered with): its impulses go to the list of bone
// entries in the list order (end i before end j), which rs_bones sums per bone; then every bone answers once
// (RigidContactBatch with velocities: shift and turn).
// The pending contacts live in a list (rsPend: this round, then the next one; each half has room for all the contacts of
// the substep): a round looks at the pending ones only, not at every contact again (piece 22; on a world of a million the
// rounds over all the contacts cost ~0.2 ms a substep, 28.11). Which contacts wait depends on the set of the pending only
// (the smallest number per soft end), and the solved ones of a round touch different soft particles - the order of the
// list (atomicAdd) changes nothing.
extern "C" __global__ void rs_solve() {
    HALT_GUARD
    __shared__ int left;
    __shared__ int part[1024];
    const int m = ctM(), t = threadIdx.x, T = blockDim.x;
    for (int b = t; b < C.nb; b += T) { C.rsX[b] = 0.0f; C.rsY[b] = 0.0f; C.rsT[b] = 0.0f; }
    int* cur = C.rsPend;
    int* nxt = C.rsPend + m;
    if (t == 0) left = 0;
    __syncthreads();
    // Pending - what the pass looks at: approaching, or an own contact that pushed; never a fixed contact that pushed.
    for (int c = t; c < m; c += T) {
        const unsigned char kind = C.kind[c];
        C.rsFlag[c] = 0;
        if (kind != KIND_PUSHED && (C.vn[c] < 0.0f || kind == KIND_OWN_PUSHED)) cur[atomicAdd(&left, 1)] = c;
    }
    __syncthreads();
    int n = left;
    __syncthreads(); // everyone has read [left] before it is reset
    while (n > 0) {
        for (int x = t; x < n; x += T) {
            const int c = cur[x], i = C.cI[c], j = C.cJ[c];
            if (ctBoneIdx(i) < 0) C.minPending[i] = 0x7fffffff;
            if (ctBoneIdx(j) < 0) C.minPending[j] = 0x7fffffff;
        }
        if (t == 0) left = 0;
        __syncthreads();
        for (int x = t; x < n; x += T) {
            const int c = cur[x], i = C.cI[c], j = C.cJ[c];
            if (ctBoneIdx(i) < 0) atomicMin(&C.minPending[i], c);
            if (ctBoneIdx(j) < 0) atomicMin(&C.minPending[j], c);
        }
        __syncthreads();
        for (int x = t; x < n; x += T) {
            const int c = cur[x], i = C.cI[c], j = C.cJ[c];
            if ((ctBoneIdx(i) < 0 && C.minPending[i] != c) || (ctBoneIdx(j) < 0 && C.minPending[j] != c)) {
                nxt[atomicAdd(&left, 1)] = c;
                continue;
            }
            rsContact(c);
        }
        __syncthreads();
        n = left;
        int* const was = cur; cur = nxt; nxt = was;
        __syncthreads(); // everyone has read [left] before it is reset
    }
    // The bone impulses in the list order: each thread takes a contiguous stretch, the stretches are laid out by a prefix sum.
    const int per = (m + T - 1) / T;
    const int from = min(t * per, m), to = min(from + per, m);
    int count = 0;
    for (int c = from; c < to; c++) count += ((C.rsFlag[c] & 2) ? 1 : 0) + ((C.rsFlag[c] & 4) ? 1 : 0);
    part[t] = count;
    __syncthreads();
    for (int off = 1; off < T; off <<= 1) {
        const int v = t >= off ? part[t - off] : 0;
        __syncthreads();
        part[t] += v;
        __syncthreads();
    }
    int at = t > 0 ? part[t - 1] : 0;
    for (int c = from; c < to; c++) {
        if (C.rsFlag[c] & 2) rsEntry(at++, 2 * c, ctBoneIdx(C.cI[c]));
        if (C.rsFlag[c] & 4) rsEntry(at++, 2 * c + 1, ctBoneIdx(C.cJ[c]));
    }
    if (t == T - 1) *C.rsN = part[T - 1];
}

// The bone impulses of the restitution and the answer of each bone (piece 18; before - one thread over all the entries
// after the rounds of rs_solve, then the block over all the bones: on a world of a million ~1 ms a substep, 28.11): a warp
// per bone, over its stretch of the list [rsFirst, rsLast] in steps of 32 - the lanes of this bone (ballot) in lane order,
// so the sums go from zero in the list order, as the one thread made them (end i before end j of a contact); then the bone
// answers once with all its cells (lanes over the members, each cell on its own). The sums of a bone read positions only,
// the answers write velocities of its own cells: bones do not meet.
extern "C" __global__ void rs_bones() {
    HALT_GUARD
    const int lane = threadIdx.x & 31;
    const int warp = (blockIdx.x * blockDim.x + threadIdx.x) >> 5, warps = (gridDim.x * blockDim.x) >> 5;
    const int entries = *C.rsN;
    for (int b = warp; b < C.nb; b += warps) {
        const int first = C.rsFirst[b];
        if (first == 0x7fffffff) continue;
        const int last = min(C.rsLast[b], entries - 1);
        const float cx = C.boneCx[b], cy = C.boneCy[b];
        float x = 0.0f, y = 0.0f, torque = 0.0f;
        for (int base = first & ~31; base <= last; base += 32) {
            const int e = base + lane;
            const bool mine = e >= first && e <= last && C.rsKey[e] == b;
            unsigned mask = __ballot_sync(0xffffffffu, mine);
            float jx = 0.0f, jy = 0.0f, tq = 0.0f;
            if (mine) {
                const int code = C.rsList[e];
                const int c = code >> 1;
                const bool second = (code & 1) != 0;
                const int k = second ? C.cJ[c] : C.cI[c];
                const float p = second ? -C.rsP[c] : C.rsP[c];
                jx = __fmul_rn(p, C.rsNx[c]); jy = __fmul_rn(p, C.rsNy[c]);
                const float rx = __fsub_rn(W.px[k], cx), ry = __fsub_rn(W.py[k], cy);
                tq = __fsub_rn(__fmul_rn(rx, jy), __fmul_rn(ry, jx));
            }
            while (mask) {
                const int l = __ffs(mask) - 1;
                x = __fadd_rn(x, __shfl_sync(0xffffffffu, jx, l));
                y = __fadd_rn(y, __shfl_sync(0xffffffffu, jy, l));
                torque = __fadd_rn(torque, __shfl_sync(0xffffffffu, tq, l));
                mask &= mask - 1;
            }
        }
        __syncwarp();
        if (lane == 0) { C.rsX[b] = x; C.rsY[b] = y; C.rsT[b] = torque; C.rsFirst[b] = 0x7fffffff; C.rsLast[b] = -1; }
        // The answer: the impulse as a rigid velocity (positions = false: the turn is the angle itself).
        const float mass = C.boneM[b];
        if (mass <= 0.0f || (x == 0.0f && y == 0.0f && torque == 0.0f)) continue;
        const float tx = __fdiv_rn(x, mass), ty = __fdiv_rn(y, mass);
        const float inertia = C.boneI[b];
        const float sn = inertia > __fmul_rn(mass, C.minBoneArm2) ? __fdiv_rn(torque, inertia) : 0.0f;
        const float cm1 = 0.0f;
        for (int q = W.memberStart[b] + lane; q < W.memberStart[b + 1]; q += 32) {
            const int i = W.members[q];
            if (W.invMass[i] <= 0.0f) continue;
            const float rx = __fsub_rn(W.px[i], cx), ry = __fsub_rn(W.py[i], cy);
            W.vx[i] = __fadd_rn(W.vx[i], __fsub_rn(__fadd_rn(tx, __fmul_rn(cm1, rx)), __fmul_rn(sn, ry)));
            W.vy[i] = __fadd_rn(W.vy[i], __fadd_rn(__fadd_rn(ty, __fmul_rn(sn, rx)), __fmul_rn(cm1, ry)));
        }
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
    out[1] = (long long)W.touched;
    out[2] = W.n;
    out[3] = W.orientBones;
    out[4] = __float_as_int(W.h);
    out[5] = __float_as_int(W.tangentDrag);
    out[6] = (long long)sizeof(DeviceWorld);
}

// The tick in one chain (piece 7).
#include "tick.cuh"
