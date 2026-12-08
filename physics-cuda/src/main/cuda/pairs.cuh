// The broad phase of the contacts on CUDA (stage 2, piece 5i, docs/CUDA_PORT.md): BoundaryContacts.updateCandidates. ASCII only.
// Included by substep.cu after DeviceWorld W (positions, start positions, masses, error flags).
//
// Kotlin keeps an anchored grid: every movable contour cell has an anchor (its place and the length of its path of the
// substep at the time of anchoring) and a footprint in the grid - the cells of that path (DDA). A contour cell that went
// further than half the margin from its anchor is re-anchored: its old pairs are dropped, its new ones looked up in the
// 3x3 cells around each cell of its path (in the moving grid and in the static grid of the immovable contour cells); the
// other pairs are kept. A full rebuild re-anchors all movable cells. The list is canonical - the pairs sorted by
// (smaller cell, larger cell) - so only the SET of pairs matters. The card makes the same set its own way: a grid is its
// entries (cell, vertex) sorted, looked up by binary search; the kept pairs are filtered in order; the new pairs of a
// moved cell come in order of the partner; the three sorted lists merge by rank. No step depends on the order of threads.
#pragma once
#include "sort.cuh"

// Cell key as BoundaryContacts.key: (ix + BIAS) in the high word, (iy + BIAS) in the low one.
#define BP_BIAS (1 << 20)
// The longest path of a cell in the DDA of Kotlin (BoundaryContacts.DDA_MAX).
#define BP_DDA_MAX 4096
// Partners of one moved cell (the candidates that passed the filters; more - the flag ERR_BP_ROOM, the list is not made).
#define BP_CAND 256
// Counts on the card: P.count[...].
#define BP_MOVERS 0
#define BP_MOVED 1
#define BP_GRID 2
#define BP_GRID_KEPT 3
#define BP_NEW_ENT 4
#define BP_STATIC 5
#define BP_KEPT 6
#define BP_NEW 7
#define BP_LOW 8
#define BP_PAIRS 9
#define BP_OLD 10
#define BP_STATIC_NEW 11
#define BP_CAND_MAX 12  // the most partners of one moved cell in this update (how close to BP_CAND)
// Room. Kotlin grows its arrays; the card has the room given at the upload. A total over its room is cut to it (no kernel
// reads or writes past its arrays), BP_OVER is set and BP_NEED_* keep what was needed: the update is garbage then, and
// the host uploads again with that room and repeats it (CudaBroadphase.update).
#define BP_OVER 13
#define BP_NEED_ENT 14
#define BP_NEED_STATIC 15
#define BP_NEED_PAIRS 16
#define BP_FULL 20       // this update is a full rebuild: set by bp_set_full, a launch the tick graph holds (piece 25)
#define BP_COUNTS 24
#define ERR_BP_ROOM 128  // the partners of one moved cell over BP_CAND: the list is not made
#define ERR_BP_DUAL 256  // a cell is in both grids (a mover and in the static grid): the search below assumes they never meet

struct PairWorld {
    // per particle: the anchor (place, path of the substep at the anchoring), moved in this update, contact radius
    float* bpX; float* bpY; float* bpSweep; unsigned char* movedFlag; const float* radius;
    // contour cells in their order, a flag and a place per contour cell (scratch); movers (sorted) and a second buffer;
    // per particle - a mover of the last full rebuild (so in the moving grid)
    const int* verts; int* vflag; int* vstart; unsigned long long* moverKey; int* moverAux; unsigned long long* moverKey2;
    int* moverAux2; int* moved; unsigned char* isMover;
    // moving grid: sorted entries (cell, vertex) and a second buffer, a flag and a place per entry; the new entries of the
    // moved cells (count and place per moved cell, entries, second buffer)
    unsigned long long* gKey; int* gV; unsigned long long* gKey2; int* gV2; int* gFlag; int* gStart;
    int* nCount; int* nStart; unsigned long long* nKey; int* nV; unsigned long long* nKey2; int* nV2;
    // static grid: sorted entries and a second buffer
    unsigned long long* sKey; int* sV; unsigned long long* sKey2; int* sV2;
    // pairs: the list before, a flag and a place per old pair, kept keys; per moved cell the new (partner above) and low
    // (partner below) counts and places; new and low keys (and a second buffer for the sort of the low ones); zero aux;
    // the merged list
    int* oldA; int* oldB; int* pFlag; int* pStart; unsigned long long* keptKey;
    int* qNew; int* qLow; int* qNewStart; int* qLowStart; unsigned long long* newKey; unsigned long long* lowKey;
    unsigned long long* lowKey2; int* zeroAux; int* zeroAux2; int* pairA; int* pairB;
    // tissue (bonded): adjacency, touch groups, rest records touching at rest
    const int* adjStart; const int* adjEnd; const int* adj; const int* cellGroup; const int* restStart; const int* restOther;
    const unsigned char* restTouch;
    // counts on the card (BP_*)
    int* count;
    // ---- ints
    int n; int vertCount; int groupOn; int restTouchOn; int roomEntries; int roomStatic;
    int roomPairs;
    // ---- floats
    float cellSize; float bpMargin;
};

