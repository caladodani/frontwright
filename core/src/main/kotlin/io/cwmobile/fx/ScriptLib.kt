package io.cwmobile.fx

import io.cwmobile.data.DataRoot
import io.cwmobile.script.Block
import io.cwmobile.script.Node
import io.cwmobile.script.Scalar
import io.cwmobile.script.Value

/** Scripted effects and triggers (`common/scripted_effects`, `common/scripted_triggers`) with `$PARAM$` substitution. */
object ScriptLib {
    fun load(root: DataRoot, dir: String): Map<String, Block> {
        val out = HashMap<String, Block>()
        for (f in root.listFiles(dir, "txt")) {
            val doc = try { root.parse(f).root } catch (_: Throwable) { continue }
            for (n in doc.keyed()) { val b = n.block ?: continue; out.putIfAbsent(n.key!!, b) }
        }
        return out
    }

    private fun sub(t: String, p: Map<String, String>): String {
        if (t.indexOf('$') < 0) return t
        var r = t
        for ((k, v) in p) r = r.replace("$$k$", v)
        return r
    }

    private fun subV(v: Value, p: Map<String, String>): Value = when (v) {
        is Scalar -> if (v.text.indexOf('$') < 0) v else Scalar(sub(v.text, p), v.quoted)
        is Block -> substitute(v, p)
    }

    /** Copy of [b] with `$NAME$` replaced by the argument texts. */
    fun substitute(b: Block, p: Map<String, String>): Block =
        Block(b.entries.map { n: Node -> Node(n.key?.let { sub(it, p) }, n.op, subV(n.value, p), n.line) }, b.tag)

    private fun hasParams(b: Block): Boolean = b.entries.any { n -> (n.key?.indexOf('$') ?: -1) >= 0 || when (val v = n.value) { is Scalar -> v.text.indexOf('$') >= 0; is Block -> hasParams(v) } }

    /** The body of a scripted block called with [arg] (`name = yes` or `name = { PARAM = value }`). */
    fun expand(body: Block, arg: Value): Block {
        val params = HashMap<String, String>()
        if (arg is Block) for (n in arg.keyed()) (n.value as? Scalar)?.let { params[n.key!!] = it.text }
        return if (params.isEmpty() && !hasParams(body)) body else substitute(body, params)
    }
}
