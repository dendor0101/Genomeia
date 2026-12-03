package io.github.some_example_name.old.features.editor.dialog

import com.badlogic.gdx.graphics.Color
import com.badlogic.gdx.graphics.Texture
import com.badlogic.gdx.graphics.g2d.Batch
import com.badlogic.gdx.scenes.scene2d.Stage
import com.badlogic.gdx.scenes.scene2d.ui.Cell
import com.badlogic.gdx.scenes.scene2d.ui.Widget
import com.kotcrab.vis.ui.widget.VisTable
import io.github.some_example_name.old.core.ui.dp
import io.github.some_example_name.old.editor.di.DIGenomeEditorContainer
import io.github.some_example_name.old.systems.render.DebugCellIcons

/**
 * Клетка в окне клетки редактора генома — так, как её рисует отладочный шейдер на поле: тип с рисунком, свой цвет,
 * стрелка, жгутик или луч по направлению (DebugCellIcons.customIcon).
 *
 * Отзыв тестера 02.12.2026: прежний кружок (свой шейдер) на клетку поля не походил и рисовался без прозрачности
 * окна — появлялся раньше окна и исчезал позже его плавного ухода. Здесь картинка — обычная текстура, она рисуется с
 * прозрачностью родителя и появляется и исчезает вместе с окном.
 *
 * Цена: снимок клетки в свой буфер только при смене типа, цвета или угла (в [act], вне отрисовки пакета) — не каждый
 * кадр: у отладочного вида один внутренний буфер под размер цели, и снимок каждый кадр вперемешку с полем редактора
 * пересоздавал бы его дважды за кадр. Поэтому рисунок клетки в окне стоит, а не течёт, как на поле.
 */
class CellPreviewWidget(cellTypeKey: String, cellColor: Color, angle: Float?) : Widget() {
    private var typeKey = cellTypeKey
    private val cellColor = Color(cellColor)
    private var angle = angle
    private var dirty = true
    private var texture: Texture? = null
    private var icons: DebugCellIcons? = null

    fun setCellType(key: String) {
        if (key == typeKey) return
        typeKey = key
        dirty = true
    }

    fun setCellColor(color: Color) {
        if (color == cellColor) return
        cellColor.set(color)
        dirty = true
    }

    /** Угол направления в радианах мира; null — клетка без направления. */
    fun setAngle(angle: Float?) {
        if (angle == this.angle) return
        this.angle = angle
        dirty = true
    }

    override fun act(delta: Float) {
        super.act(delta)
        if (dirty && stage != null) redraw()
    }

    private fun redraw() {
        dirty = false
        val list = DIGenomeEditorContainer.cellList
        val type = list.indexOfKey(typeKey)
        texture?.dispose()
        texture = null
        // Тип от мода, которого нет, — без картинки, как и в списке типов.
        if (type < 0) return
        val icons = icons ?: DebugCellIcons(list, SIZE_PX, transparent = true).also { icons = it }
        texture = icons.customIcon(type, cellColor.toIntBits(), angle, EXTENT)
    }

    override fun draw(batch: Batch, parentAlpha: Float) {
        validate()
        val texture = texture ?: return
        val previous = batch.packedColor
        batch.setColor(color.r, color.g, color.b, color.a * parentAlpha)
        batch.draw(texture, x, y, width, height)
        batch.packedColor = previous
    }

    override fun getPrefWidth() = PREF_DP.dp()
    override fun getPrefHeight() = PREF_DP.dp()

    /** Окно ушло со сцены — снимки больше не нужны; вернётся — нарисуются заново. */
    override fun setStage(stage: Stage?) {
        if (stage == null) {
            texture?.dispose()
            texture = null
            icons?.dispose()
            icons = null
            dirty = true
        }
        super.setStage(stage)
    }

    private companion object {
        const val PREF_DP = 110f

        /** Сторона снимка: виджет 110 dp на плотных экранах — до ~300 пикселей. */
        val SIZE_PX: Int get() = (PREF_DP.dp() * 1.25f).toInt().coerceIn(64, 384)

        /**
         * Поле снимка ±EXTENT при радиусе клетки 0.5: клетка — чуть больше половины стороны, рисунок типа виден.
         * Стрелка (до 0.9 от центра) помещается целиком; жгутик и луч длиннее и обрезаются у края, но направление
         * по ним видно. Поле одно на все типы: клетка не меняется в размере при смене типа (при 1.25 под жгутик
         * клетка выходила точкой — замер 02.12 на ПК, 40 пикселей на 100 dp).
         */
        const val EXTENT = 0.95f
    }
}

fun VisTable.visCellPreview(
    cellTypeKey: String,
    cellColor: Color,
    angle: Float? = null,
    cellInit: (Cell<CellPreviewWidget>.() -> Unit) = {}
): CellPreviewWidget {
    val widget = CellPreviewWidget(cellTypeKey, cellColor, angle)
    val cell = add(widget).size(widget.prefWidth, widget.prefHeight)
    cellInit(cell)
    return widget
}
