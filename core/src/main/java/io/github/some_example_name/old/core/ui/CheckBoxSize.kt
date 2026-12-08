package io.github.some_example_name.old.core.ui

import com.kotcrab.vis.ui.widget.VisCheckBox

/**
 * Квадрат галочки — 24dp, как у галочки автоотправки в «Настройках». VisCheckBox рисует квадрат картинкой скина в
 * пикселях, а шрифт подписи растёт с плотностью экрана: на телефоне галочка выходила точкой рядом с крупным текстом
 * (отзыв тестера 02.12.2026, окно «Опции» в редакторе генома).
 *
 * Отвергнуто: квадрат по высоте подписи (0.9 × prefHeight). У окна «Опции» на ПК шрифт подписи 40 пикселей, а на
 * телефоне 18dp, и на ПК галочки вышли огромными (отзыв автора 03.12.2026).
 */
fun VisCheckBox.standardBoxSize(): VisCheckBox {
    val side = 24.dp()
    imageStackCell.size(side).padRight(side * 0.35f)
    invalidateHierarchy()
    return this
}
