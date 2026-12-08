package io.github.some_example_name.physics

/*
 * ЛИПУЧКИ ДЛЯ КАРТЫ (кусок 6, docs/CUDA_PORT.md): временные связи между частицами разных тел (Joints.kt) — что читают их стадия
 * подшага (solveJoints) и учёт импульса (noteJointsMomentum). Звать после входов тика (PhysicsWorld.stepInputs: там
 * prepareJoints собирает активные связи тика).
 */

/**
 * Активные связи тика в их порядке (jointActive): слот, концы, длина покоя, податливость, жива ли. [tear] — порог разрыва
 * в долях длины покоя (LINK_MAX_STRETCH + linkTearStrain, как в solveJoints). [seamsLimit] — общий предел длины идёт и
 * внутри обхода блоков (у раскладки есть швы, ConstraintBlocks.hasSeams): с липучками он тогда стоит и до них, и после.
 */
class JointsExport(
    val slot: IntArray, val a: IntArray, val b: IntArray, val rest: FloatArray, val compliance: FloatArray,
    val live: ByteArray, val tear: Float, val seamsLimit: Boolean,
)

fun BodyState.exportJoints(): JointsExport {
    val m = jointActiveN
    val slot = jointActive.copyOf(m)
    return JointsExport(
        slot = slot, a = IntArray(m) { jointA[slot[it]] }, b = IntArray(m) { jointB[slot[it]] },
        rest = FloatArray(m) { jointRest[slot[it]] }, compliance = FloatArray(m) { jointCompliance[slot[it]] },
        live = ByteArray(m) { if (jointLive[slot[it]]) 1 else 0 }, tear = LINK_MAX_STRETCH + linkTearStrain,
        seamsLimit = constraintBlocks?.hasSeams() == true,
    )
}

/** Липучки у Kotlin сейчас: живы ли (по слоту) и освободившиеся слоты в порядке освобождения (стек jointFree). */
class JointsSnapshot(val live: BooleanArray, val free: IntArray)

fun BodyState.jointsSnapshot(): JointsSnapshot = JointsSnapshot(jointLive.copyOf(jointSlots), jointFree.copyOf(jointFreeN))