__constant__ PairWorld P;

// Float to int as the JVM converts it (toInt): NaN to 0, out of range to the nearest end.
__device__ __forceinline__ int jf2i(float x) {
    if (x != x) return 0;
    if (x >= 2147483648.0f) return 2147483647;
    if (x <= -2147483648.0f) return (int)0x80000000;
    return (int)x;
}

__device__ __forceinline__ unsigned long long bpKey(int ix, int iy) {
    return ((unsigned long long)(unsigned)(ix + BP_BIAS) << 32) | (unsigned long long)(unsigned)(iy + BP_BIAS);
}

// The DDA of BoundaryContacts.ddaInto, one cell at a time: ddaBegin gives the first cell, ddaNext the next one (false at
// the end of the path or at BP_DDA_MAX cells).
struct Dda {
    int ix, iy, ex, ey, stepX, stepY, c;
    float tMX, tMY, tDX, tDY;
};

__device__ __forceinline__ void ddaBegin(Dda& d, float x0, float y0, float x1, float y1, float cs) {
    const float fmax = __int_as_float(0x7f7fffff);
    d.ix = jf2i(floorf(__fdiv_rn(x0, cs))); d.iy = jf2i(floorf(__fdiv_rn(y0, cs)));
    d.ex = jf2i(floorf(__fdiv_rn(x1, cs))); d.ey = jf2i(floorf(__fdiv_rn(y1, cs)));
    const float dx = __fsub_rn(x1, x0), dy = __fsub_rn(y1, y0);
    d.stepX = dx > 0.0f ? 1 : (dx < 0.0f ? -1 : 0);
    d.stepY = dy > 0.0f ? 1 : (dy < 0.0f ? -1 : 0);
    const float adx = fabsf(dx), ady = fabsf(dy);
    d.tDX = adx > 1e-12f ? __fdiv_rn(cs, adx) : fmax;
    d.tDY = ady > 1e-12f ? __fdiv_rn(cs, ady) : fmax;
    d.tMX = adx > 1e-12f ? __fdiv_rn(dx > 0.0f ? __fsub_rn(__fmul_rn((float)(d.ix + 1), cs), x0)
                                               : __fsub_rn(x0, __fmul_rn((float)d.ix, cs)), adx) : fmax;
    d.tMY = ady > 1e-12f ? __fdiv_rn(dy > 0.0f ? __fsub_rn(__fmul_rn((float)(d.iy + 1), cs), y0)
                                               : __fsub_rn(y0, __fmul_rn((float)d.iy, cs)), ady) : fmax;
    d.c = 1;
}

__device__ __forceinline__ bool ddaNext(Dda& d) {
    if (!((d.ix != d.ex || d.iy != d.ey) && d.c < BP_DDA_MAX)) return false;
    if (d.tMX < d.tMY) { d.tMX = __fadd_rn(d.tMX, d.tDX); d.ix += d.stepX; }
    else { d.tMY = __fadd_rn(d.tMY, d.tDY); d.iy += d.stepY; }
    d.c++;
    return true;
}

// The cells of the path of the substep of cell v (from its start position to its position now).
__device__ __forceinline__ void ddaOf(Dda& d, int v) { ddaBegin(d, W.prevX[v], W.prevY[v], W.px[v], W.py[v], P.cellSize); }

__device__ __forceinline__ int ddaCount(int v) {
    Dda d; ddaOf(d, v);
    while (ddaNext(d)) {}
    return d.c;
}

// ---------------------------------------------------------------- the static grid (rebuildStaticGrid)

