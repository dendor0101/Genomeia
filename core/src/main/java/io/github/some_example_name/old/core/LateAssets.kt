package io.github.some_example_name.old.core

/**
 * Ресурсы, которые платформа докачивает уже после старта игры.
 *
 * ЗАЧЕМ. Веб до первого кадра скачивает все ресурсы из списка предзагрузки, и меню на itch.io
 * появлялось через 15–20 с, из них 11–13 с — скачивание 21.5 МБ; почти половина — шесть треков
 * музыки (9.7 МБ). Теперь до старта качается только первый трек, остальные — в фоне после меню
 * (решение автора 08.12; список предзагрузки правит TeaVMBuilder, источник ставит TeaVMLauncher).
 * На ПК и телефоне все файлы лежат рядом с игрой — источник по умолчанию «всё готово».
 *
 * Только музыка и прочее оформление: на мир не влияет, в повтор .bug не входит.
 */
object LateAssets {

    interface Source {
        /** Можно ли уже читать файл internal по пути [path]. */
        fun isReady(path: String): Boolean

        /** Начать докачку [path], не дожидаясь её; повторный вызов ничего не делает. */
        fun request(path: String)
    }

    private object AlwaysReady : Source {
        override fun isReady(path: String) = true
        override fun request(path: String) {}
    }

    var source: Source = AlwaysReady

    fun isReady(path: String): Boolean = source.isReady(path)

    fun request(path: String) = source.request(path)
}
