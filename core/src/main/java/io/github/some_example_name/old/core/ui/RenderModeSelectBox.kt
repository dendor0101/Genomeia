package io.github.some_example_name.old.core.ui

import io.github.some_example_name.old.core.DIGameGlobalContainer
import io.github.some_example_name.old.core.PlatformTuning
import com.badlogic.gdx.scenes.scene2d.Stage
import com.badlogic.gdx.utils.Align
import com.kotcrab.vis.ui.widget.VisDialog
import com.kotcrab.vis.ui.widget.VisLabel
import io.github.some_example_name.old.game.applyCustomFontMedium
import com.kotcrab.vis.ui.widget.VisTable
import io.github.some_example_name.render.DebugFilter
import io.github.some_example_name.render.RenderMode

/**
 * Выпадающий список режима рендера — один на все экраны, где режим можно выбрать.
 *
 * Пункты — в порядке [RenderMode], подписи — из бандла по имени режима
 * (renderMode.debug, renderMode.nostalgic, renderMode.tissue_map). Где хранить выбор,
 * решает экран: у симуляции и редактора генома режимы свои и друг на друга не влияют.
 */
fun renderModeSelectBox(
    selected: RenderMode,
    onSelect: (RenderMode) -> Unit
): StyledSelectBox<String> {
    val bundle = DIGameGlobalContainer.bundle
    val modes = RenderMode.entries
    // Реалистичный вид (микроскоп) рисует в RGBA32F, а браузер без EXT_color_buffer_float этого не даёт: вид тогда
    // молча заменяется отладочным (RenderSystem, 09.12). Пункт в списке подписан «недоступен», а при попытке выбрать —
    // объяснение и прежний пункт; команда не уходит, выбор игрока в настройках не трогается (в другом браузере он
    // снова заработает). Пункт списка scene2d отдельно не выключить — поэтому так.
    // То же — карта, для которой микроскопу не хватит памяти устройства (PlatformTuning.microscopeWorldTooBig, 09.12):
    // свои подпись и объяснение. Браузер без буферов важнее — его причина показывается первой.
    val noBuffers = !PlatformTuning.microscopeSupported
    val microscopeOff = noBuffers || PlatformTuning.microscopeWorldTooBig
    val unavailableLabel = if (noBuffers) "renderMode.tissue_map.unavailable" else "renderMode.tissue_map.tooBig"
    val unavailableText = if (noBuffers) "renderMode.microscopeUnavailable" else "renderMode.microscopeTooBig"
    val shown = if (microscopeOff && selected == RenderMode.TISSUE_MAP) RenderMode.DEBUG else selected
    var current = modes.indexOf(shown)
    var reverting = false
    lateinit var box: StyledSelectBox<String>
    box = styledSelectBox(
        items = modes
            .map {
                if (microscopeOff && it == RenderMode.TISSUE_MAP) bundle.get(unavailableLabel)
                else bundle.get("renderMode." + it.name.lowercase())
            }
            .toTypedArray(),
        selectedIndex = current,
        onChange = { _, index ->
            if (reverting) return@styledSelectBox
            if (microscopeOff && modes[index] == RenderMode.TISSUE_MAP) {
                reverting = true
                box.selectedIndex = current
                reverting = false
                box.stage?.let { showMicroscopeUnavailable(it, unavailableText) }
                return@styledSelectBox
            }
            current = index
            onSelect(modes[index])
        }
    )
    return box
}

/** Почему реалистичный вид не выбирается: окно в оформлении игры, текст с переносом, «OK». */
private fun showMicroscopeUnavailable(stage: Stage, textKey: String) {
    val bundle = DIGameGlobalContainer.bundle
    val game = DIGameGlobalContainer.game
    val dialog = VisDialog(bundle.get("renderMode.tissue_map"))
    dialog.setupTitleSize(game)
    dialog.isModal = true
    val message = VisLabel(bundle.get(textKey), Align.center)
    game.applyCustomFontMedium(message)
    message.wrap = true
    val content = VisTable()
    content.add(message).width(minOf(460f.dp(), stage.width * 0.85f)).padBottom(12f.dp())
    content.row()
    content.visTextButton(bundle.get("button.ok"), onClick = { dialog.fadeOut() })
    dialog.contentTable.add(content).pad(8f.dp())
    dialog.closeOnEscape()
    dialog.pack()
    dialog.centerWindow()
    dialog.show(stage)
}

fun Stage.showDebugFilterDialog(selected: DebugFilter, onSelect: (DebugFilter) -> Unit) {
    val bundle = DIGameGlobalContainer.bundle
    val dialog = VisDialog(bundle.get("debugFilter.title"))
    dialog.setupTitleSize(DIGameGlobalContainer.game)
    val choices = VisTable()
    for (filter in DebugFilter.entries) {
        choices.visToggleButton(bundle.get("debugFilter." + filter.name.lowercase()), filter == selected, {
            onSelect(filter)
            dialog.fadeOut()
        }) { growX() }
        choices.row()
    }
    dialog.contentTable.add(choices).grow()
    dialog.closeOnEscape()
    dialog.show(this)
}
