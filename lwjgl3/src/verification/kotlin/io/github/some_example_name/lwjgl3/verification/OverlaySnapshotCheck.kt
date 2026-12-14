package io.github.some_example_name.lwjgl3.verification

import com.badlogic.gdx.ApplicationAdapter
import com.badlogic.gdx.Gdx
import com.badlogic.gdx.Graphics
import com.badlogic.gdx.backends.lwjgl3.Lwjgl3Application
import com.badlogic.gdx.backends.lwjgl3.Lwjgl3ApplicationConfiguration
import com.badlogic.gdx.graphics.GL20
import com.badlogic.gdx.graphics.Pixmap
import com.badlogic.gdx.math.Matrix4
import io.github.some_example_name.render.RenderFrame
import io.github.some_example_name.render.WorldRenderer
import io.github.some_example_name.render.pack.CellInstanceBuffer
import io.github.some_example_name.render.pack.OpticalCullRanges
import io.github.some_example_name.render.pack.OverlayInstanceBuffer

/** Реальный GL, без системного захвата экрана. Один снимок приходит, пока окно имеет размер 0×0. */
fun main() {
    Lwjgl3Application(object : ApplicationAdapter() {
        override fun create() {
            val graphics = Gdx.graphics
            var hidden = false
            val renderer = WorldRenderer(listOf("zygote", "neuron", "not_cell"))
            try {
                Gdx.graphics = object : Graphics by graphics {
                    override fun getBackBufferWidth() = if (hidden) 0 else graphics.backBufferWidth
                    override fun getBackBufferHeight() = if (hidden) 0 else graphics.backBufferHeight
                }
                val width = graphics.backBufferWidth
                val height = graphics.backBufferHeight
                renderer.resize(width, height)
                val cells = CellInstanceBuffer(4)
                val links = OverlayInstanceBuffer(1)
                val frame = RenderFrame().apply {
                    cameraProjection = Matrix4().setToOrtho2D(0f, 0f, 10f, 6f)
                }
                val ranges = OpticalCullRanges().apply { add(2, 3, 100f, 100f, 101f, 101f) }

                fun move(x: Float) {
                    cells.begin(3)
                    cells.putCell(x, 2f, 0xff55dd22.toInt(), 1f, 0f, .48f, 1f, 1, 82)
                    cells.putCell(x, 4f, 0xff55dd22.toInt(), 1f, 0f, .48f, 1f, 1, 83)
                    cells.putCell(100f, 100f, -1, 1f, 0f, .48f, 1f, 1, 84)
                    links.begin(1)
                    links.putNeuralLink(x, 2f, x, 4f, 0xffffff00.toInt(), 1f, 8)
                    frame.cells = cells.end()
                    frame.overlay = links.end()
                    frame.uploadCells = true
                }

                fun pixels(): ByteArray {
                    renderer.render(frame)
                    val image = Pixmap.createFromFrameBuffer(0, 0, width, height)
                    return try {
                        check(Gdx.gl.glGetError() == GL20.GL_NO_ERROR)
                        ByteArray(image.pixels.remaining()).also { image.pixels.get(it) }
                    } finally { image.dispose() }
                }

                for (cull in listOf(null, ranges)) {
                    frame.cellCullRanges = cull
                    move(3f)
                    val first = pixels()
                    hidden = true
                    move(7f)
                    renderer.render(frame)
                    hidden = false
                    frame.uploadCells = false
                    val resumed = pixels()
                    frame.uploadCells = true
                    val control = pixels()
                    check(!first.contentEquals(control)) { "Сцена не сдвинулась" }
                    check(resumed.contentEquals(control)) { "После пропуска нет нового снимка, отсечение=${cull != null}" }
                }
                println("PASS: после пропуска клетки и нейросвязи совпадают с контрольным кадром с отсечением и без него")
            } finally {
                Gdx.graphics = graphics
                renderer.dispose()
                Gdx.app.exit()
            }
        }
    }, Lwjgl3ApplicationConfiguration().apply {
        setWindowedMode(640, 360)
        setInitialVisible(false)
        disableAudio(true)
        useVsync(false)
        setOpenGLEmulation(Lwjgl3ApplicationConfiguration.GLEmulation.GL30, 3, 3)
    })
}
