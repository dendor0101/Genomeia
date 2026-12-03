package io.github.some_example_name.old.features.editor

import com.badlogic.gdx.graphics.Color
import com.badlogic.gdx.graphics.OrthographicCamera
import com.badlogic.gdx.graphics.g2d.Batch
import com.badlogic.gdx.graphics.glutils.ShapeRenderer
import com.badlogic.gdx.math.MathUtils
import com.badlogic.gdx.math.Vector2
import com.badlogic.gdx.math.Vector3
import com.badlogic.gdx.scenes.scene2d.Actor
import com.badlogic.gdx.scenes.scene2d.Touchable
import com.badlogic.gdx.scenes.scene2d.utils.Disableable
import io.github.some_example_name.old.core.ui.dp
import io.github.some_example_name.old.editor.di.DIGenomeEditorContainer
import io.github.some_example_name.old.editor.tutorial.EditorTutorial
import io.github.some_example_name.old.editor.tutorial.TutorialSkill

/** Умение уже показано обучением (или редактор открыт не обучением) — кнопки окон клетки доступны. */
fun tutorialAllows(skill: TutorialSkill): Boolean =
    DIGenomeEditorContainer.editorLogicSystem.tutorial?.allows(skill) != false

/** Кнопка окна клетки: имя для подсветки обучения и серая, если умение ещё не показано. */
fun <T : Actor> T.tutorialButton(skill: TutorialSkill, target: String): T {
    name = target
    if (!tutorialAllows(skill)) setTutorialLocked(true)
    return this
}

/** Серый приглушённый вид кнопки, которую обучение ещё не открыло (TutorialGate.kt). */
private val LOCKED_TINT = Color(0.55f, 0.55f, 0.55f, 0.5f)

/**
 * Кнопка недоступна обучением: неактивна, не принимает касаний и приглушённо-серая. Снять — `false`. Цвет актёра
 * (tint) берёт на себя только это: кнопки редактора своего цвета актёра не задают.
 */
fun Actor.setTutorialLocked(locked: Boolean) {
    if (this is Disableable) isDisabled = locked
    touchable = if (locked) Touchable.disabled else Touchable.enabled
    color.set(if (locked) LOCKED_TINT else Color.WHITE)
}

/**
 * ПОДСВЕТКА ОБУЧЕНИЯ: что нажать сейчас (просьба автора 02–03.12.2026). Бирюзовая рамка с заливкой, как у кнопки
 * «Отправить» в отчёте об ошибке, мерцает, чтобы её заметили. Что подсветить, решает проводник (TutorialGuide): кнопку,
 * поле или список верхнего окна, пункт раскрытого списка, клетку на поле (кольцо) или клетку, которую тянуть (кольцо
 * и стрелка).
 *
 * Рамка на кнопке окна берёт прозрачность окна и его родителей: появляется и гаснет вместе с ним (отзыв автора
 * 03.12.2026 — раньше рамка запаздывала за плавным уходом окна, как прежний кружок клетки).
 *
 * Актёр лежит поверх всех окон сцены (экран держит его последним) и ввода не принимает. Только вид: на геном, команды и
 * повтор .bug не влияет.
 */
