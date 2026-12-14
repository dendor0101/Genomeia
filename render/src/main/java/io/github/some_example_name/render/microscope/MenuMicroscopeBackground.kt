package io.github.some_example_name.render.microscope

import com.badlogic.gdx.Gdx
import com.badlogic.gdx.graphics.GL20
import com.badlogic.gdx.graphics.Mesh
import com.badlogic.gdx.graphics.Pixmap
import com.badlogic.gdx.graphics.Texture
import com.badlogic.gdx.graphics.VertexAttribute
import com.badlogic.gdx.graphics.glutils.FrameBuffer
import com.badlogic.gdx.graphics.glutils.ShaderProgram
import com.badlogic.gdx.utils.Disposable
import io.github.some_example_name.render.RenderFrame
import io.github.some_example_name.render.RenderMode
import io.github.some_example_name.render.WorldRenderer

/** Меню владеет своей оптикой. Рисуем весь мир в половине разрешения экрана ([DIVISOR]), UI накладывается позже. */
class MenuMicroscopeBackground(
    private val world: WorldRenderer,
    val budget: MenuBackgroundBudget = MenuBackgroundBudget()
) : Disposable {
    val settings = MicroscopeSettings.gameDefaults().apply { layerScale = 1f }
    private var optics: TissueMicroscopeRenderer? = null
    private val quad = Mesh(true, 4, 0, VertexAttribute.Position()).apply {
        setVertices(floatArrayOf(-1f,-1f,0f, 1f,-1f,0f, -1f,1f,0f, 1f,1f,0f))
    }
    private val blur = ShaderProgram(Gdx.files.internal("shaders/common/fullscreen.vert"),
        Gdx.files.internal("shaders/menu/background.frag")).also { check(it.isCompiled) { it.log } }
    private var target: FrameBuffer? = null

    fun render(frame: RenderFrame) {
        val gl = Gdx.gl
        val width = Gdx.graphics.backBufferWidth
        val height = Gdx.graphics.backBufferHeight
        if (width <= 0 || height <= 0) return
        val w = (width+DIVISOR-1)/DIVISOR
        val h = (height+DIVISOR-1)/DIVISOR
        val buffer = target?.takeIf { it.width == w && it.height == h } ?: run {
            target?.dispose()
            FrameBuffer(Pixmap.Format.RGBA8888,w,h,false).also {
                it.colorBufferTexture.setFilter(Texture.TextureFilter.Linear,Texture.TextureFilter.Linear)
                target = it
            }
        }
        val measure = frame.mode == RenderMode.TISSUE_MAP &&
            budget.shouldMeasure(width, height, frame.opticalLinks != null)
        // Всего семь раз после прогрева: измеряем завершённый рендер, а не очередь CPU.
        // GL ES 3.0 не гарантирует timer queries. В обычных кадрах синхронизации нет.
        if (measure) gl.glFinish()
        val started = if (measure) System.nanoTime() else 0L
        if (budget.useDebug || frame.mode != RenderMode.TISSUE_MAP) {
            optics?.dispose()
            optics = null
            world.renderOffscreen(frame, buffer)
        } else {
            // Не собрался микроскоп — фон отладочным видом, а не падение до меню (см. MicroscopeUnavailable).
            // try — раз на кадр фона, не во внутреннем цикле.
            try {
                val renderer = optics ?: TissueMicroscopeRenderer(world.opticalMaterials,
                    webMenu = Gdx.app.type == com.badlogic.gdx.Application.ApplicationType.WebGL).also { optics = it }
                renderer.render(frame,buffer,w,h)
            } catch (e: Exception) {
                if (!MicroscopeUnavailable.matches(e)) throw e
                // Этот кадр фона пропускается; со следующего хозяин берёт budget.mode — отладочный вид.
                giveUp(e)
            }
        }
        FrameBuffer.unbind()
        gl.glViewport(0,0,width,height)
        gl.glDisable(GL20.GL_DEPTH_TEST)
        gl.glDisable(GL20.GL_SCISSOR_TEST)
        gl.glDisable(GL20.GL_BLEND)
        blur.bind()
        buffer.colorBufferTexture.bind(0)
        blur.setUniformi("uScene",0)
        // Шаг размытия — в пикселях экрана, а не текселях цели: на любом делителе фон размыт одинаково.
        blur.setUniformf("uStep",BLUR_SCREEN_PX/width,BLUR_SCREEN_PX/height)
        quad.render(blur,GL20.GL_TRIANGLE_STRIP)
        if (measure) {
            gl.glFinish()
            budget.record((System.nanoTime() - started) / 1e6)
            if (budget.decided) {
                Gdx.app.log("MenuBackground", "median=${budget.medianMillis} ms; debug=${budget.useDebug}")
                if (budget.useDebug) { optics?.dispose(); optics = null }
            }
        }
    }

    private fun giveUp(e: Exception) {
        budget.giveUp()
        runCatching { optics?.dispose() }
        optics = null
        FrameBuffer.unbind()
        Gdx.app?.error("MenuBackground", "микроскоп не собрался (${e.message}) — фон отладочным видом")
    }

    override fun dispose() {
        optics?.dispose()
        target?.dispose()
        quad.dispose()
        blur.dispose()
    }

    private companion object {
        /**
         * Во сколько раз цель микроскопа меньше экрана по стороне. Фон под кнопками всё равно
         * размыт (шаг [BLUR_SCREEN_PX]), поэтому полное разрешение не нужно.
         *
         * Замер 03.12 (RTX 5070, окно 2560×1353, медиана семи кадров MenuBackgroundBudget, сцена
         * меню 72×72): делитель 1 — 2.17 мс, 2 — 1.72, 3 — 1.63. На дискретной карте время почти
         * не зависит от пикселей (число проходов). Треть автор отверг 04.12: «слишком не чётко».
         */
        const val DIVISOR = 2

        /** Шаг выборок размытия 3×3 в пикселях экрана: прежние 2.5 текселя половинной цели. */
        const val BLUR_SCREEN_PX = 5f
    }
}
