package io.github.some_example_name.old.features.editor

import com.badlogic.gdx.graphics.Color
import com.badlogic.gdx.graphics.OrthographicCamera
import com.badlogic.gdx.graphics.g2d.Batch
import com.badlogic.gdx.graphics.g2d.GlyphLayout
import com.badlogic.gdx.graphics.glutils.ShapeRenderer
import com.badlogic.gdx.math.MathUtils
import com.badlogic.gdx.math.Vector2
import com.badlogic.gdx.math.Vector3
import com.badlogic.gdx.scenes.scene2d.Actor
import com.badlogic.gdx.scenes.scene2d.Touchable
import com.badlogic.gdx.scenes.scene2d.utils.Disableable
import com.badlogic.gdx.utils.Align
import io.github.some_example_name.old.core.DIGameGlobalContainer
import io.github.some_example_name.old.core.ui.dp
import io.github.some_example_name.old.editor.di.DIGenomeEditorContainer
import com.badlogic.gdx.scenes.scene2d.Stage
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
 * «Отправить» в отчёте об ошибке. Что подсветить, решает проводник (TutorialGuide): кнопку, поле или список верхнего окна,
 * пункт раскрытого списка, клетку на поле (кольцо) или клетку, которую тянуть (кольцо и стрелка).
 *
 * Заметнее с 06.12.2026 (автор: «более жирный контур с градиентом и более навязчивое мигание»): рамка толще, вокруг неё
 * свечение — градиент от цвета рамки к прозрачному наружу и внутрь, — оно «дышит» вместе с миганием (яркость рамки
 * 30..100 % с периодом ~0.9 с, а не прежние 45..100 % за 1.2 с). Градиент — вершинными цветами треугольников
 * ShapeRenderer: на кадр это пара десятков треугольников, по цене ничего.
 *
 * Рядом с подсветкой — надпись проводника цветом рамки (GuideTarget.hint): «Зажми Ctrl», «Впиши a = 5», «Выключи».
 *
 * Рамка на кнопке окна берёт прозрачность окна и его родителей: появляется и гаснет вместе с ним (отзыв автора
 * 03.12.2026 — раньше рамка запаздывала за плавным уходом окна, как прежний кружок клетки).
 *
 * Актёр лежит поверх всех окон сцены (экран держит его последним) и ввода не принимает. Только вид: на геном, команды и
 * повтор .bug не влияет.
 */
