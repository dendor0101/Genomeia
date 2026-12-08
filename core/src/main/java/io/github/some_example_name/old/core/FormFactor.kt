package io.github.some_example_name.old.core

import com.badlogic.gdx.Application.ApplicationType
import com.badlogic.gdx.Gdx

/**
 * Какой интерфейс показывать: как на ПК (мышь, правая кнопка, клавиатура) или как на телефоне
 * (касания, крупные шрифты, меню вместо правой кнопки).
 *
 * Обычно это следует из платформы: ПК — Desktop, телефон — Android (и iOS). В браузере тип
 * приложения один — WebGL — и для ПК, и для телефона, поэтому веб-лаунчер выставляет [webTouch]
 * по устройству: есть ли у него точный указатель (мышь). Проверки Gdx.app.type, которые
 * отвечают за интерфейс, а не за возможности ОС (пути, окно, перетаскивание файлов), идут сюда.
 *
 * Мир от этого не зависит: решения вида «левый ли клик» принимаются до создания команды и
 * лежат в ней значением (commands/GameCommand.kt).
 */
object FormFactor {
    /** Веб: устройство без мыши (телефон, планшет). Ставит веб-лаунчер до MyGame. */
    var webTouch: Boolean = false

    private val type: ApplicationType? get() = Gdx.app?.type

    /** Интерфейс ПК: Desktop или браузер с мышью. */
    val isDesktopLike: Boolean
        get() = type == ApplicationType.Desktop || (type == ApplicationType.WebGL && !webTouch)

    /** Интерфейс Android: Android или браузер на телефоне. iOS сюда не входит, как и раньше. */
    val isAndroidLike: Boolean
        get() = type == ApplicationType.Android || (type == ApplicationType.WebGL && webTouch)

    /** Игра запущена в браузере (веб-сборка), на ПК или на телефоне — всё равно. */
    val isWeb: Boolean
        get() = type == ApplicationType.WebGL

    /** Любой телефон: Android, iOS или браузер на телефоне. */
    val isPhone: Boolean
        get() = isAndroidLike || type == ApplicationType.iOS
}