class TutorialHighlight(
    tutorial: EditorTutorial,
    /** Камера поля редактора: по ней клетка переводится в координаты сцены. */
    private val camera: OrthographicCamera,
) : Actor() {

    private val guide = TutorialGuide(tutorial)
    private val shapes = ShapeRenderer()
    private var time = 0f
    private val corner = Vector2()
    private val world = Vector3()

    /** Что рисовать в этом кадре: прямоугольник (x, y, w, h) или кольцо (x, y, r) со стрелкой (dx, dy). */
    private var kind = NONE
    private val box = FloatArray(6)
    private var alpha = 1f

    init {
        touchable = Touchable.disabled
    }

    override fun act(delta: Float) {
        super.act(delta)
        time += delta
        kind = NONE
        val stage = stage ?: return
        when (val target = guide.target(stage)) {
            is GuideTarget.Box -> aimAt(target.actor)
            is GuideTarget.ListItem -> aimAtItem(target)
            is GuideTarget.Ring -> aimAtCell(target.x, target.y, target.r, 0f, 0f)
            is GuideTarget.Drag -> aimAtCell(target.x, target.y, target.r, target.dx, target.dy)
            null -> {}
        }
    }

    private fun aimAt(actor: Actor) {
        actor.localToStageCoordinates(corner.set(0f, 0f))
        box[0] = corner.x; box[1] = corner.y; box[2] = actor.width; box[3] = actor.height
        alpha = chainAlpha(actor)
        kind = BOX
    }

    /** Пункт раскрытого списка: строки идут сверху вниз по высоте пункта. */
    private fun aimAtItem(target: GuideTarget.ListItem) {
        val list = target.box.scrollPane.list
        val h = list.itemHeight
        // Пункты идут под верхним полем фона списка (List.draw).
        val top = list.style.background?.topHeight ?: 0f
        list.localToStageCoordinates(corner.set(0f, list.height - top - (target.index + 1) * h))
        box[0] = corner.x; box[1] = corner.y; box[2] = list.width; box[3] = h
        alpha = chainAlpha(list)
        kind = BOX
    }

    private fun aimAtCell(x: Float, y: Float, r: Float, dx: Float, dy: Float) {
        world.set(x, y, 0f)
        camera.project(world)
        // project — в пикселях окна; у экрана редактора сцена в пикселях (ScreenViewport).
        box[0] = world.x; box[1] = world.y; box[2] = r / camera.zoom; box[3] = dx; box[4] = dy
        alpha = 1f
        kind = if (dx != 0f || dy != 0f) DRAG else RING
    }

    /** Прозрачность актёра с родителями: окно гаснет плавно — гаснет и рамка. */
    private fun chainAlpha(actor: Actor): Float {
        var a = 1f
        var cur: Actor? = actor
        while (cur != null) { a *= cur.color.a; cur = cur.parent }
        return a
    }

    override fun draw(batch: Batch, parentAlpha: Float) {
        if (kind == NONE || alpha <= 0.01f) return
        // Мерцание: яркость рамки 0.45..1 с периодом ~1.2 с.
        val pulse = (0.725f + 0.275f * MathUtils.sin(time * 5.2f)) * alpha
        batch.end()
        val gl = com.badlogic.gdx.Gdx.gl
        gl.glEnable(com.badlogic.gdx.graphics.GL20.GL_BLEND)
        gl.glBlendFunc(com.badlogic.gdx.graphics.GL20.GL_SRC_ALPHA, com.badlogic.gdx.graphics.GL20.GL_ONE_MINUS_SRC_ALPHA)
        shapes.projectionMatrix = batch.projectionMatrix
        val line = if (kind == BOX) 3.dp() else 5.dp()
        shapes.begin(ShapeRenderer.ShapeType.Filled)
        if (kind == BOX) {
            val pad = 3.dp()
            val x = box[0] - pad; val y = box[1] - pad; val w = box[2] + 2 * pad; val h = box[3] + 2 * pad
            shapes.setColor(FILL.r, FILL.g, FILL.b, FILL.a * pulse)
            shapes.rect(x, y, w, h)
            shapes.setColor(BORDER.r, BORDER.g, BORDER.b, pulse)
            shapes.rect(x, y, w, line)
            shapes.rect(x, y + h - line, w, line)
            shapes.rect(x, y, line, h)
            shapes.rect(x + w - line, y, line, h)
        } else {
            val cx = box[0]; val cy = box[1]; val r = box[2] + 4.dp()
            shapes.setColor(BORDER.r, BORDER.g, BORDER.b, pulse)
            // Кольцо — 48 отрезков толщиной line: ShapeRenderer рисует круги только заливкой или в 1 пиксель.
            val segments = 48
            for (i in 0 until segments) {
                val a0 = MathUtils.PI2 * i / segments
                val a1 = MathUtils.PI2 * (i + 1) / segments
                shapes.rectLine(cx + MathUtils.cos(a0) * r, cy + MathUtils.sin(a0) * r, cx + MathUtils.cos(a1) * r, cy + MathUtils.sin(a1) * r, line)
            }
            if (kind == DRAG) {
                // Стрелка «тяни»: от края кольца наружу, длиной в два диаметра; наконечник бегает вдоль неё.
                val dx = box[3]; val dy = box[4]
                val len = 4f * r
                val run = (time * 0.8f) % 1f
                val sx = cx + dx * r; val sy = cy + dy * r
                val ex = sx + dx * len; val ey = sy + dy * len
                shapes.rectLine(sx, sy, ex, ey, line)
                val head = 4f * line
                val px = -dy; val py = dx
                shapes.triangle(ex + dx * head, ey + dy * head, ex + px * head, ey + py * head, ex - px * head, ey - py * head)
                val bx = sx + dx * len * run; val by = sy + dy * len * run
                shapes.circle(bx, by, 1.6f * line, 12)
            }
        }
        shapes.end()
        batch.begin()
    }

    fun dispose() = shapes.dispose()

    private companion object {
        const val NONE = 0
        const val BOX = 1
        const val RING = 2
        const val DRAG = 3

        /** Как у кнопки «Отправить» (BugReportDialog): заливка 124741, рамка 5ef5cd. */
        val FILL = Color(0x12 / 255f, 0x47 / 255f, 0x41 / 255f, 0.35f)
        val BORDER = Color.valueOf("5ef5cd")
    }
}
