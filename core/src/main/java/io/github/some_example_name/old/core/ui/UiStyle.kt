package io.github.some_example_name.old.core.ui

import com.badlogic.gdx.Gdx
import com.badlogic.gdx.graphics.Color
import com.badlogic.gdx.graphics.Pixmap
import com.badlogic.gdx.graphics.Texture
import com.badlogic.gdx.graphics.Texture.TextureFilter
import com.badlogic.gdx.graphics.g2d.Batch
import com.badlogic.gdx.graphics.g2d.NinePatch
import com.badlogic.gdx.graphics.g2d.TextureRegion
import com.badlogic.gdx.scenes.scene2d.Actor
import com.badlogic.gdx.scenes.scene2d.InputEvent
import com.badlogic.gdx.scenes.scene2d.InputListener
import com.badlogic.gdx.scenes.scene2d.ui.List
import com.badlogic.gdx.scenes.scene2d.ui.ScrollPane
import com.badlogic.gdx.scenes.scene2d.ui.SelectBox
import com.badlogic.gdx.scenes.scene2d.ui.Slider
import com.badlogic.gdx.scenes.scene2d.utils.ChangeListener
import com.badlogic.gdx.scenes.scene2d.utils.NinePatchDrawable
import com.badlogic.gdx.scenes.scene2d.utils.TextureRegionDrawable
import com.badlogic.gdx.utils.FloatArray
import com.badlogic.gdx.utils.Scaling
import com.kotcrab.vis.ui.VisUI
import com.kotcrab.vis.ui.widget.VisImageButton
import com.kotcrab.vis.ui.widget.VisSlider
import com.kotcrab.vis.ui.widget.VisTextField
import com.kotcrab.vis.ui.widget.VisTextButton
import com.kotcrab.vis.ui.widget.VisWindow
import io.github.some_example_name.old.core.DIGameGlobalContainer.game
import io.github.some_example_name.old.game.MyGame
import kotlin.jvm.java

val STYLE_DARK = Color(0.5f, 0.5f, 0.5f, 1.00f)
val STYLE_BLACK = Color(0.0f, 0.0f, 0.0f, 1.00f)
val STYLE_BEIGE = Color(0.84f, 0.77f, 0.62f, 1.00f)
val STYLE_BEIGE_BLACK = Color(0.44f, 0.37f, 0.22f, 1.00f)
private val BTN_UP  = Color(0.16f, 0.16f, 0.18f, 0.82f)
private val BTN_OVR = Color(0.28f, 0.27f, 0.30f, 0.90f)
private val BTN_DWN = Color(0.38f, 0.37f, 0.42f, 0.95f)
private val BTN_CHK = Color(0.40f, 0.36f, 0.26f, 0.95f)

fun fillRoundedRect(p: Pixmap, x: Int, y: Int, w: Int, h: Int, r: Int) {
    if (r <= 0) { p.fillRectangle(x, y, w, h); return }
    p.fillRectangle(x + r, y,     w - 2 * r, h)
    p.fillRectangle(x,     y + r, w,         h - 2 * r)
    p.fillCircle(x + r,         y + r,         r)
    p.fillCircle(x + w - r - 1, y + r,         r)
    p.fillCircle(x + r,         y + h - r - 1, r)
    p.fillCircle(x + w - r - 1, y + h - r - 1, r)
}

private fun linearTex(p: Pixmap, textures: MutableList<Texture>): Texture {
    val t = Texture(p)
    t.setFilter(TextureFilter.Linear, TextureFilter.Linear)
    p.dispose()
    textures += t
    return t
}

// 64×64 NinePatch with linear filtering — smooth rounded corners at any display size
fun makeStyledNP(fill: Color, border: Color, textures: MutableList<Texture>): NinePatchDrawable {
    val sz = 64; val r = 14; val bw = 2
    val p = Pixmap(sz, sz, Pixmap.Format.RGBA8888)
    p.blending = Pixmap.Blending.None
    p.setColor(0f, 0f, 0f, 0f); p.fill()
    p.setColor(border); fillRoundedRect(p, 0,  0,  sz,          sz,          r)
    p.setColor(fill);   fillRoundedRect(p, bw, bw, sz - 2 * bw, sz - 2 * bw, r - bw)
    return NinePatchDrawable(NinePatch(linearTex(p, textures), r, r, r, r))
}