// The immovable contour cells (no mass): the number of cells of their path; 0 for the movable ones.
extern "C" __global__ void bp_static_count() {
    HALT_GUARD
    const int k = blockIdx.x * blockDim.x + threadIdx.x;
    if (k >= P.vertCount) return;
    const int v = P.verts[k];
    P.vflag[k] = W.invMass[v] <= 0.0f ? ddaCount(v) : 0;
}

extern "C" __global__ void bp_static_write() {
    HALT_GUARD
    const int k = blockIdx.x * blockDim.x + threadIdx.x;
    if (k >= P.vertCount || P.vflag[k] == 0) return;
    const int v = P.verts[k];
    int at = P.vstart[k];
    if (at + P.vflag[k] > P.roomStatic) return; // no room: bp_room has cut the total and set BP_OVER
    Dda d; ddaOf(d, v);
    do { P.sKey[at] = bpKey(d.ix, d.iy); P.sV[at] = v; at++; } while (ddaNext(d));
}

// Room checks between the steps of an update, one thread ([phase]): 0 - the static entries (after their count), 1 - the
// new entries of the moved cells (after their count), 2 - the moving grid after the merge (kept + new), 3 - the new and
// low pairs (after their counts), 4 - all pairs (kept + new + low, before the merge). Over its room: the total cut, BP_OVER
// set, the need kept (the largest seen).
__device__ __forceinline__ void bpCut(int idx, int room, int need, int needIdx) {
    if (need <= room) return;
    P.count[BP_OVER] = 1;
    if (need > P.count[needIdx]) P.count[needIdx] = need;
    if (idx >= 0 && P.count[idx] > room) P.count[idx] = room;
}

extern "C" __global__ void bp_room(int phase) {
    HALT_GUARD
    if (blockIdx.x != 0 || threadIdx.x != 0) return;
    if (phase == 0) bpCut(BP_STATIC, P.roomStatic, P.count[BP_STATIC], BP_NEED_STATIC);
    else if (phase == 1) bpCut(BP_NEW_ENT, P.roomEntries, P.count[BP_NEW_ENT], BP_NEED_ENT);
    else if (phase == 2) {
        // kept <= grid <= room: the new ones are cut to what is left
        const int kept = P.count[BP_GRID_KEPT], need = kept + P.count[BP_NEW_ENT];
        bpCut(-1, P.roomEntries, need, BP_NEED_ENT);
        if (need > P.roomEntries) P.count[BP_NEW_ENT] = P.roomEntries - kept;
    } else if (phase == 3) {
        bpCut(BP_NEW, P.roomPairs, P.count[BP_NEW], BP_NEED_PAIRS);
        bpCut(BP_LOW, P.roomPairs, P.count[BP_LOW], BP_NEED_PAIRS);
    } else {
        const int need = P.count[BP_KEPT] + P.count[BP_NEW] + P.count[BP_LOW];
        bpCut(-1, P.roomPairs, need, BP_NEED_PAIRS);
        if (need > P.roomPairs) { P.count[BP_NEW] = 0; P.count[BP_LOW] = 0; P.count[BP_KEPT] = min(P.count[BP_KEPT], P.roomPairs); }
    }
}

// ---------------------------------------------------------------- movers and moved cells

// The full-rebuild flag of the next update, in the counts on the card (piece 25): the host used to write it into PairWorld
// between the launches of a tick, and a write of the host is not part of the tick graph - so the first tick after an upload
// (its first update may be full) went launch by launch. A launch is in the graph.
extern "C" __global__ void bp_set_full(int full) { HALT_GUARD if (blockIdx.x == 0 && threadIdx.x == 0) P.count[BP_FULL] = full; }

