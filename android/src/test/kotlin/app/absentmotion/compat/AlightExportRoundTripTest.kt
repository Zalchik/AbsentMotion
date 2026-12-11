package app.absentmotion.compat

import app.absentmotion.effects.EffectCatalog
import app.absentmotion.model.Scene
import app.absentmotion.model.XmlNode
import app.absentmotion.model.isKeyframed
import app.absentmotion.model.keyframes
import app.absentmotion.model.valueAt
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import kotlin.math.abs

class AlightExportRoundTripTest {
    private val pack = File("../shared/assets/effects")
    private val catalog = EffectCatalog.parse { File(pack, it).inputStream() }
    private val foreign = File(pack, "foreign.json").readText()
    private val migration = EffectMigration.parse(foreign, catalog)
    private val export = AlightExport.parse(foreign, File(pack, "alight-export.json").readText(), catalog)

    private fun effects(node: XmlNode): List<XmlNode> = (if (node.name == "effect") listOf(node) else emptyList()) + node.children.flatMap(::effects)

    private fun property(effect: XmlNode, name: String) = effect.children.firstOrNull { it.name == "property" && it["name"] == name }

    // The values at the original's keyframes: the import may add keyframes in between, such as for turning in 3D.
    private fun values(effect: XmlNode, name: String, fallback: String, times: List<Float>): List<String> {
        val p = property(effect, name) ?: return times.map { fallback }
        return times.map { p.valueAt(it) ?: fallback }
    }

    private fun same(a: String, b: String): Boolean {
        val x = a.split(',').map { it.trim().toFloatOrNull() }
        val y = b.split(',').map { it.trim().toFloatOrNull() }
        return if (x.all { it != null } && y.all { it != null }) x.size == y.size && x.indices.all { abs(x[it]!! - y[it]!!) <= 1e-3f * maxOf(1f, abs(x[it]!!)) }
        else a.trim().equals(b.trim(), true)
    }

    @Test fun oscillateGoesOutAsAlightOscillate() {
        val own = Scene.parse("""<scene width="1080" height="1080" am="app.absentmotion"><shape id="1" s=".rect"><property name="size" type="vec2" value="303.5,540" />
            <effect id="absent.oscillate" hidden="false"><property name="direction" type="float" value="0.000000" />
            <property name="angle" type="float"><kf t="0.005521" v="126.0" /><kf t="0.189786" v="-142.0" /></property>
            <property name="frequency" type="float" value="3.9" /><property name="magnitude" type="float" value="80.92" />
            <property name="wave" type="float" value="1.000000" /><property name="phase" type="float" value="0.000000" /></effect></shape></scene>""")
        val rough = ArrayList<String>()
        val e = effects(export.scene(own) { rough += it }.node).single()
        org.junit.Assert.assertEquals("com.alightcreative.effects.oscillate3", e["id"])
        org.junit.Assert.assertEquals(emptyList<String>(), rough)
        val p = { n: String -> e.children.single { it["name"] == n } }
        org.junit.Assert.assertEquals("int", p("direction")["type"])
        org.junit.Assert.assertEquals("1", p("type")["value"])
        org.junit.Assert.assertEquals(listOf("126.000000", "-142.000000"), p("angle").keyframes.map { it.v })
        org.junit.Assert.assertEquals(3.9f, p("freq")["value"]!!.toFloat(), 1e-4f)
        org.junit.Assert.assertEquals(80.92f, p("mag")["value"]!!.toFloat(), 1e-4f)
    }

    @Test fun alightEffectsSurviveAnExportAndAReimport() {
        val files = File("../testdata").walk().filter { it.isFile && it.extension == "xml" && it.useLines { l -> l.take(3).any { s -> "am=\"com.alightcreative" in s } } }.toList()
        val failures = ArrayList<String>()
        val kept = sortedSetOf<String>()
        val approximate = sortedSetOf<String>()
        var exported = 0
        var total = 0
        for (file in files) {
            val own = runCatching { migration.migrate(Scene.parse(file.readText())).scene }.getOrNull() ?: continue
            val rough = HashSet<String>()
            val out = export.scene(own) { rough += it }
            val back = migration.migrate(Scene.parse(out.node.toXml())).scene
            val a = effects(own.node); val o = effects(out.node); val b = effects(back.node)
            for (i in a.indices) {
                val def = catalog.find(a[i]["id"] ?: "") ?: continue
                total++
                if (o[i]["id"]?.startsWith("com.alightcreative") != true) { kept += def.key; continue }
                exported++
                if (def.key in rough) { approximate += def.key; continue }
                if (b[i]["id"] != a[i]["id"]) { failures += "${file.name}: ${a[i]["id"]} came back as ${b[i]["id"]} via ${o[i]["id"]}"; continue }
                for (p in def.params) {
                    val times = property(a[i], p.id)?.takeIf { it.isKeyframed }?.keyframes?.map { it.t } ?: listOf(0f)
                    val x = values(a[i], p.id, p.missingDefault, times); val y = values(b[i], p.id, p.missingDefault, times)
                    if (x.size != y.size || x.indices.any { !same(x[it], y[it]) }) failures += "${file.name}: ${def.key} via ${o[i]["id"]}: ${p.id} $x -> $y"
                }
            }
        }
        println("exported $exported of $total effects, ${failures.size} differences")
        println("not exported: $kept")
        println("approximate: $approximate")
        failures.distinct().forEach(::println)
        assertTrue(exported > 0)
        assertTrue(failures.distinct().joinToString("\n"), failures.isEmpty())
    }
}
