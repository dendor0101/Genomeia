package io.github.some_example_name.old.features.editor

import com.badlogic.gdx.graphics.Color
import com.badlogic.gdx.graphics.Pixmap
import com.badlogic.gdx.graphics.Texture
import io.github.some_example_name.old.cells.base.Formulas
import io.github.some_example_name.old.editor.di.DIGenomeEditorContainer
import io.github.some_example_name.old.editor.tutorial.LikenessBody
import io.github.some_example_name.old.editor.tutorial.TutorialFish
import io.github.some_example_name.old.editor.tutorial.TutorialLikeness
import it.unimi.dsi.fastutil.ints.Int2IntOpenHashMap
import it.unimi.dsi.fastutil.ints.IntArrayList
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Организм редактора на последней стадии — для задания со звёздочкой (TutorialLikeness): клетки последнего тика записи
 * роста на своих местах, формулы нейронов — из выращенного тела (EditorSimulationSystem.simulate оставляет его взрослым),
 * нейросвязи последнего тика по направлению сигнала (как в NeuralLinkManager: при isLink1NeuralDirected — из второй в
 * первую).
 *
 * Только чтение, раз на шаг: на геном и повтор .bug не влияет.
 */
fun editorLikenessBody(): LikenessBody {
    val editor = DIGenomeEditorContainer
    val tick = editor.lastTick
    val indices = IntArrayList()
    val types = ArrayList<String>()
    editor.cellReplay.forEachInTick(tick) { cellType, index, _, _, _, _ ->
        indices.add(index)
        types += editor.cellList[cellType.toInt()].key
    }
    val n = indices.size
    val positionOf = Int2IntOpenHashMap(n * 2).apply { defaultReturnValue(-1) }
    for (k in 0 until n) positionOf.put(indices.getInt(k), k)
    val cells = editor.cellEntity
    val formulas = Formulas.all()
    val roles = Array(n) { k ->
        val index = indices.getInt(k)
        val formula = if (cells.isNeural[index]) formulas[cells.getActivationFuncType(index)].key else null
        TutorialLikeness.role(types[k], formula)
    }
    val from = IntArrayList()
    val to = IntArrayList()
    editor.neuralLinkReplay.forEachInTick(tick) { directed, _, a, b ->
        val source = positionOf.get(if (directed) b else a)
        val target = positionOf.get(if (directed) a else b)
        if (source >= 0 && target >= 0) { from.add(source); to.add(target) }
    }
    return LikenessBody(
        types = types.toTypedArray(),
        roles = roles,
        x = FloatArray(n) { editor.particleEntity.x(indices.getInt(it)) },
        y = FloatArray(n) { editor.particleEntity.y(indices.getInt(it)) },
        linkFrom = from.toIntArray(),
        linkTo = to.toIntArray(),
    )
}

/**
 * Картинка тела для панели обучения ([w] × [h] пикселей): клетки — кружки цвета своего типа с тёмной каймой, поверх —
 * нейросвязи бирюзовыми линиями. Тело вписано целиком, с полями. Текстуру освобождает тот, кто её взял (TutorialPanel).
 */
fun likenessPicture(body: LikenessBody, w: Int, h: Int): Texture {
    val p = Pixmap(w, h, Pixmap.Format.RGBA8888)
    p.blending = Pixmap.Blending.None
    p.setColor(0f, 0f, 0f, 0f)
    p.fill()
    p.blending = Pixmap.Blending.SourceOver
    if (body.size > 0) {
        var minX = Float.MAX_VALUE; var maxX = -Float.MAX_VALUE
        var minY = Float.MAX_VALUE; var maxY = -Float.MAX_VALUE
        for (i in 0 until body.size) {
            minX = min(minX, body.x[i]); maxX = max(maxX, body.x[i])
            minY = min(minY, body.y[i]); maxY = max(maxY, body.y[i])
        }
        val margin = TutorialFish.SPACING
        val scale = min(w / (maxX - minX + 2 * margin), h / (maxY - minY + 2 * margin))
        val cx = (minX + maxX) / 2f
        val cy = (minY + maxY) / 2f
        fun px(i: Int) = (w / 2f + (body.x[i] - cx) * scale).toInt()
        // y картинки — вниз.
        fun py(i: Int) = (h / 2f - (body.y[i] - cy) * scale).toInt()
        val r = max(2, (TutorialFish.SPACING * 0.5f * scale).toInt())
        val cells = DIGenomeEditorContainer.cellList
        for (i in 0 until body.size) {
            p.setColor(0.05f, 0.05f, 0.06f, 1f)
            p.fillCircle(px(i), py(i), r)
            val type = body.types[i]
            p.setColor(if (cells.containsKey(type)) cells.byKey(type).defaultColor else Color.WHITE)
            p.fillCircle(px(i), py(i), max(1, r - max(1, r / 5)))
        }
        p.setColor(0.30f, 0.92f, 0.95f, 0.9f)
        val width = max(1, r / 4)
        for (k in 0 until body.links) {
            val a = body.linkFrom[k]; val b = body.linkTo[k]
            val x0 = px(a).toFloat(); val y0 = py(a).toFloat(); val x1 = px(b).toFloat(); val y1 = py(b).toFloat()
            val len = sqrt((x1 - x0) * (x1 - x0) + (y1 - y0) * (y1 - y0))
            val steps = max(1, len.toInt())
            for (s in 0..steps) p.fillCircle((x0 + (x1 - x0) * s / steps).toInt(), (y0 + (y1 - y0) * s / steps).toInt(), width / 2)
        }
    }
    val texture = Texture(p)
    texture.setFilter(Texture.TextureFilter.Linear, Texture.TextureFilter.Linear)
    p.dispose()
    return texture
}