// The state of the broad phase at the start of a tick (piece 29), copied aside: the anchors, the movers, the entries of
// both grids, the list of pairs and all the counts. A tick the host drops after the card has run it (an event on substeps
// 0-1, a joint, a bone at the frame) is counted by Kotlin from the start of the tick - and Kotlin takes this state, as it
// would have it after its own previous tick, instead of a full rebuild (a full rebuild finds other pairs: other bits).
// Between updates the list of pairs is oldA/oldB (BP_OLD): an upload puts Kotlin's list there and pairA/pairB stay empty
// until the first update; after an update bp_roll makes the two the same.
extern "C" __global__ void bp_snapshot(float* sx, float* sy, float* sSweep, unsigned long long* sMovers,
                                       unsigned long long* sGKey, int* sGV, unsigned long long* sSKey, int* sSV,
                                       int* sPairA, int* sPairB, int* sCount) {
    GRID_EACH(i, P.n) { sx[i] = P.bpX[i]; sy[i] = P.bpY[i]; sSweep[i] = P.bpSweep[i]; }
    GRID_EACH(i, P.count[BP_MOVERS]) sMovers[i] = P.moverKey[i];
    GRID_EACH(i, P.count[BP_GRID]) { sGKey[i] = P.gKey[i]; sGV[i] = P.gV[i]; }
    GRID_EACH(i, P.count[BP_STATIC]) { sSKey[i] = P.sKey[i]; sSV[i] = P.sV[i]; }
    GRID_EACH(i, P.count[BP_OLD]) { sPairA[i] = P.oldA[i]; sPairB[i] = P.oldB[i]; }
    if (blockIdx.x == 0 && threadIdx.x < BP_COUNTS) sCount[threadIdx.x] = P.count[threadIdx.x];
}

// The copy of bp_snapshot back (piece 30): a tick with an event in its middle is counted by the card again from its start
// (CudaTickDevice.midTick), and the state of the broad phase at the start of the tick stays on the card instead of a trip
// through Kotlin. The bounds are the counts of the copy (the live counts are rewritten by block 0 meanwhile). The moved
// flags are scratch (an upload clears them, an update sets them for its contour cells); the mover flags change only in a
// full update, and the tick counted again begins with the same update as the dropped one (the same flags of Kotlin).
extern "C" __global__ void bp_restore(const float* sx, const float* sy, const float* sSweep,
                                      const unsigned long long* sMovers, const unsigned long long* sGKey, const int* sGV,
                                      const unsigned long long* sSKey, const int* sSV, const int* sPairA,
                                      const int* sPairB, const int* sCount) {
    GRID_EACH(i, P.n) { P.bpX[i] = sx[i]; P.bpY[i] = sy[i]; P.bpSweep[i] = sSweep[i]; }
    GRID_EACH(i, sCount[BP_MOVERS]) P.moverKey[i] = sMovers[i];
    GRID_EACH(i, sCount[BP_GRID]) { P.gKey[i] = sGKey[i]; P.gV[i] = sGV[i]; }
    GRID_EACH(i, sCount[BP_STATIC]) { P.sKey[i] = sSKey[i]; P.sV[i] = sSV[i]; }
    GRID_EACH(i, sCount[BP_OLD]) { P.oldA[i] = sPairA[i]; P.oldB[i] = sPairB[i]; }
    if (blockIdx.x == 0 && threadIdx.x < BP_COUNTS) P.count[threadIdx.x] = sCount[threadIdx.x];
}

// A full rebuild: the moved flags of all contour cells cleared, the movable ones flagged (movers, sorted next).
extern "C" __global__ void bp_begin() {
    HALT_GUARD
    const int k = blockIdx.x * blockDim.x + threadIdx.x;
    if (k >= P.vertCount) return;
    const int v = P.verts[k];
    P.movedFlag[v] = 0;
    if (P.count[BP_FULL]) { P.vflag[k] = W.invMass[v] > 0.0f ? 1 : 0; P.isMover[v] = (unsigned char)P.vflag[k]; }
}

extern "C" __global__ void bp_movers_write() {
    HALT_GUARD
    const int k = blockIdx.x * blockDim.x + threadIdx.x;
    if (k >= P.vertCount || P.vflag[k] == 0) return;
    P.moverKey[P.vstart[k]] = (unsigned long long)P.verts[k];
    P.moverAux[P.vstart[k]] = 0;
}

// A full rebuild: every mover is moved (in their sorted order), the grid starts empty.
extern "C" __global__ void bp_moved_all() {
    HALT_GUARD
    const int a = blockIdx.x * blockDim.x + threadIdx.x;
    if (a == 0) { P.count[BP_MOVED] = P.count[BP_MOVERS]; P.count[BP_GRID] = 0; }
    if (a < P.count[BP_MOVERS]) P.moved[a] = (int)P.moverKey[a];
}

// An update: a mover further than half the margin from its anchor is moved (in the order of the movers).
extern "C" __global__ void bp_moved_flags() {
    HALT_GUARD
    const int a = blockIdx.x * blockDim.x + threadIdx.x;
    if (a >= P.count[BP_MOVERS]) return;
    const int v = (int)P.moverKey[a];
    const float lim = __fmul_rn(0.5f, P.bpMargin);
    const float dx = __fsub_rn(W.px[v], P.bpX[v]), dy = __fsub_rn(W.py[v], P.bpY[v]);
    P.vflag[a] = __fadd_rn(__fmul_rn(dx, dx), __fmul_rn(dy, dy)) > __fmul_rn(lim, lim) ? 1 : 0;
}

