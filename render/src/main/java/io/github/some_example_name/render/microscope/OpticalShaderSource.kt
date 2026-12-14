package io.github.some_example_name.render.microscope

import com.badlogic.gdx.Gdx
import com.badlogic.gdx.utils.JsonReader
import com.badlogic.gdx.utils.JsonValue

internal fun JsonValue.shaderSource(index: Int, vertex: Boolean): String {
    val spec = get("programs").get(index)
    return Gdx.files.internal(spec.getString(if (vertex) "vertexFile" else "fragmentFile")).readString("UTF-8")
}

/** Долгие компоновки первого кадра меню. Читаем только описание, без текстур и FBO. */
object MenuOpticalShaders {
    fun sources(): List<Pair<String, String>> {
        val doc = JsonReader().parse(Gdx.files.internal("microscope/runtime/pipeline.json"))
        val draws = doc.get("commands").filter { it.getString("op") == "draw" }.map { OpticalPass(it) }
        val layers = draws.filter { it.stage == "layer-maps" }
        val raw = doc.shaderSource(layers.first { it.blend != null }.program, false)
        val resolve = doc.shaderSource(layers.first { it.blend == null }.program, false)
        val lens = draws.first { it.stage == "post" && it.uniforms.any { u -> u.name == "uHair" } }
        val mesh = OpticalShaderSource.attributes(TissueIslandShaders.meshVertex)
        return listOf(
            mesh to TissueIslandShaders.fieldFragment,
            mesh to TissueIslandShaders.material(raw, resolve),
            mesh to TissueIslandShaders.geometryFragment,
            OpticalShaderSource.attributes(TissueIslandShaders.templateVertex) to TissueIslandShaders.templateFragment(raw, singleOutput = true),
            LiveSlideBackground.vertex to doc.shaderSource(lens.program, false)
        )
    }
}

/** Варианты материала берут уже подготовленный vertex исходник. Повторная
 * подготовка не должна дублировать layout: desktop это допускает, ES 3.00 — нет. */
internal object OpticalShaderSource {
    fun attributes(source:String):String {
        var s=source.replace("in vec4 aI0,aI1,aI2;","in vec4 aI0;in vec4 aI1;in vec4 aI2;")
        for((i,name) in arrayOf("aCorner","aI0","aI1","aI2").withIndex()){
            val declaration="in ${if(i==0)"vec2" else "vec4"} $name;"
            s=Regex("(?:layout\\s*\\([^)]*\\)\\s*)*"+Regex.escape(declaration))
                .replace(s,"layout(location=$i) $declaration")
        }
        return s
    }
}