class TutorialHighlight(
    /** Что подсветить в этом кадре: в редакторе — TutorialGuide, в мире — WorldTutorialGuide. */
    private val pick: (Stage) -> GuideTarget?,
    /** Камера поля: по ней клетка переводится в координаты сцены. В мире клеток не подсвечивают — null. */
    private val camera: OrthographicCamera?,
) : Actor() {

    private val shapes = ShapeRenderer()
    private var time = 0f
    private val corner = Vector2()
    private val world = Vector3()

    /** Что рисовать в этом кадре: прямоугольник (x, y, w, h) или кольцо (x, y, r) со стрелкой (dx, dy). */
    private var kind = NONE
    private val box = FloatArray(6)
    private var alpha = 1f

    /** Надпись проводника этого кадра; null — без надписи. */
    private var hint: String? = null
    private val layout = GlyphLayout()

    /** Цвета вершин градиента: переиспользуются, рисование без выделения памяти. */
    private val solid = Color()
    private val clear = Color()
    private val core = Color()

    init {
        touchable = Touchable.disabled
    }

    override fun act(delta: Float) {
        super.act(delta)
        time += delta
        kind = NONE
        hint = null
        val stage = stage ?: return
        val target = pick(stage) ?: return
        when (target) {
            is GuideTarget.Box -> aimAt(target.actor)
            is GuideTarget.ListItem -> aimAtItem(target)
            is GuideTarget.Ring -> aimAtCell(target.x, target.y, target.r, 0f, 0f)
            is GuideTarget.Drag -> aimAtCell(target.x, target.y, target.r, target.dx, target.dy)
        }
        if (kind != NONE) hint = target.hint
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
        val camera = camera ?: return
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
        // Мерцание: wave 0..1 с периодом ~0.9 с. Рамка — от 30 % до полной яркости, свечение дышит наружу.
        val wave = 0.5f + 0.5f * MathUtils.sin(time * 7f)
        val bright = (0.3f + 0.7f * wave) * alpha
        batch.end()
        val gl = com.badlogic.gdx.Gdx.gl
        gl.glEnable(com.badlogic.gdx.graphics.GL20.GL_BLEND)
        gl.glBlendFunc(com.badlogic.gdx.graphics.GL20.GL_SRC_ALPHA, com.badlogic.gdx.graphics.GL20.GL_ONE_MINUS_SRC_ALPHA)
        shapes.projectionMatrix = batch.projectionMatrix
        shapes.begin(ShapeRenderer.ShapeType.Filled)
        if (kind == BOX) drawBox(wave, bright) else drawRing(wave, bright)
        val hint = hint
        if (hint != null) layoutHint(hint)
        shapes.end()
        batch.begin()
        if (hint != null) drawHintText(batch, hint)
    }

    private fun drawBox(wave: Float, bright: Float) {
        val line = 5.dp()
        val pad = 3.dp()
        val x = box[0] - pad; val y = box[1] - pad; val w = box[2] + 2 * pad; val h = box[3] + 2 * pad
        shapes.setColor(FILL.r, FILL.g, FILL.b, (0.18f + 0.3f * wave) * alpha)
        shapes.rect(x, y, w, h)
        // Свечение внутрь: от рамки к середине кнопки, не дальше трети меньшей стороны.
        val inner = minOf(7.dp(), minOf(w, h) / 3f)
        band(x + inner, y + inner, w - 2 * inner, h - 2 * inner, inner, 0f, bright * 0.55f)
        // Свечение наружу: дышит от 6 до 16 dp.
        band(x - line, y - line, w + 2 * line, h + 2 * line, 6.dp() + 10.dp() * wave, bright * 0.75f, 0f)
        // Сама рамка и светлая середина в ней — так рамка «горит», а не просто цветная.
        solid.set(BORDER.r, BORDER.g, BORDER.b, bright)
        frame(x, y, w, h, 0f, line, solid)
        core.set(1f, 1f, 1f, bright * 0.7f)
        frame(x, y, w, h, line * 0.35f, line * 0.65f, core)
    }

    private fun drawRing(wave: Float, bright: Float) {
        val line = 7.dp()
        val cx = box[0]; val cy = box[1]; val r = box[2] + 4.dp()
        // Свечение внутрь кольца (к клетке) и наружу (дышит).
        ring(cx, cy, maxOf(0f, r - 6.dp()), r, 0f, bright * 0.5f)
        ring(cx, cy, r + line, r + line + 6.dp() + 12.dp() * wave, bright * 0.75f, 0f)
        ring(cx, cy, r, r + line, bright, bright)
        core.set(1f, 1f, 1f, bright * 0.7f)
        ringSolid(cx, cy, r + line * 0.35f, r + line * 0.65f, core)
        if (kind == DRAG) {
            // Стрелка «тяни»: от края кольца наружу, длиной в два диаметра; наконечник бегает вдоль неё.
            val dx = box[3]; val dy = box[4]
            val len = 4f * r
            val run = (time * 0.8f) % 1f
            val sx = cx + dx * (r + line); val sy = cy + dy * (r + line)
            val ex = sx + dx * len; val ey = sy + dy * len
            shapes.setColor(BORDER.r, BORDER.g, BORDER.b, bright)
            shapes.rectLine(sx, sy, ex, ey, line)
            val head = 3f * line
            val px = -dy; val py = dx
            shapes.triangle(ex + dx * head, ey + dy * head, ex + px * head, ey + py * head, ex - px * head, ey - py * head)
            val bx = sx + dx * len * run; val by = sy + dy * len * run
            shapes.circle(bx, by, 1.4f * line, 16)
        }
    }

    /** Сплошная рамка между отступами [inner] и [outer] наружу от прямоугольника. */
    private fun frame(x: Float, y: Float, w: Float, h: Float, inner: Float, outer: Float, color: Color) {
        shapes.color = color
        val t = outer - inner
        val x0 = x - outer; val y0 = y - outer; val w0 = w + 2 * outer; val h0 = h + 2 * outer
        shapes.rect(x0, y0, w0, t)
        shapes.rect(x0, y0 + h0 - t, w0, t)
        shapes.rect(x0, y0 + t, t, h0 - 2 * t)
        shapes.rect(x0 + w0 - t, y0 + t, t, h0 - 2 * t)
    }

    /**
     * Градиентная полоса вокруг прямоугольника (x, y, w, h) шириной [width] наружу: у прямоугольника прозрачность
     * [atRect], у внешнего края — [atEdge]. Четыре трапеции со срезанными углами — углы стыкуются без щелей.
     */
    private fun band(x: Float, y: Float, w: Float, h: Float, width: Float, atRect: Float, atEdge: Float) {
        if (w <= 0f || h <= 0f || width <= 0f) return
        solid.set(BORDER.r, BORDER.g, BORDER.b, atRect)
        clear.set(BORDER.r, BORDER.g, BORDER.b, atEdge)
        val x1 = x + w; val y1 = y + h
        val ox0 = x - width; val oy0 = y - width; val ox1 = x1 + width; val oy1 = y1 + width
        quad(x, y, x1, y, ox1, oy0, ox0, oy0)       // низ
        quad(x1, y1, x, y1, ox0, oy1, ox1, oy1)     // верх
        quad(x, y1, x, y, ox0, oy0, ox0, oy1)       // лево
        quad(x1, y, x1, y1, ox1, oy1, ox1, oy0)     // право
    }

    /** Четырёхугольник: первые две вершины — цвета [solid], вторые две — [clear]. */
    private fun quad(ax: Float, ay: Float, bx: Float, by: Float, cx: Float, cy: Float, dx: Float, dy: Float) {
        shapes.triangle(ax, ay, bx, by, cx, cy, solid, solid, clear)
        shapes.triangle(ax, ay, cx, cy, dx, dy, solid, clear, clear)
    }

    /** Кольцо от радиуса [r0] (прозрачность [a0]) до [r1] ([a1]) — градиент поперёк кольца. */
    private fun ring(cx: Float, cy: Float, r0: Float, r1: Float, a0: Float, a1: Float) {
        if (r1 <= r0) return
        solid.set(BORDER.r, BORDER.g, BORDER.b, a0)
        clear.set(BORDER.r, BORDER.g, BORDER.b, a1)
        for (i in 0 until SEGMENTS) {
            val c0 = MathUtils.cos(MathUtils.PI2 * i / SEGMENTS); val s0 = MathUtils.sin(MathUtils.PI2 * i / SEGMENTS)
            val c1 = MathUtils.cos(MathUtils.PI2 * (i + 1) / SEGMENTS); val s1 = MathUtils.sin(MathUtils.PI2 * (i + 1) / SEGMENTS)
            quad(cx + c0 * r0, cy + s0 * r0, cx + c1 * r0, cy + s1 * r0, cx + c1 * r1, cy + s1 * r1, cx + c0 * r1, cy + s0 * r1)
        }
    }

    private fun ringSolid(cx: Float, cy: Float, r0: Float, r1: Float, color: Color) {
        solid.set(color); clear.set(color)
        for (i in 0 until SEGMENTS) {
            val c0 = MathUtils.cos(MathUtils.PI2 * i / SEGMENTS); val s0 = MathUtils.sin(MathUtils.PI2 * i / SEGMENTS)
            val c1 = MathUtils.cos(MathUtils.PI2 * (i + 1) / SEGMENTS); val s1 = MathUtils.sin(MathUtils.PI2 * (i + 1) / SEGMENTS)
            quad(cx + c0 * r0, cy + s0 * r0, cx + c1 * r0, cy + s1 * r0, cx + c1 * r1, cy + s1 * r1, cx + c0 * r1, cy + s0 * r1)
        }
    }

    // ------------------------------------------------------------ надпись проводника

    /** Где надпись: x, y — левый нижний угол подложки, w, h — её размер. */
    private val hintBox = FloatArray(4)

    /**
     * Надпись над подсветкой, а если сверху нет места — под ней; по горизонтали — по центру подсветки, в пределах экрана.
     * Подложка тёмная с рамкой цвета подсветки: текст читается и на светлой кнопке, и на клетках.
     */
    private fun layoutHint(text: String) {
        val font = DIGameGlobalContainer.game.mediumFont
        layout.setText(font, text)
        val padX = 8.dp(); val padY = 5.dp()
        val w = layout.width + 2 * padX
        val h = layout.height + 2 * padY
        val gap = 10.dp()
        val cx: Float; val top: Float; val bottom: Float
        if (kind == BOX) {
            cx = box[0] + box[2] / 2f; bottom = box[1] - 3.dp() - gap; top = box[1] + box[3] + 3.dp() + gap
        } else {
            val r = box[2] + 4.dp() + 7.dp()
            cx = box[0]; bottom = box[1] - r - gap; top = box[1] + r + gap
        }
        val stageW = stage?.width ?: (cx * 2f)
        val stageH = stage?.height ?: (top + h)
        val y = if (top + h <= stageH) top else bottom - h
        val x = (cx - w / 2f).coerceIn(2.dp(), maxOf(2.dp(), stageW - w - 2.dp()))
        hintBox[0] = x; hintBox[1] = y; hintBox[2] = w; hintBox[3] = h
        shapes.setColor(0.03f, 0.07f, 0.07f, 0.92f * alpha)
        shapes.rect(x, y, w, h)
        solid.set(BORDER.r, BORDER.g, BORDER.b, alpha)
        frame(x, y, w, h, 0f, 1.5f.dp(), solid)
    }

    private fun drawHintText(batch: Batch, text: String) {
        val font = DIGameGlobalContainer.game.mediumFont
        // Цвет — в раскладке текста (GlyphLayout), шрифт общий для всей игры не перекрашивается.
        layout.setText(font, text, solid.set(BORDER.r, BORDER.g, BORDER.b, alpha), 0f, Align.left, false)
        font.draw(batch, layout, hintBox[0] + 8.dp(), hintBox[1] + 5.dp() + layout.height)
    }

    fun dispose() = shapes.dispose()

    private companion object {
        const val NONE = 0
        const val BOX = 1
        const val RING = 2
        const val DRAG = 3

        /** Отрезков в кольце: ShapeRenderer рисует круг заливкой или в 1 пиксель, толстое кольцо — четырёхугольниками. */
        const val SEGMENTS = 48

        /** Как у кнопки «Отправить» (BugReportDialog): заливка 124741, рамка 5ef5cd. */
        val FILL = Color(0x12 / 255f, 0x47 / 255f, 0x41 / 255f, 0.35f)
        val BORDER = Color.valueOf("5ef5cd")
    }
}