/**
 * @param toggle  true = distinct checked/on visual (pause, draw rays, etc.)
 */
fun makeStyledButton(text: String, game: MyGame, textures: MutableList<Texture>, toggle: Boolean = false): VisTextButton {
    val style = VisTextButton.VisTextButtonStyle()   // fresh — no VisUI skin artifacts
    style.font          = game.buttonFont
    style.fontColor     = Color(STYLE_BEIGE)
    style.overFontColor = Color.WHITE
    style.downFontColor = Color.WHITE
    style.up   = makeStyledNP(BTN_UP,  Color(STYLE_BEIGE).also { it.a = 0.75f }, textures)
    style.over = makeStyledNP(BTN_OVR, Color(STYLE_BEIGE), textures)
    style.down = makeStyledNP(BTN_DWN, Color.WHITE, textures)
    if (toggle) {
        style.checked          = makeStyledNP(BTN_CHK, Color(STYLE_BEIGE), textures)
        style.checkedFontColor = Color.WHITE
    }
    val d = uiDensity
    return object : VisTextButton(text, style) {
        override fun getPrefHeight() = maxOf(super.getPrefHeight(), 48.dp())
    }.also { it.pad(4f * d, 8f * d, 4f * d, 8f * d) }
}

/**
 * Кнопка-значок в рамке makeStyledButton. [icon] — имя значка из скина VisUI ("icon-trash"),
 * он красится в цвет надписей кнопок, а при наведении и нажатии белеет, как их текст.
 */
fun makeStyledIconButton(icon: String, textures: MutableList<Texture>): VisImageButton {
    val skin = VisUI.getSkin()
    val style = VisImageButton.VisImageButtonStyle()
    style.up   = makeStyledNP(BTN_UP,  Color(STYLE_BEIGE).also { it.a = 0.75f }, textures)
    style.over = makeStyledNP(BTN_OVR, Color(STYLE_BEIGE), textures)
    style.down = makeStyledNP(BTN_DWN, Color.WHITE, textures)
    style.imageUp   = skin.newDrawable(icon, STYLE_BEIGE)
    style.imageOver = skin.newDrawable(icon, Color.WHITE)
    style.imageDown = style.imageOver
    return VisImageButton(style).also { it.image.setScaling(Scaling.fit) }
}

/**
 * Кнопка-значок в рамке makeStyledButton со своей картинкой. [icon] — белый значок на
 * прозрачном (см. HudIcons): кнопка красит его, как makeStyledIconButton выше. [checkedIcon]
 * делает кнопку переключателем: включённая показывает его (пауза ↔ «играть»).
 */
fun makeStyledIconButton(
    icon: TextureRegion,
    textures: MutableList<Texture>,
    checkedIcon: TextureRegion? = null,
    smoothBorder: Boolean = false
): VisImageButton {
    val style = VisImageButton.VisImageButtonStyle()
    val background = if (smoothBorder) ::makeSmoothStyledNP else ::makeStyledNP
    style.up   = background(BTN_UP,  Color(STYLE_BEIGE).also { it.a = 0.75f }, textures)
    style.over = background(BTN_OVR, Color(STYLE_BEIGE), textures)
    style.down = background(BTN_DWN, Color.WHITE, textures)
    val drawable = TextureRegionDrawable(icon)
    style.imageUp   = drawable.tint(STYLE_BEIGE)
    style.imageOver = drawable.tint(Color.WHITE)
    style.imageDown = style.imageOver
    if (checkedIcon != null) {
        val checked = TextureRegionDrawable(checkedIcon)
        style.imageChecked = checked.tint(STYLE_BEIGE)
        style.imageCheckedOver = checked.tint(Color.WHITE)
    }
    return VisImageButton(style).also { it.image.setScaling(Scaling.fit) }
}

/**
 * Кнопка-значок в рамке makeStyledButton со значком своего цвета: [tint] умножается на цвета значка — белый значок
 * становится цвета [tint] («Отменить» красная, «Вернуть» зелёная), цветной с Color.WHITE остаётся своих цветов.
 * Недоступная — значок серый. [toggle] — переключатель: включённый на подсвеченной подложке, как у makeStyledButton.
 */
