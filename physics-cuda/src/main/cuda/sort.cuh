// Sorting, merging and prefix sums of records (64-bit key, 32-bit aux) on CUDA, for the broad phase (piece 5i). ASCII only.
//
// The records sorted here are all distinct (a cell holds a vertex once, a pair is one key), so the order by (key, aux) is
// unique and any correct sort gives the same array: no stability is needed, and no order of threads shows in the result.
// Tiles of SORT_TILE records sort in shared memory (bitonic), then runs merge pairwise by rank: a record of one run goes
// to its own index plus the number of records of the other run before it (binary search). Every thread places one
// record, with no atomics. The counts are read on the card (count pointers): the host launches for the room, threads past
// the count do nothing.
#pragma once

#define SORT_TILE 1024
#define SORT_THREADS 256

__device__ __forceinline__ bool recLess(unsigned long long ka, int aa, unsigned long long kb, int ab) {
    return ka < kb || (ka == kb && aa < ab);
}

// How many records of k/a[0, len) come before (ka, aa): the lower bound.
__device__ __forceinline__ int recRank(const unsigned long long* k, const int* a, int len, unsigned long long ka, int aa) {
    int lo = 0, hi = len;
    while (lo < hi) {
        const int mid = (lo + hi) >> 1;
        if (recLess(k[mid], a[mid], ka, aa)) lo = mid + 1; else hi = mid;
    }
    return lo;
}

// How many keys of k[0, len) are below ka (keys alone; for lists of distinct keys).
__device__ __forceinline__ int keyRank(const unsigned long long* k, int len, unsigned long long ka) {
    int lo = 0, hi = len;
    while (lo < hi) {
        const int mid = (lo + hi) >> 1;
        if (k[mid] < ka) lo = mid + 1; else hi = mid;
    }
    return lo;
}

// The kernels below go over the count on the card grid-stride (GRID_EACH, tiles in a loop): the host launches a capped grid
// (piece 21). Before, one thread (one block for the tiles) per record of the room: on a world of a million the room is
// millions of records for thousands of real ones, and a launch cost ~20 us only to start and stop the idle blocks - 26
// merge levels an update (sort_merge 6.7 ms a tick, 28.11). Each record is still placed once, by the same arithmetic.

// The tiles of SORT_TILE records sorted in shared memory, a tile per block in turn; n = *count, the records past it are not
// touched.
extern "C" __global__ void sort_tiles(unsigned long long* key, int* aux, const int* count) {
    HALT_GUARD
    __shared__ unsigned long long sk[SORT_TILE];
    __shared__ int sa[SORT_TILE];
    const int n = *count;
    for (int base = blockIdx.x * SORT_TILE; base < n; base += gridDim.x * SORT_TILE) {
        const int len = min(SORT_TILE, n - base);
        int size = 1;
        while (size < len) size <<= 1;
        for (int t = threadIdx.x; t < size; t += blockDim.x) {
            if (t < len) { sk[t] = key[base + t]; sa[t] = aux[base + t]; }
            else { sk[t] = ~0ULL; sa[t] = 0x7fffffff; }
        }
        __syncthreads();
        for (int s = 2; s <= size; s <<= 1) {
            for (int j = s >> 1; j > 0; j >>= 1) {
                for (int t = threadIdx.x; t < size; t += blockDim.x) {
                    const int u = t ^ j;
                    if (u > t) {
                        const bool up = (t & s) == 0;
                        const bool swap = up ? recLess(sk[u], sa[u], sk[t], sa[t]) : recLess(sk[t], sa[t], sk[u], sa[u]);
                        if (swap) {
                            const unsigned long long k = sk[t]; sk[t] = sk[u]; sk[u] = k;
                            const int x = sa[t]; sa[t] = sa[u]; sa[u] = x;
                        }
                    }
                }
                __syncthreads();
            }
        }
        for (int t = threadIdx.x; t < len; t += blockDim.x) { key[base + t] = sk[t]; aux[base + t] = sa[t]; }
        __syncthreads(); // the next tile of this block overwrites sk, sa
    }
}

// One merge level: the runs of [width] records of key/aux (n = *count) merged pairwise into key2/aux2. A run without a
// partner is copied as it is.
extern "C" __global__ void sort_merge(const unsigned long long* key, const int* aux, unsigned long long* key2, int* aux2,
                                      const int* count, int width) {
    HALT_GUARD
    const int n = *count;
    GRID_EACH(i, n) {
        const int run = i / width;
        const int aStart = (run & ~1) * width;
        const int aLen = min(width, n - aStart);
        const int bStart = aStart + width;
        const int bLen = max(0, min(width, n - bStart));
        const unsigned long long k = key[i];
        const int a = aux[i];
        const int pos = (run & 1) == 0 ? i + recRank(key + bStart, aux + bStart, bLen, k, a)
                                       : aStart + (i - bStart) + recRank(key + aStart, aux + aStart, aLen, k, a);
        key2[pos] = k; aux2[pos] = a;
    }
}

