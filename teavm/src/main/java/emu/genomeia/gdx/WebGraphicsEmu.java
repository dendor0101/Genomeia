package emu.genomeia.gdx;

import com.badlogic.gdx.Gdx;
import com.github.xpenatan.gdx.teavm.backends.web.gen.Emulate;

/**
 * ВЕБ: isGL30Available() при контексте WebGL2.
 *
 * В gdx-teavm 1.5.6 WebGraphics.isGL30Available() всегда false, даже когда создан контекст WebGL2
 * (useGL30) и Gdx.gl30 есть. libGDX по этому флагу запрещает кадровые буферы с несколькими
 * целями («Multiple render targets not available on GLES 2.0») — мир падал на первом кадре
 * отложенного рендера (DebugRenderer). Здесь флаг — правда: есть ли GL30.
 *
 * ВЕБ: getDensity() = пикселей холста на CSS-пиксель (≈ devicePixelRatio), то есть 1 dp = 1 CSS-пиксель.
 *
 * gdx-teavm считает плотность как 96 dpi × devicePixelRatio / 160 = 0.6 × DPR, а на Android она
 * ≈ DPR (CSS-пиксель телефона и есть dp). Холст у нас в настоящих пикселях (usePhysicalPixels),
 * и на телефоне с DPR 3 шрифты, кнопки и отступы (uiDensity в :core) выходили в 1.8 раза вместо
 * 3 — интерфейс мельче, чем в приложении на том же телефоне (29.11). На ПК с масштабом 100% это
 * 1, как и раньше (uiDensity не опускается ниже 1). Только вид: на мир не влияет.
 */
@Emulate(valueStr = "com.github.xpenatan.gdx.teavm.backends.web.WebGraphics", updateCode = true)
public class WebGraphicsEmu {
    @Emulate
    public boolean isGL30Available() {
        return Gdx.gl30 != null;
    }

    @Emulate
    public float getDensity() {
        return (float) WebScreen.canvasPixelRatio();
    }
}
