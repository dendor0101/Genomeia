package io.github.some_example_name.old.features.menu

import com.badlogic.gdx.graphics.Color
import com.badlogic.gdx.graphics.Pixmap
import com.badlogic.gdx.graphics.Texture
import com.badlogic.gdx.graphics.g2d.TextureRegion
import com.badlogic.gdx.math.Interpolation
import com.badlogic.gdx.scenes.scene2d.Actor
import com.badlogic.gdx.scenes.scene2d.actions.Actions
import com.badlogic.gdx.scenes.scene2d.ui.Button
import com.badlogic.gdx.scenes.scene2d.ui.Cell
import com.badlogic.gdx.scenes.scene2d.ui.Image
import com.badlogic.gdx.scenes.scene2d.ui.Label
import com.badlogic.gdx.scenes.scene2d.ui.Table
import com.badlogic.gdx.scenes.scene2d.utils.ChangeListener
import com.badlogic.gdx.scenes.scene2d.utils.TextureRegionDrawable
import com.badlogic.gdx.utils.Align
import com.kotcrab.vis.ui.widget.VisLabel
import io.github.some_example_name.old.core.DIGameGlobalContainer.bundle
import io.github.some_example_name.old.core.DIGameGlobalContainer.game
import io.github.some_example_name.old.core.ui.STYLE_BEIGE
import io.github.some_example_name.old.core.ui.makeSmoothStyledNP
import io.github.some_example_name.old.core.ui.uiDensity
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/**
 * Плашка «Оцените на itch.io» в главном меню: пять золотых звёзд, заголовок и строка о том,
 * зачем это проекту. Вся плашка — одна кнопка, нажатие уходит командой [MenuIntent.RateGame].
 *
 * Зачем отдельная плашка, а не ещё одна кнопка в столбце: обычная кнопка теряется среди семи
 * таких же, а здесь золото и звёзды отличают её от навигации с первого взгляда. Первой в
 * столбце она не стоит: «Запуск симуляции» остаётся главным действием меню. На широком экране
 * плашка в правом нижнем углу (в столбце она выталкивала меню за край окна 1280×720), на
 * узком — под столбцом, где на телефоне в портрете есть место (см. MenuScreen).
 *
 * Текстуры (рамка трёх состояний и звезда) создаются один раз на экран — [RateBannerStyle]
 * живёт в поле экрана, потому что compose() пересобирает виджеты на каждом resize.
 */
internal class RateBannerStyle(textures: MutableList<Texture>) {

    val button = Button.ButtonStyle().apply {
        up = makeSmoothStyledNP(FILL_UP, BORDER_UP, textures)
        over = makeSmoothStyledNP(FILL_OVER, BORDER_OVER, textures)
        down = makeSmoothStyledNP(FILL_DOWN, Color.WHITE, textures)
    }

    val star: TextureRegion = TextureRegion(makeStarTexture(textures))

    private companion object {
        val FILL_UP = Color(0.19f, 0.15f, 0.07f, 0.88f)
        val FILL_OVER = Color(0.27f, 0.21f, 0.09f, 0.93f)
        val FILL_DOWN = Color(0.36f, 0.28f, 0.12f, 0.96f)
        val BORDER_UP = Color(1f, 0.80f, 0.30f, 0.85f)
        val BORDER_OVER = Color(1f, 0.88f, 0.45f, 1f)
    }
}

/**
 * Добавляет плашку в таблицу; ширину и отступы задаёт вызывающий через ячейку.
 * [onClick] — собрать команду, сам экран ничего не меняет.
 */
internal fun Table.rateBanner(style: RateBannerStyle, onClick: () -> Unit): Cell<Button> {
    val d = uiDensity
    val banner = Button(style.button)
    banner.pad(10f * d, 14f * d, 12f * d, 14f * d)

    val stars = Table()
    for (i in 0 until STAR_COUNT) {
        stars.add(PulsingStar(style.star, i)).size(STAR_SIZE * d).pad(0f, 3f * d, 0f, 3f * d)
    }
    banner.add(stars).padBottom(6f * d)
    banner.row()

    val title = VisLabel(bundle.get("menu.rate.title"), Label.LabelStyle(game.buttonFont, TITLE))
    title.setAlignment(Align.center)
    title.wrap = true
    banner.add(title).growX()
    banner.row()

    val text = VisLabel(bundle.get("menu.rate.text"), Label.LabelStyle(game.mediumFont, STYLE_BEIGE))
    text.setAlignment(Align.center)
    text.wrap = true
    banner.add(text).growX().padTop(4f * d)

    banner.addListener(object : ChangeListener() {
        override fun changed(event: ChangeEvent?, actor: Actor?) = onClick()
    })
    return add(banner)
}

/**
 * Звезда, которая раз в пару секунд подпрыгивает — волной по всем пяти, чтобы плашку
 * заметили, но не мигала без остановки. Это только вид меню: ни журнала, ни мира не касается.
 */
private class PulsingStar(region: TextureRegion, index: Int) : Image(TextureRegionDrawable(region)) {
    init {
        color = STAR
        addAction(Actions.sequence(
            Actions.delay(index * WAVE_STEP),
            Actions.forever(Actions.sequence(
                Actions.scaleTo(1.3f, 1.3f, 0.16f, Interpolation.pow2Out),
                Actions.scaleTo(1f, 1f, 0.32f, Interpolation.pow2In),
                Actions.delay(WAVE_PAUSE)
            ))
        ))
    }

    // Масштаб — вокруг центра: размер приходит из ячейки уже после конструктора.
    override fun layout() {
        super.layout()
        setOrigin(Align.center)
    }
}

/**
 * Белая пятиконечная звезда на прозрачном, красится через color. Рисуется крупно (96 px) с
 * линейным фильтром: на экране она 20–40 px, и уменьшение сглаживает лесенку краёв Pixmap.
 */
private fun makeStarTexture(textures: MutableList<Texture>): Texture {
    val size = 96
    val pixmap = Pixmap(size, size, Pixmap.Format.RGBA8888)
    pixmap.blending = Pixmap.Blending.None
    pixmap.setColor(0f, 0f, 0f, 0f)
    pixmap.fill()
    pixmap.setColor(Color.WHITE)
    val cx = size / 2f
    val cy = size / 2f + 3f // центр масс звезды ниже центра описанного круга
    val outer = size / 2f - 2f
    val inner = outer * 0.42f
    val xs = IntArray(10)
    val ys = IntArray(10)
    for (k in 0 until 10) {
        val radius = if (k % 2 == 0) outer else inner
        // Pixmap растёт вниз по y: луч k=0 смотрит вверх.
        val angle = -PI / 2 + k * PI / 5
        xs[k] = (cx + radius * cos(angle)).toInt()
        ys[k] = (cy + radius * sin(angle)).toInt()
    }
    for (k in 0 until 10) {
        val next = (k + 1) % 10
        pixmap.fillTriangle(cx.toInt(), cy.toInt(), xs[k], ys[k], xs[next], ys[next])
    }
    val texture = Texture(pixmap).apply {
        setFilter(Texture.TextureFilter.Linear, Texture.TextureFilter.Linear)
    }
    pixmap.dispose()
    textures += texture
    return texture
}

private const val STAR_COUNT = 5
private const val STAR_SIZE = 24f
private const val WAVE_STEP = 0.12f
private const val WAVE_PAUSE = 2.4f
private val STAR = Color(1f, 0.80f, 0.25f, 1f)
private val TITLE = Color(1f, 0.92f, 0.70f, 1f)