// Copy of n = *count records (the result of an odd number of merge levels back into the first buffer).
extern "C" __global__ void sort_copy(const unsigned long long* key, const int* aux, unsigned long long* key2, int* aux2,
                                     const int* count) {
    HALT_GUARD
    GRID_EACH(i, *count) { key2[i] = key[i]; aux2[i] = aux[i]; }
}

// Two sorted lists merged by rank into a third: A (countA) and B (countB) into D, *countD = countA + countB (countD is
// neither countA nor countB).
extern "C" __global__ void merge2(const unsigned long long* ka, const int* aa, const int* countA,
                                  const unsigned long long* kb, const int* ab, const int* countB,
                                  unsigned long long* kd, int* ad, int* countD) {
    HALT_GUARD
    const int na = *countA, nb = *countB;
    if (blockIdx.x == 0 && threadIdx.x == 0) *countD = na + nb;
    GRID_EACH(i, na + nb) {
        if (i < na) {
            const int pos = i + recRank(kb, ab, nb, ka[i], aa[i]);
            kd[pos] = ka[i]; ad[pos] = aa[i];
        } else {
            const int j = i - na;
            const int pos = j + recRank(ka, aa, na, kb[j], ab[j]);
            kd[pos] = kb[j]; ad[pos] = ab[j];
        }
    }
}

// Exclusive prefix sum of in[0, n) into out (n = *count, or [nConst] when count is null), the total into *total, over
// tiles of GSCAN_TILE in three launches: the sum of every tile into [tilePart], the scan of the tile sums in one block (the
// total into [total]), every tile again from its offset. Integer sums - the same result in any order. The grid: tiles of
// the room of the array; a tile past the count exits. Before: one block of 1024 threads over the whole array (scan_ints) -
// up to a million elements a scan, several scans an update: 14.5 ms a tick on a world of a million (28.11).
#define GSCAN_TILE 4096
#define GSCAN_PER (GSCAN_TILE / 1024)

__device__ __forceinline__ int gscanBlockSum(int* part, int v) {
    const int t = threadIdx.x;
    part[t] = v;
    __syncthreads();
    for (int off = 512; off > 0; off >>= 1) { if (t < off) part[t] += part[t + off]; __syncthreads(); }
    const int s = part[0];
    __syncthreads();
    return s;
}

// The tiles go a tile per block in turn (the grid is capped, the room of the array may be millions - piece 21).
extern "C" __global__ void gscan_tiles(const int* in, const int* count, int nConst, int* tilePart) {
    HALT_GUARD
    __shared__ int part[1024];
    const int n = count != nullptr ? *count : nConst;
    for (int tile = blockIdx.x; tile * GSCAN_TILE < n; tile += gridDim.x) {
        const int base = tile * GSCAN_TILE;
        int s = 0;
        for (int q = 0; q < GSCAN_PER; q++) { const int i = base + threadIdx.x * GSCAN_PER + q; if (i < n) s += in[i]; }
        const int sum = gscanBlockSum(part, s);
        if (threadIdx.x == 0) tilePart[tile] = sum;
    }
}

extern "C" __global__ void gscan_partials(int* tilePart, const int* count, int nConst, int* total) {
    HALT_GUARD
    __shared__ int part[1024];
    const int n = count != nullptr ? *count : nConst, tiles = (n + GSCAN_TILE - 1) / GSCAN_TILE, t = threadIdx.x, T = blockDim.x;
    const int per = (tiles + T - 1) / T;
    const int from = min(t * per, tiles), to = min(from + per, tiles);
    int s = 0;
    for (int k = from; k < to; k++) s += tilePart[k];
    part[t] = s;
    __syncthreads();
    for (int off = 1; off < T; off <<= 1) {
        const int v = t >= off ? part[t - off] : 0;
        __syncthreads();
        part[t] += v;
        __syncthreads();
    }
    int run = t > 0 ? part[t - 1] : 0;
    for (int k = from; k < to; k++) { const int v = tilePart[k]; tilePart[k] = run; run += v; }
    if (t == T - 1) *total = part[T - 1];
}

extern "C" __global__ void gscan_apply(const int* in, int* out, const int* count, int nConst, const int* tilePart) {
    HALT_GUARD
    __shared__ int part[1024];
    const int n = count != nullptr ? *count : nConst, t = threadIdx.x;
    for (int tile = blockIdx.x; tile * GSCAN_TILE < n; tile += gridDim.x) {
        const int first = tile * GSCAN_TILE + t * GSCAN_PER;
        int v[GSCAN_PER];
        int s = 0;
        for (int q = 0; q < GSCAN_PER; q++) { v[q] = first + q < n ? in[first + q] : 0; s += v[q]; }
        part[t] = s;
        __syncthreads();
        for (int off = 1; off < 1024; off <<= 1) {
            const int w = t >= off ? part[t - off] : 0;
            __syncthreads();
            part[t] += w;
            __syncthreads();
        }
        int run = tilePart[tile] + (t > 0 ? part[t - 1] : 0);
        for (int q = 0; q < GSCAN_PER; q++) { if (first + q < n) out[first + q] = run; run += v[q]; }
        __syncthreads(); // the next tile of this block overwrites part
    }
}
