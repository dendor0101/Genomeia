package io.github.some_example_name.old.core.ui

import com.badlogic.gdx.Gdx
import com.badlogic.gdx.scenes.scene2d.Actor
import com.badlogic.gdx.scenes.scene2d.ui.ScrollPane
import com.badlogic.gdx.scenes.scene2d.ui.Table
import com.badlogic.gdx.scenes.scene2d.ui.Window
import kotlin.math.min

/**
 * Окна не больше экрана (отчёты 02.12.2026 с S24 и Xiaomi: окно клетки и список геномов в портретной
 * ориентации уходили за правый край).
 *
 * Как устроено: содержимое окна лежит в [ScrollPane], окно после pack() ужимается до экрана, а строки,
 * которые умеют ужиматься (у ячейки маленький minWidth: выпадающий список с многоточием, поле ввода,
 * подпись с переносом), ужимаются. Если и так не влезает (кнопки и подписи без переноса шире экрана),
 * окно прокручивается вбок — обрезанным ничего не остаётся.
 *
 * Уменьшать окно целиком масштабом отвергнуто: Window.keepWithinStage и Dialog.show считают положение по
 * немасштабированной ширине и уводят такое окно за левый край.
 */

/** Поле между окном и краем экрана с каждой стороны. */
private const val SCREEN_MARGIN_DP = 6f

/**
 * Рамка окна вокруг содержимого: поля окна и таблицы, полоса прокрутки. С запасом — по ней только решают,
 * ставить ли два виджета в одну строку ([fitsInDialogRow]).
 */
private const val DIALOG_CHROME_DP = 40f

/** Ширина, которую окно может занять: экран минус поля. */
val dialogMaxWidth: Float get() = Gdx.graphics.width - 2 * SCREEN_MARGIN_DP.dp()

/** Высота, которую окно может занять: экран минус поля. */
val dialogMaxHeight: Float get() = Gdx.graphics.height - 2 * SCREEN_MARGIN_DP.dp()

/**
 * Влезут ли [actors] в одну строку окна не шире экрана — по их предпочтительной ширине и [spacing] между
 * ними. Не влезут — вёрстка ставит их друг под другом.
 */
fun fitsInDialogRow(vararg actors: Actor, spacing: Float = 0f): Boolean {
    var total = spacing * (actors.size - 1).coerceAtLeast(0)
    for (actor in actors) {
        total += if (actor is com.badlogic.gdx.scenes.scene2d.utils.Layout) actor.prefWidth else actor.width
    }
    return total <= dialogMaxWidth - DIALOG_CHROME_DP.dp()
}

/**
 * pack() и ужать окно до экрана. [scroll] — прокрутка с содержимым окна: вниз она прокручивается всегда,
 * а вбок — только если строки не ужимаются до ширины окна. Звать после каждой пересборки содержимого.
 *
 * Dialog.show() сам зовёт pack() ещё раз, поэтому окно, которое показывают через show, ограничивает и
 * свой предпочтительный размер: `getPrefWidth() = min(super.getPrefWidth(), dialogMaxWidth)`, так же по
 * высоте (см. ActionDialog, GenomeListDialog).
 */
fun Window.packToScreen(scroll: ScrollPane) {
    scroll.setScrollingDisabled(true, false)
    pack()
    setSize(min(width, dialogMaxWidth), min(height, dialogMaxHeight))
    // Ширину прокрутке ставит таблица окна, в которой она лежит: окно раскладывает только своих детей.
    validate()
    (scroll.parent as? com.badlogic.gdx.scenes.scene2d.utils.Layout)?.validate()
    val content = scroll.actor as? com.badlogic.gdx.scenes.scene2d.utils.Layout ?: return
    if (content.minWidth > scroll.width + 0.5f) scroll.setScrollingDisabled(false, false)
}

/**
 * Ряд виджетов таблицы (кнопки окна) — по строкам, если в одну строку окна не влезает: сколько
 * поместится, столько в строке. Ячейки пересобираются с умолчаниями таблицы; звать сразу после того,
 * как ряд собран.
 */
fun <T : Table> T.wrapIfNarrow(): T {
    val actors = children.toArray()
    if (fitsInDialogRow(*actors)) return this
    clearChildren()
    val limit = dialogMaxWidth - DIALOG_CHROME_DP.dp()
    var used = 0f
    for (actor in actors) {
        val width = (actor as? com.badlogic.gdx.scenes.scene2d.utils.Layout)?.prefWidth ?: actor.width
        if (used > 0f && used + width > limit) {
            row()
            used = 0f
        }
        add(actor)
        used += width
    }
    return this
}

/**
 * Прокрутка содержимого окна, как её ждёт [packToScreen]: полосы видны, без отскока. Палец, ведущий
 * ползунок, не отнимается у него, если чуть сдвинулся поперёк (cancelTouchFocus): иначе угол и радиус
 * в прокручиваемом окне на телефоне срывались бы.
 */
fun dialogScroll(content: Actor): ScrollPane = ScrollPane(content).apply {
    setFadeScrollBars(false)
    setOverscroll(false, false)
    setFlickScroll(true)
    setCancelTouchFocus(false)
    setScrollingDisabled(true, false)
}