fun makeTintedIconButton(icon: TextureRegion, textures: MutableList<Texture>, tint: Color, toggle: Boolean = false): VisImageButton {
    val style = VisImageButton.VisImageButtonStyle()
    style.up   = makeStyledNP(BTN_UP,  Color(STYLE_BEIGE).also { it.a = 0.75f }, textures)
    style.over = makeStyledNP(BTN_OVR, Color(STYLE_BEIGE), textures)
    style.down = makeStyledNP(BTN_DWN, Color.WHITE, textures)
    if (toggle) style.checked = makeStyledNP(BTN_CHK, Color.WHITE, textures)
    val drawable = TextureRegionDrawable(icon)
    style.imageUp = drawable.tint(tint)
    style.imageDisabled = drawable.tint(Color(0.45f, 0.45f, 0.45f, 0.6f))
    return VisImageButton(style).also { it.image.setScaling(Scaling.fit) }
}

// ── Dialog window rounded corners ───────────────────────────────────────────

private var _dialogBgDrawable: NinePatchDrawable? = null

private fun getDialogBackground(): NinePatchDrawable {
    if (_dialogBgDrawable == null) {
        // Полностью та же окантовка, что и у кнопок/SelectBox
        // (бежевая рамка + тёмная заливка + скруглённые углы)
        _dialogBgDrawable = makeStyledNP(
            fill = Color(0.10f, 0.10f, 0.12f, 0.97f),
            border = Color(STYLE_BEIGE).also { it.a = 0.82f },
            textures = mutableListOf()
        )
    }
    return _dialogBgDrawable!!
}

fun VisWindow.roundCorners() {
    val d = uiDensity
    val side = 16f * d

    // Only replace the background drawable — do NOT call setStyle(), which would
    // overwrite subclass-specific style objects (e.g. ColorPickerStyle).
    setBackground(getDialogBackground())

    // Pad title bar (title text + X button) away from rounded corners
    getTitleTable().apply {
        padLeft(side);  padRight(side)
        padTop(8f * d); padBottom(8f * d)
    }
    // Expand padTop so the window allocates enough room for the padded title table
    padTop(padTop + 16f * d)

    // Pad the content area on remaining three sides
    padLeft(side); padRight(side); padBottom(side)
}

// ── Slider ──────────────────────────────────────────────────────────────────


/** Ищет ближайшего предка нужного типа */
fun Actor.findAncestorScrollPane(): ScrollPane? {
    var current: Actor? = this.parent
    while (current != null) {
        if (current is ScrollPane) return current
        current = current.parent
    }
    return null
}

/** Автоматически отключает flickScroll у родительского ScrollPane пока тянут слайдер */
fun Slider.disableParentFlickScrollWhileDragging() {
    addListener(object : InputListener() {
        override fun touchDown(
            event: InputEvent?, x: Float, y: Float, pointer: Int, button: Int
        ): Boolean {
            findAncestorScrollPane()?.setFlickScroll(false)
            return false // не поглощаем событие — слайдер должен работать!
        }

        override fun touchUp(
            event: InputEvent?, x: Float, y: Float, pointer: Int, button: Int
        ) {
            findAncestorScrollPane()?.setFlickScroll(true)
        }
    })
}

fun Slider.disableScrollWhileDragging() {
    this.addListener(object : ChangeListener() {
        override fun changed(event: ChangeEvent?, actor: Actor?) {
        }
    })

    this.addListener(object : InputListener() {
        override fun touchDown(event: InputEvent?, x: Float, y: Float, pointer: Int, button: Int): Boolean {
            findAncestorScrollPane()?.setFlickScroll(false)
            return true
        }

        override fun touchUp(event: InputEvent?, x: Float, y: Float, pointer: Int, button: Int) {
            findAncestorScrollPane()?.setFlickScroll(true)
        }

        override fun touchDragged(event: InputEvent?, x: Float, y: Float, pointer: Int) {
        }
    })
}