extern "C" __global__ void bp_moved_write() {
    HALT_GUARD
    const int a = blockIdx.x * blockDim.x + threadIdx.x;
    if (a >= P.count[BP_MOVERS] || P.vflag[a] == 0) return;
    P.moved[P.vstart[a]] = (int)P.moverKey[a];
}

// anchorVertex for moved cell a: the new anchor and the path length, the moved flag, the cells of its new footprint.
extern "C" __global__ void bp_anchor() {
    HALT_GUARD
    const int a = blockIdx.x * blockDim.x + threadIdx.x;
    if (a >= P.count[BP_MOVED]) return;
    const int v = P.moved[a];
    P.movedFlag[v] = 1;
    P.bpX[v] = W.px[v]; P.bpY[v] = W.py[v];
    const float sx = __fsub_rn(W.px[v], W.prevX[v]), sy = __fsub_rn(W.py[v], W.prevY[v]);
    P.bpSweep[v] = __fsqrt_rn(__fadd_rn(__fmul_rn(sx, sx), __fmul_rn(sy, sy)));
    P.nCount[a] = ddaCount(v);
}

extern "C" __global__ void bp_new_entries() {
    HALT_GUARD
    const int a = blockIdx.x * blockDim.x + threadIdx.x;
    if (a >= P.count[BP_MOVED]) return;
    const int v = P.moved[a];
    int at = P.nStart[a];
    if (at + P.nCount[a] > P.roomEntries) return; // no room: bp_room has cut the total and set BP_OVER
    Dda d; ddaOf(d, v);
    do { P.nKey[at] = bpKey(d.ix, d.iy); P.nV[at] = v; at++; } while (ddaNext(d));
}

// The entries of the moving grid that stay: of cells not moved in this update (the order - sorted - kept). These and the
// pair kernels below go over the count on the card grid-stride on a capped grid (piece 21; before - a thread per entry of
// the room, millions on a world of a million).
extern "C" __global__ void bp_grid_flags() {
    HALT_GUARD
    GRID_EACH(i, P.count[BP_GRID]) P.gFlag[i] = P.movedFlag[P.gV[i]] ? 0 : 1;
}

extern "C" __global__ void bp_grid_keep() {
    HALT_GUARD
    GRID_EACH(i, P.count[BP_GRID]) if (P.gFlag[i] != 0) { P.gKey2[P.gStart[i]] = P.gKey[i]; P.gV2[P.gStart[i]] = P.gV[i]; }
}

// ---------------------------------------------------------------- the search of neighbours (queryVertex)

// bonded: neighbours by tissue (a link), one touch group, or a pair overlapping at rest (REST_TOUCH) - no contact.
__device__ __forceinline__ bool bpBonded(int i, int j) {
    for (int k = P.adjStart[i]; k < P.adjEnd[i]; k++) if (P.adj[k] == j) return true;
    if (P.groupOn && P.cellGroup[i] != 0 && P.cellGroup[i] == P.cellGroup[j]) return true;
    if (P.restTouchOn) {
        for (int s = P.restStart[i]; s < P.restStart[i + 1]; s++) if (P.restOther[s] == j) return P.restTouch[s] != 0;
    }
    return false;
}

// reach: the pair can touch while both cells stay by their anchors (the static one is its own anchor, no path).
__device__ __forceinline__ bool bpReach(int v, int j, float jx, float jy, float jSweep) {
    const float lim = __fadd_rn(__fadd_rn(__fadd_rn(__fadd_rn(P.radius[v], P.radius[j]), P.bpMargin), P.bpSweep[v]), jSweep);
    const float dx = __fsub_rn(P.bpX[v], jx), dy = __fsub_rn(P.bpY[v], jy);
    return __fadd_rn(__fmul_rn(dx, dx), __fmul_rn(dy, dy)) <= __fmul_rn(lim, lim);
}

