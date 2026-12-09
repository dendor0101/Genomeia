package io.github.some_example_name.old.editor.undo_redo_commands

import io.github.some_example_name.old.systems.genomics.genome.CellAction
import io.github.some_example_name.old.systems.genomics.genome.GenomeStage
import io.github.some_example_name.old.systems.genomics.genome.LinkData

/**
 * Связи, дописанные в деления: номер рождаемой клетки → (сосед → длина связи). Связь заводит та из пары, что рождается
 * позже, — к её рождению сосед уже есть, поэтому пишется в её деление (Action.physicalLink).
 *
 * Стадия неизменяемая (см. UndoRedoCommand): новая собирается, только если что-то дописалось; уже записанная связь не
 * трогается (своя длина остаётся).
 */
internal fun GenomeStage.withDivideLinks(links: Map<Int, Map<Int, Float>>): GenomeStage {
    if (links.isEmpty()) return this
    var changed: MutableMap<Int, CellAction>? = null
    for ((parentId, cellAction) in cellActions) {
        val divide = cellAction.divide ?: continue
        val add = links[divide.id] ?: continue
        var physicalLink = divide.physicalLink
        for ((neighbour, length) in add) {
            if (!physicalLink.containsKey(neighbour)) physicalLink = physicalLink + (neighbour to LinkData(length = length))
        }
        if (physicalLink === divide.physicalLink) continue
        if (changed == null) changed = LinkedHashMap(cellActions)
        changed[parentId] = cellAction.copy(divide = divide.copy(physicalLink = physicalLink))
    }
    return if (changed == null) this else copy(cellActions = changed)
}