fun makeStyledSlider(
    min: Float, max: Float, step: Float, vertical: Boolean,
    textures: MutableList<Texture>
): VisSlider {
    val d = uiDensity

    // Track: 64×8, pill-shaped, linear filtered
    val tW = 64; val tH = 8
    val tp = Pixmap(tW, tH, Pixmap.Format.RGBA8888)
    tp.blending = Pixmap.Blending.None
    tp.setColor(0f, 0f, 0f, 0f); tp.fill()
    tp.setColor(Color(0.30f, 0.27f, 0.20f, 0.55f))
    fillRoundedRect(tp, 0, 0, tW, tH, tH / 2)
    val trackTex = linearTex(tp, textures)

    // Filled portion before knob
    val fp = Pixmap(tW, tH, Pixmap.Format.RGBA8888)
    fp.blending = Pixmap.Blending.None
    fp.setColor(0f, 0f, 0f, 0f); fp.fill()
    fp.setColor(Color(STYLE_BEIGE).also { it.a = 0.65f })
    fillRoundedRect(fp, 0, 0, tW, tH, tH / 2)
    val fillTex = linearTex(fp, textures)

    // Knob: 64×64 high-res circle, displayed at 20dp — linear filter = smooth
    val kSz = 64
    val kp = Pixmap(kSz, kSz, Pixmap.Format.RGBA8888)
    kp.blending = Pixmap.Blending.None
    kp.setColor(0f, 0f, 0f, 0f); kp.fill()
    kp.setColor(Color(STYLE_BEIGE));            kp.fillCircle(kSz / 2, kSz / 2, kSz / 2 - 1)
    kp.setColor(Color(0.22f, 0.20f, 0.15f, 1f)); kp.fillCircle(kSz / 2, kSz / 2, kSz / 2 - 8)
    val knobTex = linearTex(kp, textures)

    // Display sizes (density-scaled, independent of texture resolution)
    val trackH  = 6f  * d
    val knobSz  = 20f * d

    val trackD = NinePatchDrawable(NinePatch(trackTex, tH / 2, tH / 2, 0, 0)).also { it.minHeight = trackH }
    val fillD  = NinePatchDrawable(NinePatch(fillTex,  tH / 2, tH / 2, 0, 0)).also { it.minHeight = trackH }
    val knobD  = TextureRegionDrawable(TextureRegion(knobTex)).also {
        it.minWidth  = knobSz
        it.minHeight = knobSz
    }

    val style = Slider.SliderStyle()
    style.background = trackD
    style.knobBefore = fillD
    style.knob       = knobD
    style.knobOver   = knobD
    style.knobDown   = knobD

    val slider = object : VisSlider(min, max, step, vertical, style) {
        override fun getPrefHeight() = maxOf(super.getPrefHeight(), 48.dp())
    }

    // === ВОТ ЭТА СТРОКА РЕШАЕТ ВСЁ АВТОМАТИЧЕСКИ ===
    slider.disableScrollWhileDragging()

    return slider
}

fun makeStyledSlider(min: Float, max: Float, step: Float, vertical: Boolean): VisSlider =
    makeStyledSlider(min, max, step, vertical, mutableListOf())

// ── TextField ────────────────────────────────────────────────────────────────