// The partners of the cell queried among the entries of [cell] in the sorted grid key/val (n entries; [fromStatic] - the
// static grid): each entry through the filters of queryVertex - a moved partner below it (that pair comes from the
// partner's side), the tissue, out of reach - and the ones that pass kept once. False when the partners overflow.
//
// Kotlin takes each candidate once (its first entry met) and filters it then; here every entry is filtered and the
// passing ones are deduplicated. The same set: the filters depend on the pair and the grid only, and a cell is never in
// both grids - the movers are the movable cells of the last full rebuild, the static grid the immovable ones of its last
// rebuild, and any change of mass rebuilds both (BoundaryContacts.invalidateStatic / invalidateBroadphase). A cell met in
// both is flagged (ERR_BP_DUAL). So the list holds the partners only, not every cell around the path: the dense terrain
// along a long path is many candidates (257 at the wall of part 7g) but few partners.
__device__ __forceinline__ bool bpGather(const unsigned long long* key, const int* val, int n, unsigned long long cell,
                                         int self, bool fromStatic, int* cand, int& nc) {
    for (int e = keyRank(key, n, cell); e < n && key[e] == cell; e++) {
        const int j = val[e];
        if (j == self) continue;
        bool ok;
        if (fromStatic) {
            if (P.isMover[j]) atomicOr(W.err, ERR_BP_DUAL);
            ok = !bpBonded(self, j) && bpReach(self, j, W.px[j], W.py[j], 0.0f);
        } else ok = !(P.movedFlag[j] && j < self) && !bpBonded(self, j) && bpReach(self, j, P.bpX[j], P.bpY[j], P.bpSweep[j]);
        if (!ok) continue;
        bool seen = false;
        for (int q = 0; q < nc && !seen; q++) seen = cand[q] == j;
        if (seen) continue;
        if (nc == BP_CAND) return false;
        cand[nc++] = j;
    }
    return true;
}

// The end of queryVertex for moved cell a with its partners cand[0, nc) (each once; [room] false - more than BP_CAND):
// [write] 0 - the counts (new: partner above, low: partner below), 1 - the keys at their places, the new ones of a cell
// in order of the partner. The order of cand does not matter: the new ones are sorted here, the low keys by their sort.
__device__ void bpQueryTail(int a, int v, int* cand, int nc, bool room, int write) {
    if (!write) atomicMax(&P.count[BP_CAND_MAX], room ? nc : BP_CAND + 1);
    if (!room) { atomicOr(W.err, ERR_BP_ROOM); if (!write) { P.qNew[a] = 0; P.qLow[a] = 0; } return; }
    // The partners above are compacted to the front of the list (a place never after the one read), those below go
    // straight to their keys in the writing pass (their order is made by the sort of the low keys).
    int nNew = 0, nLow = 0;
    const int lowAt = write ? P.qLowStart[a] : 0;
    // No room (bp_room has cut the totals and set BP_OVER): nothing written.
    if (write && (P.qNewStart[a] + P.qNew[a] > P.roomPairs || lowAt + P.qLow[a] > P.roomPairs)) return;
    for (int q = 0; q < nc; q++) {
        const int j = cand[q];
        if (j > v) { cand[nNew++] = j; continue; }
        if (write) { P.lowKey[lowAt + nLow] = ((unsigned long long)(unsigned)j << 32) | (unsigned)v; P.zeroAux[lowAt + nLow] = 0; }
        nLow++;
    }
    if (!write) { P.qNew[a] = nNew; P.qLow[a] = nLow; return; }
    for (int x = 1; x < nNew; x++) {
        const int k = cand[x];
        int y = x - 1;
        while (y >= 0 && cand[y] > k) { cand[y + 1] = cand[y]; y--; }
        cand[y + 1] = k;
    }
    const int at = P.qNewStart[a];
    for (int x = 0; x < nNew; x++) P.newKey[at + x] = ((unsigned long long)(unsigned)v << 32) | (unsigned)cand[x];
}

// queryVertex for moved cell a by one thread: the partners around its path (3x3 cells around every cell of the path, in
// the moving and in the static grid) once each (bpGather), then bpQueryTail. The way of bp_query when its warp's list of
// partners with repeats overflows (BPQ_CAP).
__device__ void bpQueryOne(int a, int write) {
    const int v = P.moved[a];
    int cand[BP_CAND];
    int nc = 0;
    const int gridN = P.count[BP_GRID], staticN = P.count[BP_STATIC];
    bool room = true;
    Dda d; ddaOf(d, v);
    do {
        for (int ox = -1; ox <= 1 && room; ox++) for (int oy = -1; oy <= 1 && room; oy++) {
            const unsigned long long cell = bpKey(d.ix + ox, d.iy + oy);
            room = bpGather(P.gKey, P.gV, gridN, cell, v, false, cand, nc);
            if (room && staticN > 0) room = bpGather(P.sKey, P.sV, staticN, cell, v, true, cand, nc);
        }
    } while (room && ddaNext(d));
    bpQueryTail(a, v, cand, nc, room, write);
}

