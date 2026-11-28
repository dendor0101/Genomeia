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

// One tile of SORT_TILE records sorted in shared memory; n = *count, the records past it are not touched.
extern "C" __global__ void sort_tiles(unsigned long long* key, int* aux, const int* count) {
    __shared__ unsigned long long sk[SORT_TILE];
    __shared__ int sa[SORT_TILE];
    const int n = *count;
    const int base = blockIdx.x * SORT_TILE;
    if (base >= n) return;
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
}

// One merge level: the runs of [width] records of key/aux (n = *count) merged pairwise into key2/aux2. A run without a
// partner is copied as it is.
extern "C" __global__ void sort_merge(const unsigned long long* key, const int* aux, unsigned long long* key2, int* aux2,
                                      const int* count, int width) {
    const int n = *count;
    const int i = blockIdx.x * blockDim.x + threadIdx.x;
    if (i >= n) return;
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

// Copy of n = *count records (the result of an odd number of merge levels back into the first buffer).
extern "C" __global__ void sort_copy(const unsigned long long* key, const int* aux, unsigned long long* key2, int* aux2,
                                     const int* count) {
    const int i = blockIdx.x * blockDim.x + threadIdx.x;
    if (i >= *count) return;
    key2[i] = key[i]; aux2[i] = aux[i];
}

// Two sorted lists merged by rank into a third: A (countA) and B (countB) into D, *countD = countA + countB.
extern "C" __global__ void merge2(const unsigned long long* ka, const int* aa, const int* countA,
                                  const unsigned long long* kb, const int* ab, const int* countB,
                                  unsigned long long* kd, int* ad, int* countD) {
    const int na = *countA, nb = *countB;
    const int i = blockIdx.x * blockDim.x + threadIdx.x;
    if (i == 0) *countD = na + nb;
    if (i < na) {
        const int pos = i + recRank(kb, ab, nb, ka[i], aa[i]);
        kd[pos] = ka[i]; ad[pos] = aa[i];
    } else if (i < na + nb) {
        const int j = i - na;
        const int pos = j + recRank(ka, aa, na, kb[j], ab[j]);
        kd[pos] = kb[j]; ad[pos] = ab[j];
    }
}

// Exclusive prefix sum of in[0, n) into out (n = *count, or [nConst] when count is null), the total into *total. One
// block of 1024 threads: each adds up its own stretch, the block adds up the stretches.
extern "C" __global__ void scan_ints(const int* in, int* out, const int* count, int nConst, int* total) {
    __shared__ int part[1024];
    const int n = count != nullptr ? *count : nConst;
    const int t = threadIdx.x, T = blockDim.x;
    const int per = (n + T - 1) / T;
    const int from = min(t * per, n), to = min(from + per, n);
    int s = 0;
    for (int k = from; k < to; k++) s += in[k];
    part[t] = s;
    __syncthreads();
    for (int off = 1; off < T; off <<= 1) {
        const int v = t >= off ? part[t - off] : 0;
        __syncthreads();
        part[t] += v;
        __syncthreads();
    }
    int run = t > 0 ? part[t - 1] : 0;
    for (int k = from; k < to; k++) { const int v = in[k]; out[k] = run; run += v; }
    if (t == T - 1) *total = part[T - 1];
}
