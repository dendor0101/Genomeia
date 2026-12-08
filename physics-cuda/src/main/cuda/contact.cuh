// Contacts on CUDA (stage 2, piece 5, docs/CUDA_PORT.md): the law constants and StrictMath.sin/cos. ASCII only.
#pragma once
#include "law.cuh"

// Kinds of a contact (BoundaryContacts.cFixed; the host checks them against SubstepExport.CONTACT_KIND_*).
#define KIND_SOFT 0
#define KIND_FIXED 1
#define KIND_PUSHED 2
#define KIND_OWN 3
#define KIND_OWN_PUSHED 4

#define ERR_BIG_ANGLE 32   // a bone turned by more than pi/4 in one contact pass: StrictMath sin/cos only ported below it
#define ERR_PIERCE_ROOM 64 // more pierced edges found in a substep than the room for them (pcCap): the list is not made
#define ERR_BT_ROOM 1024   // the table of the contacts "bone - neighbour" is full (sized by the bone cells): the counts are wrong

// ---------------------------------------------------------------- StrictMath.sin / cos (fdlibm)
//
// Java's StrictMath is fdlibm (jdk.internal.math.FdLibm). For |x| <= pi/4 (high word <= 0x3fe921fb) sin and cos are the
// kernels __kernel_sin(x, 0, 0) and __kernel_cos(x, 0) - polynomials evaluated in the fdlibm order; the constants are taken
// by their bit patterns. Larger arguments need the reduction __ieee754_rem_pio2, not ported: the caller flags them.

__device__ __forceinline__ double fdlibmConst(unsigned hi, unsigned lo) { return __hiloint2double((int)hi, (int)lo); }

__device__ __forceinline__ bool fdlibmSmall(double x) {
    return (__double2hiint(x) & 0x7fffffff) <= 0x3fe921fb;
}

// __kernel_sin(x, 0.0, 0)
__device__ __forceinline__ double fdlibmKernelSin(double x) {
    const int ix = __double2hiint(x) & 0x7fffffff;
    if (ix < 0x3e400000) return x; // |x| < 2^-27: (int)x == 0, x itself
    const double S1 = fdlibmConst(0xBFC55555u, 0x55555549u), S2 = fdlibmConst(0x3F811111u, 0x1110F8A6u);
    const double S3 = fdlibmConst(0xBF2A01A0u, 0x19C161D5u), S4 = fdlibmConst(0x3EC71DE3u, 0x57B1FE7Du);
    const double S5 = fdlibmConst(0xBE5AE5E6u, 0x8A2B9CEBu), S6 = fdlibmConst(0x3DE5D93Au, 0x5ACFD57Cu);
    const double z = __dmul_rn(x, x);
    const double v = __dmul_rn(z, x);
    // r = S2 + z*(S3 + z*(S4 + z*(S5 + z*S6)))
    const double r = __dadd_rn(S2, __dmul_rn(z, __dadd_rn(S3, __dmul_rn(z, __dadd_rn(S4, __dmul_rn(z, __dadd_rn(S5, __dmul_rn(z, S6))))))));
    // x + v*(S1 + z*r)
    return __dadd_rn(x, __dmul_rn(v, __dadd_rn(S1, __dmul_rn(z, r))));
}

// __kernel_cos(x, 0.0)
__device__ __forceinline__ double fdlibmKernelCos(double x) {
    const int ix = __double2hiint(x) & 0x7fffffff;
    if (ix < 0x3e400000) return 1.0; // |x| < 2^-27: (int)x == 0, one
    const double C1 = fdlibmConst(0x3FA55555u, 0x5555554Cu), C2 = fdlibmConst(0xBF56C16Cu, 0x16C15177u);
    const double C3 = fdlibmConst(0x3EFA01A0u, 0x19CB1590u), C4 = fdlibmConst(0xBE927E4Fu, 0x809C52ADu);
    const double C5 = fdlibmConst(0x3E21EE9Eu, 0xBDB4B1C4u), C6 = fdlibmConst(0xBDA8FAE9u, 0xBE8838D4u);
    const double y = 0.0;
    const double z = __dmul_rn(x, x);
    // r = z*(C1 + z*(C2 + z*(C3 + z*(C4 + z*(C5 + z*C6)))))
    const double r = __dmul_rn(z, __dadd_rn(C1, __dmul_rn(z, __dadd_rn(C2, __dmul_rn(z, __dadd_rn(C3, __dmul_rn(z,
                     __dadd_rn(C4, __dmul_rn(z, __dadd_rn(C5, __dmul_rn(z, C6)))))))))));
    const double zr_xy = __dsub_rn(__dmul_rn(z, r), __dmul_rn(x, y));
    if (ix < 0x3FD33333) return __dsub_rn(1.0, __dsub_rn(__dmul_rn(0.5, z), zr_xy)); // |x| < 0.3
    const double qx = ix > 0x3fe90000 ? 0.28125 : __hiloint2double(ix - 0x00200000, 0); // x > 0.78125 : x/4
    const double hz = __dsub_rn(__dmul_rn(0.5, z), qx);
    const double a = __dsub_rn(1.0, qx);
    return __dsub_rn(a, __dsub_rn(hz, zr_xy));
}