#define BPQ_WARPS 8     // warps per CUDA block of bp_query (a warp per moved cell)
#define BPQ_CAP 512     // partners with repeats a warp keeps (shared memory); over it the cell goes the one-thread way

// queryVertex, a warp per moved cell (cells grid-stride). For every cell of the path the lanes take the 3x3 grid cells
// around it (lanes 0-8 the moving grid, 9-17 the static one: the range of each by keyRank), then share the entries of all
// those ranges evenly (by the prefix of their lengths) and filter them as bpGather does; the passing ones go to the
// warp's list in shared memory (ballot: lane order, deterministic), with repeats. Then the repeats are dropped (the first
// of each kept) and bpQueryTail runs on lane 0. The same partners as the one-thread way (the filters depend on the pair
// and the grid only, the set does not depend on the order of the walk) and the same "no room" (more than BP_CAND of
// them); the order in the list differs, and the tail does not depend on it. One thread walked all the entries itself:
// in a world where the grid cell is set by the largest cell of many bodies (creatures packed in one world) a small cell
// has many neighbours in its 3x3 cells - 656 us a launch on 256 creatures (28.11).
extern "C" __global__ void bp_query(int write) {
    HALT_GUARD
    __shared__ int shList[BPQ_WARPS][BPQ_CAP];
    const unsigned full = 0xffffffffu;
    const int lane = threadIdx.x & 31, wib = threadIdx.x >> 5;
    int* sh = shList[wib];
    const int moved = P.count[BP_MOVED];
    const int gridN = P.count[BP_GRID], staticN = P.count[BP_STATIC];
    const int ranges = staticN > 0 ? 18 : 9;
    for (int a = blockIdx.x * BPQ_WARPS + wib; a < moved; a += gridDim.x * BPQ_WARPS) {
        const int v = P.moved[a];
        int raw = 0;  // the list with repeats, the same count in every lane
        Dda d; ddaOf(d, v);
        do {
            int s = 0, len = 0;
            if (lane < ranges) {
                const bool st = lane >= 9;
                const int o = st ? lane - 9 : lane;
                const unsigned long long cell = bpKey(d.ix + o / 3 - 1, d.iy + o % 3 - 1);
                const unsigned long long* key = st ? P.sKey : P.gKey;
                const int n = st ? staticN : gridN;
                s = keyRank(key, n, cell);
                int e = s;
                while (e < n && key[e] == cell) e++;
                len = e - s;
            }
            int incl = len;
            for (int off = 1; off < 32; off <<= 1) { const int t = __shfl_up_sync(full, incl, off); if (lane >= off) incl += t; }
            const int total = __shfl_sync(full, incl, 31);
            for (int base = 0; base < total; base += 32) {
                const int k = base + lane;
                int owner = 0;  // the range of entry k: the first lane whose prefix is past k
                for (int r = 0; r < ranges; r++) { const int ir = __shfl_sync(full, incl, r); if (ir <= k) owner = r + 1; }
                const int src = owner < ranges ? owner : 0;
                const int sO = __shfl_sync(full, s, src), inclO = __shfl_sync(full, incl, src), lenO = __shfl_sync(full, len, src);
                bool ok = false;
                int j = -1;
                if (k < total) {
                    const int e = sO + (k - (inclO - lenO));
                    const bool fromStatic = src >= 9;
                    j = fromStatic ? P.sV[e] : P.gV[e];
                    if (j != v) {
                        if (fromStatic) {
                            if (P.isMover[j]) atomicOr(W.err, ERR_BP_DUAL);
                            ok = !bpBonded(v, j) && bpReach(v, j, W.px[j], W.py[j], 0.0f);
                        } else ok = !(P.movedFlag[j] && j < v) && !bpBonded(v, j) && bpReach(v, j, P.bpX[j], P.bpY[j], P.bpSweep[j]);
                    }
                }
                const unsigned pass = __ballot_sync(full, ok);
                if (ok) { const int at = raw + __popc(pass & ((1u << lane) - 1)); if (at < BPQ_CAP) sh[at] = j; }
                raw += __popc(pass);
            }
        } while (raw <= BPQ_CAP && ddaNext(d));
        __syncwarp();
        if (raw > BPQ_CAP) {
            if (lane == 0) bpQueryOne(a, write);
            __syncwarp();
            continue;
        }
        // Repeats out: an entry stays if it is the first of its value - not among the kept ones before its round, not in an
        // earlier lane of the round. The kept ones are packed to the front (never past the round being read).
        int nc = 0;
        for (int base = 0; base < raw; base += 32) {
            const int i = base + lane;
            const int x = i < raw ? sh[i] : -1;
            __syncwarp();
            bool dup = i >= raw;
            for (int q = 0; q < nc && !dup; q++) dup = sh[q] == x;
            for (int r = 0; r < 32; r++) { const int y = __shfl_sync(full, x, r); if (r < lane && y == x) dup = true; }
            const unsigned keep = __ballot_sync(full, !dup);
            __syncwarp();
            if (!dup) sh[nc + __popc(keep & ((1u << lane) - 1))] = x;
            nc += __popc(keep);
            __syncwarp();
        }
        if (lane == 0) bpQueryTail(a, v, sh, nc <= BP_CAND ? nc : BP_CAND, nc <= BP_CAND, write);
        __syncwarp();
    }
}

