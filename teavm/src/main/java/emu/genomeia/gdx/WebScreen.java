package emu.genomeia.gdx;

import org.teavm.jso.JSBody;

/** Тело {@link WebGraphicsEmu#getDensity}: отдельным классом — в подменяемый класс копируются только методы с @Emulate. */
final class WebScreen {
    private WebScreen() {
    }

    /**
     * Пикселей холста на CSS-пиксель. Не devicePixelRatio: gdx-teavm округляет его для холста
     * (телефон с DPR 2.625 получает холст ×2), и плотность должна совпадать с холстом, иначе
     * интерфейс крупнее или мельче, чем в приложении на том же телефоне.
     */
    @JSBody(script = "var c = document.getElementById('canvas');"
        + "if (c && c.clientWidth > 0 && c.width > 0) return c.width / c.clientWidth;"
        + "return window.devicePixelRatio || 1;")
    static native double canvasPixelRatio();
}
