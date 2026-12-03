package io.github.some_example_name.old.core.ui

import com.kotcrab.vis.ui.widget.VisCheckBox

/**
 * Квадрат галочки — по высоте её подписи. VisCheckBox рисует квадрат картинкой скина в пикселях, а шрифт подписи
 * растёт с плотностью экрана: на телефоне галочка выходила точкой рядом с крупным текстом (отзыв тестера 02.12.2026,
 * окно «Опции» в редакторе генома). Звать после того, как подписи задан шрифт.
 */
fun VisCheckBox.sizedToText(): VisCheckBox {
    val side = maxOf(label.prefHeight * 0.9f, 18.dp())
    imageStackCell.size(side).padRight(side * 0.35f)
    invalidateHierarchy()
    return this
}