fun makeStyledTextFieldStyle(game: MyGame, textures: MutableList<Texture>): VisTextField.VisTextFieldStyle {
    val sz = 64
    val r = 14
    val bw = 2

    val np = Pixmap(sz, sz, Pixmap.Format.RGBA8888)
    np.blending = Pixmap.Blending.None
    np.setColor(0f, 0f, 0f, 0f); np.fill()
    np.setColor(Color(STYLE_BEIGE).also { it.a = 0.45f }); fillRoundedRect(np, 0, 0, sz, sz, r)
    np.setColor(Color(0.12f, 0.12f, 0.14f, 0.90f)); fillRoundedRect(np, bw, bw, sz - 2 * bw, sz - 2 * bw, r - bw)
    val bgTex = linearTex(np, textures)

    val fp = Pixmap(sz, sz, Pixmap.Format.RGBA8888)
    fp.blending = Pixmap.Blending.None
    fp.setColor(0f, 0f, 0f, 0f); fp.fill()
    fp.setColor(Color(STYLE_BEIGE)); fillRoundedRect(fp, 0, 0, sz, sz, r)
    fp.setColor(Color(0.15f, 0.14f, 0.17f, 0.95f)); fillRoundedRect(fp, bw, bw, sz - 2 * bw, sz - 2 * bw, r - bw)
    val focusTex = linearTex(fp, textures)

    val cp = Pixmap(2, 32, Pixmap.Format.RGBA8888)
    cp.setColor(Color(STYLE_BEIGE)); cp.fill()
    val cursorTex = linearTex(cp, textures)

    val sp = Pixmap(1, 1, Pixmap.Format.RGBA8888)
    sp.setColor(Color(STYLE_BEIGE).also { it.a = 0.28f }); sp.fill()
    val selTex = linearTex(sp, textures)

    val style = VisTextField.VisTextFieldStyle()
    val bgDrawable = NinePatchDrawable(NinePatch(bgTex, r, r, r, r))
    val focusDrawable = NinePatchDrawable(NinePatch(focusTex, r, r, r, r))

    val bgPatch = bgDrawable.patch
    val focusPatch = focusDrawable.patch
    focusPatch.setLeftWidth(bgPatch.leftWidth)
    focusPatch.setRightWidth(bgPatch.rightWidth)
    focusPatch.setTopHeight(bgPatch.topHeight)
    focusPatch.setBottomHeight(bgPatch.bottomHeight)

    style.background = bgDrawable
    style.focusedBackground = focusDrawable
    style.font = game.largeFont
    style.fontColor = Color(STYLE_BEIGE)
    style.focusedFontColor = Color.WHITE
    style.cursor = TextureRegionDrawable(TextureRegion(cursorTex))
    style.selection = TextureRegionDrawable(TextureRegion(selTex))

    return style
}

fun makeStyledTextField(game: MyGame, textures: MutableList<Texture>): VisTextField {
    val style = makeStyledTextFieldStyle(game, textures)

    val field = object : VisTextField("", style) {
        override fun letterUnderCursor(x: Float): Int {
            var xx = x
            try {
                val textOffsetField = javaClass.superclass.getDeclaredField("textOffset").apply { isAccessible = true }
                val fontOffsetField = javaClass.superclass.getDeclaredField("fontOffset").apply { isAccessible = true }
                val visibleTextStartField = javaClass.superclass.getDeclaredField("visibleTextStart").apply { isAccessible = true }
                val glyphPositionsField = javaClass.superclass.getDeclaredField("glyphPositions").apply { isAccessible = true }

                val textOffset = textOffsetField.getFloat(this)
                val fontOffset = fontOffsetField.getFloat(this)
                val visibleTextStart = visibleTextStartField.getInt(this)
                val glyphPositions = glyphPositionsField.get(this) as FloatArray

                xx -= textOffset + fontOffset - style.font.getData().cursorX - glyphPositions.get(visibleTextStart)
                xx -= style.background.getLeftWidth()

                val n = glyphPositions.size
                val positions = glyphPositions.items
                for (i in 1 until n) {
                    if (positions[i] > xx) {
                        return if (positions[i] - xx <= xx - positions[i - 1]) i else i - 1
                    }
                }
            } catch (_: Exception) {
                return super.letterUnderCursor(x)
            }
            return super.letterUnderCursor(x)
        }
    }
    return field
}

