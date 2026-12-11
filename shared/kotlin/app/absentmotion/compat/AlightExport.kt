package app.absentmotion.compat

import app.absentmotion.effects.EffectCatalog
import app.absentmotion.effects.EffectDefinition
import app.absentmotion.effects.EffectParam
import app.absentmotion.model.Keyframe
import app.absentmotion.model.Scene
import app.absentmotion.model.XmlNode
import app.absentmotion.model.finiteFloat
import app.absentmotion.model.formatFloats
import app.absentmotion.model.isKeyframed
import app.absentmotion.model.keyframes
import app.absentmotion.model.valueAt
import app.absentmotion.model.withKeyframes
import app.absentmotion.platform.Context
import org.json.JSONObject
import java.util.Locale
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.withSign

// Writes our effects the way Alight Motion saves its own, so an exported XML opens in Alight with the effects in place.
// It runs the import rules (foreign.json) backwards and picks the Alight effect that keeps the most of each of ours.
// Effects that Alight does not have are left as they are.
class AlightExport(
    rules: Map<String, EffectMigration.Rule>,
    private val catalog: EffectCatalog,
    private val types: Map<String, Map<String, String>> = emptyMap(),
    private val match: Map<String, Match> = emptyMap(),
) {
    class Match(val rank: Int, val current: Boolean)

    private class Candidate(val id: String, val rule: EffectMigration.Rule)

    private val candidates: Map<String, List<Candidate>> = rules.entries
        .filter { it.key.startsWith("com.alightcreative") }
        .flatMap { (id, rule) -> (rule.prefer + rule).map { Candidate(id, it) } }
        .groupBy { it.rule.to }

    // approximate gets the key of every effect that Alight can only show approximately.
    fun scene(scene: Scene, approximate: (String) -> Unit = {}): Scene {
        val w = scene.node["width"]?.finiteFloat()?.takeIf { it > 0f } ?: 1080f
        val h = scene.node["height"]?.finiteFloat()?.takeIf { it > 0f } ?: 1080f
        return Scene(visit(scene.node, floatArrayOf(w, h, 0f, w, h, w, h), approximate))
    }

    private fun visit(node: XmlNode, dims: FloatArray, approximate: (String) -> Unit): XmlNode {
        if (node.name == "effect") {
            val own = node["id"]?.let(catalog::find) ?: return node
            return candidates[own.key]?.let { effect(node, own, it, dims, approximate) } ?: node
        }
        if (node.children.isEmpty()) return node
        val inner = if (node.name in Scene.LAYER_TAGS) layerDims(node, dims) else dims
        return node.copy(children = node.children.map { visit(it, inner, approximate) })
    }

    private fun layerDims(layer: XmlNode, dims: FloatArray): FloatArray {
        val size = layer.children.firstOrNull { it.name == "property" && it["name"] == "size" }?.valueAt(0f)
            ?.split(',')?.mapNotNull { it.trim().finiteFloat() }?.takeIf { it.size >= 2 && it[0] > 0f && it[1] > 0f }
        val transform = layer.child("transform")
        val scale = transform?.child("scale")?.valueAt(0f)?.split(',')?.mapNotNull { it.trim().finiteFloat() }.orEmpty()
        val rotation = transform?.child("rotation")?.valueAt(0f)?.split(',')?.firstOrNull()?.trim()?.finiteFloat() ?: 0f
        val sx = abs(scale.getOrElse(0) { 1f }); val sy = abs(scale.getOrElse(1) { scale.getOrElse(0) { 1f } })
        val w = size?.let { 2 * it[0] } ?: dims[0]; val h = size?.let { 2 * it[1] } ?: dims[1]
        return floatArrayOf(w, h, dims[2] + rotation, w * sx, h * sy, dims[5], dims[6])
    }

    private class Built(val properties: List<XmlNode>, val lost: Int)

    private fun effect(effect: XmlNode, own: EffectDefinition, choices: List<Candidate>, dims: FloatArray, approximate: (String) -> Unit): XmlNode {
        val props = own.params.associate { p ->
            p.id to (effect.children.firstOrNull { it.name == "property" && it["name"] == p.id }
                ?: XmlNode("property", mapOf("name" to p.id, "type" to p.type, "value" to p.missingDefault)))
        }
        val (choice, built) = choices.map { it to build(it, own, props, dims) }.minWith(
            compareBy<Pair<Candidate, Built>>({ it.second.lost }, { it.first.id !in types },
                { match[it.first.id]?.rank ?: 9 }, { match[it.first.id]?.current != true }, { -version(it.first.id) }),
        )
        if (built.lost > 0) approximate(own.key)
        val attrs = linkedMapOf("id" to choice.id)
        if (effect["hidden"] == "true") attrs["hidden"] = "true"
        attrs["locallyApplied"] = effect["locallyApplied"] ?: "true"
        effect.attrs.forEach { (k, v) -> if (k !in setOf("id", "hidden", "locallyApplied", "name", "version", "pack")) attrs[k] = v }
        return effect.copy(attrs = attrs, children = built.properties + effect.children.filter { it.name != "property" })
    }

    private fun version(id: String) = Regex("(\\d+)$").find(id)?.value?.toIntOrNull() ?: 1

    private class Part(val component: Int, val param: EffectParam?, val c: EffectMigration.Conversion, val source: XmlNode?)

    private fun build(choice: Candidate, own: EffectDefinition, props: Map<String, XmlNode>, dims: FloatArray): Built {
        val rule = choice.rule
        val known = types[choice.id].orEmpty()
        val used = HashSet<String>()
        var lost = 0
        val out = ArrayList<XmlNode>()
        val gates = rule.params.values.flatten().mapNotNull { it?.gate }.toSet()
        val turn = rule.turn?.takeIf { t -> t.to.all { id -> own.params.any { it.id == id } } }
        val turned = turn?.let { setOf(it.quat, it.spin) }.orEmpty()

        // Which of our parameters feed each Alight parameter. Where several of ours come from one Alight value, value() finds the one that gives back all of them.
        val plan = linkedMapOf<String, List<Part>>()
        for ((name, conversions) in rule.params) {
            if (name in gates || name in turned) continue
            val split = conversions.size > 1
            plan[name] = conversions.mapIndexedNotNull { i, c ->
                if (c == null || c.ignore) return@mapIndexedNotNull null
                val param = c.to?.let { to -> own.params.firstOrNull { it.id == to } }
                val component = if (c.component >= 0) c.component else if (split && c.take == 0) i else -1
                if (param == null) return@mapIndexedNotNull c.neutral?.let { Part(component, null, c, null) }
                used += param.id
                if (!invertible(c)) {
                    if (changed(props.getValue(param.id), param)) lost++
                    return@mapIndexedNotNull null
                }
                Part(component, param, c, props.getValue(param.id))
            }.sortedBy { if (it.param == null) 2 else if (it.c.polar) 1 else 0 }
        }
        val typeOf = { name: String -> known[name] ?: plan[name]?.takeIf { it.isNotEmpty() }?.let(::guessType) ?: "float" }

        fun alightAt(name: String, t: Float, depth: Int = 0, loss: () -> Unit = {}): String? {
            val parts = plan[name]?.takeIf { it.isNotEmpty() } ?: return null
            if (depth > 3) return null
            return value(parts, typeOf(name), t, dims, loss) { c, at -> context(c, at, depth) { n, tt, d -> alightAt(n, tt, d) } }
        }

        for ((name, parts) in plan) {
            if (parts.isEmpty()) continue
            val type = typeOf(name)
            val linked = parts.flatMap { listOfNotNull(it.c.plus, it.c.over, it.c.times) }.flatMap { plan[it].orEmpty() }
            val sources = (parts + linked).mapNotNull { it.source }.filter { it.isKeyframed }.distinct()
            var partial = false
            val loss = { partial = true }
            val property = if (sources.isEmpty()) alightAt(name, 0f, loss = loss)?.let { XmlNode("property", linkedMapOf("name" to name, "type" to type, "value" to it)) }
            else {
                val keys = sources.flatMap { it.keyframes }
                val times = keys.map { it.t }.distinct().sorted()
                val values = times.map { t -> alightAt(name, t, loss = loss) }
                if (values.any { it == null }) null
                else XmlNode("property", linkedMapOf("name" to name, "type" to type)).withKeyframes(times.mapIndexed { i, t ->
                    keys.first { it.t == t }.let { k -> Keyframe(t, values[i]!!, k.e, k.gen, k.extra) }
                })
            }
            if (property == null) { lost++; continue }
            if (partial) lost++
            out += property
        }
        // An Alight value that one of ours is divided by, but that none of ours sets, is written as the import assumes it.
        for (c in plan.values.flatten().map { it.c }) {
            for (name in listOfNotNull(c.over, c.times)) {
                if (out.none { it["name"] == name } && c.overDefault != null && name !in gates && name !in turned) {
                    out += XmlNode("property", linkedMapOf("name" to name, "type" to (known[name] ?: "float"), "value" to c.overDefault))
                }
            }
        }
        for (gate in gates) {
            val c = rule.params.values.flatten().first { it?.gate == gate }!!
            val colour = c.to?.let { props[it]?.valueAt(0f) }
            out += XmlNode("property", linkedMapOf("name" to gate, "type" to (known[gate] ?: "bool"), "value" to (colour?.let { channel(it, 0) }?.let { it > 0 } ?: true).toString()))
        }
        if (turn != null) {
            turn.to.forEach { used += it }
            out += orientation(turn, rule, props, known)
            if (turn.spin.isNotEmpty()) out += XmlNode("property", linkedMapOf("name" to turn.spin, "type" to (known[turn.spin] ?: "vec3"), "value" to "0.000000,0.000000,0.000000"))
        } else {
            rule.turn?.to?.forEach { id -> used += id; own.params.firstOrNull { it.id == id }?.let { if (changed(props.getValue(id), it)) lost++ } }
        }
        // The import gives every parameter no Alight value feeds the value in "set", or else our default.
        for (p in own.params) {
            if (p.id in used) continue
            val fixed = rule.set[p.id]
            if (values(props.getValue(p.id)).any { !same(it, fixed ?: p.default) }) lost++
        }
        return Built(out, lost)
    }

    private fun orientation(turn: EffectMigration.Turn, rule: EffectMigration.Rule, props: Map<String, XmlNode>, known: Map<String, String>): XmlNode {
        val base = turn.to.map { id -> rule.set[id]?.toDoubleOrNull() ?: 0.0 }.toDoubleArray()
        val sources = turn.to.map { props.getValue(it) }
        fun at(t: Float) = Orientation.quaternionOf(DoubleArray(3) { sources[it].valueAt(t)?.trim()?.toDoubleOrNull() ?: 0.0 }, base, turn.inverse, turn.sphere)
        fun text(q: DoubleArray) = q.joinToString(",") { String.format(Locale.US, "%.6f", it) }
        val property = XmlNode("property", linkedMapOf("name" to turn.quat, "type" to (known[turn.quat] ?: "quat")))
        val keys = sources.filter { it.isKeyframed }.flatMap { it.keyframes }
        if (keys.isEmpty()) return property.with("value", text(at(0f)))
        var previous: DoubleArray? = null
        return property.withKeyframes(keys.map { it.t }.distinct().sorted().map { t ->
            var q = at(t)
            previous?.let { p -> if ((0..3).sumOf { p[it] * q[it] } < 0) q = DoubleArray(4) { -q[it] } }
            previous = q
            val k = keys.first { it.t == t }
            Keyframe(t, text(q), k.e, k.gen, k.extra)
        })
    }

    // What a conversion depends on besides its own value: a sibling added to it and siblings it is divided by.
    private class Link(val shift: Float, val divisor: Float)

    private fun context(c: EffectMigration.Conversion, t: Float, depth: Int, alightAt: (String, Float, Int) -> String?): Link? {
        val shift = c.plus?.let { name -> ((alightAt(name, t, depth + 1) ?: return null).split(',')[0].trim().finiteFloat() ?: return null) * c.plusScale } ?: 0f
        val over = c.over?.let { name -> length(alightAt(name, t, depth + 1) ?: c.overDefault) } ?: 1f
        val times = c.times?.let { name -> (alightAt(name, t, depth + 1) ?: c.overDefault)?.split(',')?.get(0)?.trim()?.finiteFloat() } ?: 1f
        return Link(shift, over / times)
    }

    private fun invertible(c: EffectMigration.Conversion) =
        c.per != "texture" && c.power != 0f && (c.scale != 0f || c.texts.isNotEmpty())

    private fun values(node: XmlNode) = if (node.isKeyframed) node.keyframes.map { it.v } else listOfNotNull(node["value"])

    // Anything an Alight effect has no value for comes back from the import at our default.
    private fun changed(node: XmlNode, param: EffectParam) = values(node).any { !same(it, param.default) }

    private fun guessType(parts: List<Part>): String {
        val c = parts.first().c
        val param = parts.firstNotNullOfOrNull { it.param }
        return when {
            c.values.keys.any { it == "true" || it == "false" } -> "bool"
            parts.size > 1 || parts.any { it.component >= 0 } -> "vec${maxOf(2, parts.maxOf { it.component } + 1)}"
            c.slot >= 0 -> "float"
            param?.kind == "choice" -> "int"
            else -> param?.type ?: "float"
        }
    }

    private fun value(parts: List<Part>, type: String, t: Float, dims: FloatArray, loss: () -> Unit, context: (EffectMigration.Conversion, Float) -> Link?): String? {
        fun part(p: Part): String? {
            if (p.source == null) return p.c.neutral
            val link = context(p.c, t) ?: return null
            return back(p.source.valueAt(t) ?: return null, p.c, p.component, dims, link)
        }
        // One Alight value for a group of ours: the candidate that gives back the most of them.
        fun group(members: List<Part>): String? {
            val own = members.map { part(it) }
            if (members.size == 1) return own[0]
            val keys = members.flatMap { it.c.values.keys }.filter { it.toFloatOrNull() != null }
            val candidates = (own.filterNotNull() + keys).distinct()
            fun fits(x: String, i: Int): Boolean {
                val p = members[i]
                if (own[i] != null && same(own[i]!!, x)) return true
                if (p.source == null || p.c.slot >= 0) return false
                val link = context(p.c, t) ?: return false
                val target = p.source.valueAt(t) ?: return false
                return forward(x, p.c, p.component, dims, link)?.let { same(it, target) } == true
            }
            val best = candidates.maxByOrNull { x -> members.indices.count { fits(x, it) } } ?: return null
            if (members.indices.any { !fits(best, it) }) loss()
            return best
        }
        val groups = parts.groupBy { maxOf(it.component, 0) }
        if (groups.size == 1 && parts.all { it.component < 0 }) return format(group(parts) ?: return null, type)
        val size = when (type) { "vec2" -> 2; "vec3" -> 3; "vec4" -> 4; else -> parts.maxOf { maxOf(it.component, 0) + maxOf(it.c.take, 1) } }
        val out = arrayOfNulls<String>(size)
        for ((start, members) in groups) {
            val text = group(members) ?: if (members.all { it.source == null }) continue else return null
            val values = text.split(',')
            for (i in values.indices) if (start + i < size && out[start + i] == null) out[start + i] = values[i].trim()
        }
        return format(out.joinToString(",") { it ?: "0.000000" }, type)
    }

    // The import's conversion of one Alight value, to check a candidate against our value.
    private fun forward(text: String, c: EffectMigration.Conversion, component: Int, dims: FloatArray, link: Link): String? {
        if (c.texts.isNotEmpty()) return c.texts[text.trim().finiteFloat()?.toInt()?.toString()]
        val t = text.trim()
        if (t == "true" || t == "false") return c.values[t]?.let { formatFloats(floatArrayOf(it)) } ?: t
        if (t.startsWith("#")) return t
        val parts = t.split(',').let { if (c.take > 0) it.take(c.take) else it }
        val numbers = parts.map { p ->
            val n = p.trim().finiteFloat() ?: return null
            c.values[n.toInt().toString()]?.takeIf { n % 1f == 0f } ?: c.otherwise ?: n
        }.let { n -> if (n.size == 1 && c.pad.isNotEmpty()) c.pad.map { if (it.isNaN()) n[0] else it } else n }
        if (c.polar && numbers.size >= 2) return formatFloats(floatArrayOf(Math.toDegrees(kotlin.math.atan2(-numbers[1], numbers[0]).toDouble()).toFloat() * c.scale + c.offset))
        return formatFloats(FloatArray(numbers.size) { i ->
            val axis = (if (component >= 0) component else i) % 2
            val size = scale(c, axis, dims)
            val texel = if (c.per == "screenMilli") minOf(dims[5], dims[6]) / 1000f else 1f
            val shown = if (c.relative) numbers[i] * texel / dims[axis] + 0.5f else numbers[i]
            val base = shown * c.signs.getOrElse(i) { 1f } + c.pre.getOrElse(i) { 0f }
            val raised = if (c.power == 1f) base else abs(base).pow(c.power).withSign(base)
            (raised * c.scale * size / link.divisor + c.offset + link.shift + if (c.turn) dims[2] else 0f).coerceIn(c.min, c.max)
        })
    }

    private fun scale(c: EffectMigration.Conversion, axis: Int, dims: FloatArray) = when (c.per) {
        "width" -> dims[0]; "height" -> dims[1]; "short" -> minOf(dims[0], dims[1]); "spanWidth" -> dims[3]; "spanHeight" -> dims[4]
        "span" -> dims[3 + axis]; "screenShort" -> minOf(dims[5], dims[6]); else -> 1f
    }

    private fun back(text: String, c: EffectMigration.Conversion, component: Int, dims: FloatArray, link: Link): String? {
        if (c.texts.isNotEmpty()) return c.texts.entries.firstOrNull { it.value == text }?.key
        val t = text.trim()
        val numbers = when {
            c.slot >= 0 && t.startsWith("#") -> listOf((channel(t, c.slot) ?: return null) / 255f)
            c.slot >= 0 -> listOf(t.split(',').getOrNull(c.slot)?.trim()?.finiteFloat() ?: return null)
            t.startsWith("#") || t == "true" || t == "false" -> return t
            else -> t.split(',').map { it.trim().finiteFloat() ?: return null }
        }
        if (c.polar) {
            // Only the direction counts, so any length does; the import's usual one keeps a depth divided by it in range.
            val a = Math.toRadians(((numbers[0] - c.offset) / c.scale).toDouble())
            return formatFloats(floatArrayOf((Light * kotlin.math.cos(a)).toFloat(), (-Light * kotlin.math.sin(a)).toFloat()))
        }
        val shown = numbers.mapIndexed { i, y ->
            val axis = (if (component >= 0) component else i) % 2
            val texel = if (c.per == "screenMilli") minOf(dims[5], dims[6]) / 1000f else 1f
            val raised = (y - c.offset - link.shift - if (c.turn) dims[2] else 0f) * link.divisor / (c.scale * scale(c, axis, dims))
            val base = if (c.power == 1f) raised else abs(raised).pow(1f / c.power).withSign(raised)
            val n = (base - c.pre.getOrElse(i) { 0f }) / c.signs.getOrElse(i) { 1f }
            if (c.relative) (n - 0.5f) * dims[axis] / texel else n
        }
        val picked = if (c.pad.isNotEmpty() && shown.size > 1) listOf(shown[c.pad.indexOfFirst { it.isNaN() }.coerceIn(0, shown.size - 1)]) else shown
        val keys = picked.map { n -> c.values.entries.firstOrNull { abs(it.value - n) < 1e-3f }?.key }
        if (c.otherwise != null && keys.any { it == null }) return null
        if (picked.size == 1 && (keys[0] == "true" || keys[0] == "false")) return keys[0]
        return formatFloats(FloatArray(picked.size) { i -> keys[i]?.toFloatOrNull() ?: picked[i] })
    }

    // null when Alight cannot hold the value, such as a fraction in a whole number.
    private fun format(text: String, type: String): String? {
        val first = text.split(',')[0].trim()
        val number = first.finiteFloat() ?: when (first) { "true" -> 1f; "false" -> 0f; else -> null }
        return when (type) {
            "bool" -> if (first == "true" || first == "false") first else number?.let { (it >= 0.5f).toString() }
            "int" -> number?.takeIf { abs(it - it.roundToInt()) < 1e-3f }?.roundToInt()?.toString()
            "float" -> number?.let { formatFloats(floatArrayOf(it)) }
            "color" -> text.trim().takeIf { it.startsWith("#") }
            else -> text
        }
    }

    private fun channel(colour: String, slot: Int): Int? {
        val hex = colour.trim().removePrefix("#").let { if (it.length == 6) "ff$it" else it }
        return hex.takeIf { it.length == 8 }?.chunked(2)?.getOrNull(slot)?.toIntOrNull(16)
    }

    private fun length(text: String?): Float =
        text?.split(',')?.mapNotNull { it.trim().finiteFloat() }?.let { hypot(it.getOrElse(0) { 0f }, it.getOrElse(1) { 0f }) }?.takeIf { it > 0f } ?: 1f

    private fun same(a: String, b: String): Boolean {
        val x = a.split(',').map { it.trim().finiteFloat() }
        val y = b.split(',').map { it.trim().finiteFloat() }
        return if (x.all { it != null } && y.all { it != null }) x.size == y.size && x.indices.all { abs(x[it]!! - y[it]!!) < 1e-4f }
        else a.trim().equals(b.trim(), true)
    }

    companion object {
        const val ASSET = "effects/alight-export.json"
        private const val Light = 106.066f

        fun read(context: Context, catalog: EffectCatalog = EffectCatalog.read(context)): AlightExport =
            parse(context.assets.open(EffectMigration.ASSET).bufferedReader().use { it.readText() },
                context.assets.open(ASSET).bufferedReader().use { it.readText() }, catalog)

        fun parse(foreign: String, table: String, catalog: EffectCatalog): AlightExport {
            val root = JSONObject(table)
            val types = root.optJSONObject("types") ?: JSONObject()
            val match = root.optJSONObject("match") ?: JSONObject()
            return AlightExport(
                EffectMigration.parse(foreign, catalog).rules,
                catalog,
                types.keys().asSequence().associateWith { id -> types.getJSONObject(id).let { o -> o.keys().asSequence().associateWith { o.getString(it) } } },
                match.keys().asSequence().associateWith { id -> match.getJSONObject(id).let { Match(it.optInt("rank", 9), it.optBoolean("current")) } },
            )
        }
    }
}
