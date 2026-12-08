package io.github.some_example_name.old.features.menu

import com.badlogic.gdx.Gdx
import com.badlogic.gdx.graphics.Color
import com.badlogic.gdx.graphics.Texture
import com.badlogic.gdx.scenes.scene2d.Actor
import com.badlogic.gdx.scenes.scene2d.ui.Button
import com.badlogic.gdx.scenes.scene2d.ui.Cell
import com.badlogic.gdx.scenes.scene2d.ui.Image
import com.badlogic.gdx.scenes.scene2d.ui.Label
import com.badlogic.gdx.scenes.scene2d.ui.Table
import com.badlogic.gdx.scenes.scene2d.utils.ChangeListener
import com.badlogic.gdx.utils.Align
import com.badlogic.gdx.utils.Scaling
import com.kotcrab.vis.ui.widget.VisLabel
import io.github.some_example_name.old.core.DIGameGlobalContainer.bundle
import io.github.some_example_name.old.core.DIGameGlobalContainer.game
import io.github.some_example_name.old.core.ui.STYLE_BEIGE
import io.github.some_example_name.old.core.ui.makeSmoothStyledNP
import io.github.some_example_name.old.core.ui.uiDensity
import io.github.some_example_name.old.core.localeOfTag

/**
 * Ссылка на сообщество игры в левом нижнем углу меню: русскоязычным — Telegram, остальным — Discord
 * (решение автора 07.12: русское сообщество живёт в Telegram, международное — в Discord).
 *
 * Язык — язык ИГРЫ (настройка, при первом запуске — язык системы), а не страна: якутский тоже
 * ведёт в Telegram. Выбор делается в экране ДО команды и едет в ней значением
 * ([MenuIntent.OpenCommunity]): повтор .bug не читает настройки игрока, но журнал должен
 * показывать, куда игрок ушёл.
 */
internal object CommunityLink {
    const val TELEGRAM = "telegram"
    const val DISCORD = "discord"

    const val TELEGRAM_URL = "https://t.me/genomeia"
    const val DISCORD_URL = "https://discord.com/invite/HRajjtbENs"

    /** Языки, которым показываем Telegram. Тег настройки бывает и с регионом («ru-RU»): сравнивается только язык. */
    private val TELEGRAM_LANGUAGES = setOf("ru", "sah")

    // localeOfTag, а не Locale.forLanguageTag: его нет в браузерной библиотеке TeaVM.
    fun forLanguage(languageTag: String): String =
        if (localeOfTag(languageTag).language in TELEGRAM_LANGUAGES) TELEGRAM else DISCORD

    fun url(service: String): String? = when (service) {
        TELEGRAM -> TELEGRAM_URL
        DISCORD -> DISCORD_URL
        else -> null
    }

    /** Название сервиса — имя собственное, не переводится. */
    fun title(service: String): String = if (service == TELEGRAM) "Telegram" else "Discord"

    /**
     * Официальные логотипы без изменений, только уменьшены до 160 px по ширине (откуда взяты —
     * assets/ui/community/SOURCES.md). До 07.12 знаки рисовались кодом из кругов и треугольников,
     * но правила бренда Discord просят не перерисовывать знак, а приближение было заметно вблизи.
     */
    fun iconFile(service: String): String =
        if (service == TELEGRAM) "ui/community/telegram.png" else "ui/community/discord.png"
}

/**
 * Рамка кнопки и логотип сервиса — один раз на экран: compose() меню пересобирает виджеты на
 * каждом resize, а текстуры живут до dispose экрана (список [textures]).
 */
internal class CommunityLinkStyle(private val textures: MutableList<Texture>) {
    val button = Button.ButtonStyle().apply {
        up = makeSmoothStyledNP(FILL_UP, BORDER_UP, textures)
        over = makeSmoothStyledNP(FILL_OVER, BORDER_OVER, textures)
        down = makeSmoothStyledNP(FILL_DOWN, Color.WHITE, textures)
    }

    // Читается лениво: экрану нужен один логотип из двух, второй так и не грузится.
    private val icons = HashMap<String, Texture>(2)

    /**
     * С мип-уровнями: на экране логотип 40 dp, то есть на ПК в 4 раза меньше файла, и без них
     * уменьшение линейным фильтром даёт рваный край.
     */
    fun icon(service: String): Texture = icons.getOrPut(service) {
        Texture(Gdx.files.internal(CommunityLink.iconFile(service)), true).apply {
            setFilter(Texture.TextureFilter.MipMapLinearLinear, Texture.TextureFilter.Linear)
            textures += this
        }
    }

    private companion object {
        val FILL_UP = Color(0.06f, 0.08f, 0.10f, 0.82f)
        val FILL_OVER = Color(0.11f, 0.14f, 0.18f, 0.90f)
        val FILL_DOWN = Color(0.16f, 0.20f, 0.25f, 0.95f)
        val BORDER_UP = Color(0.84f, 0.77f, 0.62f, 0.55f)
        val BORDER_OVER = Color(0.84f, 0.77f, 0.62f, 0.90f)
    }
}

/**
 * Кнопка «логотип + Telegram/Discord + Сообщество». Ширину и отступы задаёт вызывающий через ячейку.
 * [onClick] — собрать команду, сам экран ничего не меняет.
 */
internal fun Table.communityLink(style: CommunityLinkStyle, service: String, onClick: () -> Unit): Cell<Button> {
    val d = uiDensity
    val button = Button(style.button)
    button.pad(8f * d, 10f * d, 8f * d, 14f * d)

    // Знак Discord не квадратный (528×400): вписывается в ту же клетку 40 dp без искажения.
    val icon = Image(style.icon(service)).apply { setScaling(Scaling.fit) }
    button.add(icon).size(ICON_SIZE_DP * d).padRight(10f * d)

    val text = Table()
    val title = VisLabel(CommunityLink.title(service), Label.LabelStyle(game.buttonFont, Color.WHITE))
    text.add(title).left()
    text.row()
    val caption = VisLabel(bundle.get("menu.community"), Label.LabelStyle(game.mediumFont, STYLE_BEIGE))
    caption.setAlignment(Align.left)
    text.add(caption).left()
    button.add(text).left()

    button.addListener(object : ChangeListener() {
        override fun changed(event: ChangeEvent?, actor: Actor?) = onClick()
    })
    return add(button)
}

private const val ICON_SIZE_DP = 40f