// ---------------------------------------------------------------- the pairs: kept, merged

// The old pairs that stay: neither cell moved (the order - canonical - kept). A full rebuild keeps none: a pair of cells
// that left the contour (not movers any more, so never moved) would stay otherwise.
extern "C" __global__ void bp_pair_flags() {
    HALT_GUARD
    GRID_EACH(p, P.count[BP_OLD]) P.pFlag[p] = (P.count[BP_FULL] || P.movedFlag[P.oldA[p]] || P.movedFlag[P.oldB[p]]) ? 0 : 1;
}

extern "C" __global__ void bp_pair_keep() {
    HALT_GUARD
    GRID_EACH(p, P.count[BP_OLD]) {
        if (P.pFlag[p] == 0) continue;
        P.keptKey[P.pStart[p]] = ((unsigned long long)(unsigned)P.oldA[p] << 32) | (unsigned)P.oldB[p];
    }
}

// The tick chain (piece 7): the list just made becomes the list before for the next update, its count too.
extern "C" __global__ void bp_roll() {
    HALT_GUARD
    const int np = P.count[BP_PAIRS];
    if (blockIdx.x == 0 && threadIdx.x == 0) P.count[BP_OLD] = np;
    GRID_EACH(i, np) { P.oldA[i] = P.pairA[i]; P.oldB[i] = P.pairB[i]; }
}

// mergePairs: the kept, the new and the low keys (each sorted, all distinct) into one list by rank.
extern "C" __global__ void bp_merge() {
    HALT_GUARD
    const int nk = P.count[BP_KEPT], nn = P.count[BP_NEW], nl = P.count[BP_LOW];
    if (blockIdx.x == 0 && threadIdx.x == 0) P.count[BP_PAIRS] = nk + nn + nl; // within the room: bp_room(4) has cut the totals
    GRID_EACH(i, nk + nn + nl) {
        unsigned long long k;
        int pos;
        if (i < nk) { k = P.keptKey[i]; pos = i + keyRank(P.newKey, nn, k) + keyRank(P.lowKey, nl, k); }
        else if (i < nk + nn) { const int x = i - nk; k = P.newKey[x]; pos = x + keyRank(P.keptKey, nk, k) + keyRank(P.lowKey, nl, k); }
        else { const int x = i - nk - nn; k = P.lowKey[x]; pos = x + keyRank(P.keptKey, nk, k) + keyRank(P.newKey, nn, k); }
        P.pairA[pos] = (int)(k >> 32); P.pairB[pos] = (int)(k & 0xffffffffULL);
    }
}

// Layout check of PairWorld (CudaBroadphase.writeWorld), as world_probe.
extern "C" __global__ void pair_probe(long long* out) {
    out[0] = (long long)P.bpX;
    out[1] = (long long)P.count;
    out[2] = P.n;
    out[3] = P.roomPairs;
    out[4] = __float_as_int(P.cellSize);
    out[5] = __float_as_int(P.bpMargin);
    out[6] = (long long)sizeof(PairWorld);
}