fun makeCleanSelectBoxStyle(): SelectBox.SelectBoxStyle {
    val base = VisUI.getSkin().get("default", SelectBox.SelectBoxStyle::class.java)
    val style = SelectBox.SelectBoxStyle(base)

    val d = uiDensity

    // === Главный фон SelectBox ===
    val bg = makeStyledNP(
        fill = BTN_UP,
        border = Color(STYLE_BEIGE).also { it.a = 0.75f },
        textures = mutableListOf()
    )
    bg.minWidth = 180f * d
    bg.minHeight = 38f * d
    style.background = bg

    style.font = game.buttonFont
    style.fontColor = STYLE_BEIGE
    style.overFontColor = Color.WHITE
    style.disabledFontColor = Color(0.5f, 0.5f, 0.5f, 1f)

    // === Выпадающий список — БЕЗ внешней окантовки ===
    // Создаём фон только с заливкой (без border)
    val listBgPixmap = Pixmap(64, 64, Pixmap.Format.RGBA8888).apply {
        blending = Pixmap.Blending.None
        setColor(0f, 0f, 0f, 0f); fill()
        setColor(Color(0.06f, 0.06f, 0.08f, 0.98f))
        fillRoundedRect(this, 0, 0, 64, 64, 12)
    }
    val listBgTex = linearTex(listBgPixmap, mutableListOf())
    val listBg = NinePatchDrawable(NinePatch(listBgTex, 12, 12, 12, 12))

    // Highlight выбранного элемента
    val itemHighlight = makeStyledNP(
        fill = Color(0.30f, 0.27f, 0.23f, 0.95f),
        border = Color(STYLE_BEIGE).also { it.a = 0.7f },
        textures = mutableListOf()
    )

    val listStyle = List.ListStyle(base.listStyle).apply {
        background = listBg
        font = game.buttonFont
        fontColorSelected = Color.WHITE
        fontColorUnselected = STYLE_BEIGE

        selection = itemHighlight
        over = itemHighlight
        down = itemHighlight
    }

    style.listStyle = listStyle

    style.scrollStyle = ScrollPane.ScrollPaneStyle(base.scrollStyle).apply {
        background = listBg
    }

    return style
}


// === Левая стрелка для кнопки Home ===
private fun createLeftArrowTextureRegion(): TextureRegion {
    val sz = 64
    val p = Pixmap(sz, sz, Pixmap.Format.RGBA8888)
    p.blending = Pixmap.Blending.None
    p.setColor(0f, 0f, 0f, 0f)
    p.fill()

    p.setColor(STYLE_BEIGE)

    val cx = sz / 2f
    val cy = sz / 2f
    val headSize = 20f
    val shaftThickness = 7f
    val shaftLength = 22f

    // Вертикальная черта (стержень стрелки)
    p.fillRectangle(
        (cx - shaftThickness / 2f).toInt(),
        (cy - shaftLength / 2f).toInt(),
        shaftThickness.toInt(),
        shaftLength.toInt()
    )

    // Треугольник-остриё стрелки (влево)
    val triangle = floatArrayOf(
        cx - 6f, cy - headSize,           // верхняя точка
        cx - 6f, cy + headSize,           // нижняя точка
        cx - 6f - headSize, cy            // остриё слева
    )
    p.fillTriangle(
        triangle[0].toInt(), triangle[1].toInt(),
        triangle[2].toInt(), triangle[3].toInt(),
        triangle[4].toInt(), triangle[5].toInt()
    )

    val tex = Texture(p)
    tex.setFilter(TextureFilter.Linear, TextureFilter.Linear)
    p.dispose()

    return TextureRegion(tex)
}

class StyledLeftArrowButton : VisTextButton("", makeCleanButtonStyle()) {
    override fun getPrefWidth() = 48.dp()
    override fun getPrefHeight() = 48.dp()

    companion object {
        private val arrowRegion: TextureRegion by lazy {
            createLeftArrowTextureRegion()
        }
        private const val ARROW_SIZE = 32f
    }

    override fun draw(batch: Batch, parentAlpha: Float) {
        super.draw(batch, parentAlpha)

        // Центрируем стрелку внутри кнопки
        val arrowSize = ARROW_SIZE.dp()
        val arrowX = x + (width - arrowSize) / 1.6f
        val arrowY = y + (height - arrowSize) / 2f

        batch.draw(arrowRegion, arrowX, arrowY, arrowSize, arrowSize)
    }
}

/** Вспомогательная функция для создания чистого стиля кнопки (аналог makeCleanSelectBoxStyle) */
private fun makeCleanButtonStyle(): VisTextButton.VisTextButtonStyle {
    val style = VisTextButton.VisTextButtonStyle()
    style.font = game.buttonFont          // или Fonts.button
    style.fontColor = Color(STYLE_BEIGE)
    style.overFontColor = Color.WHITE
    style.downFontColor = Color.WHITE

    style.up   = makeStyledNP(BTN_UP,  Color(STYLE_BEIGE).also { it.a = 0.75f }, mutableListOf())
    style.over = makeStyledNP(BTN_OVR, Color(STYLE_BEIGE), mutableListOf())
    style.down = makeStyledNP(BTN_DWN, Color.WHITE, mutableListOf())

    return style
}
