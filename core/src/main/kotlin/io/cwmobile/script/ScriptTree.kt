package io.cwmobile.script

/** Comparison / assignment operator found between a key and its value. */
enum class Op(val text: String) {
    EQ("="), LT("<"), GT(">"), LE("<="), GE(">="), NE("!="), EQQ("?="), EQEQ("==");

    companion object {
        fun of(text: String): Op? = entries.firstOrNull { it.text == text }
    }
}

sealed interface Value

/** A bare or quoted scalar. [quoted] tells them apart (quoted values are never numbers/keywords). */
class Scalar(val text: String, val quoted: Boolean = false) : Value {
    fun asInt(): Int? = text.toIntOrNull() ?: text.toDoubleOrNull()?.toInt()
    fun asDouble(): Double? = text.toDoubleOrNull()
    fun asBool(): Boolean? = when (text) {
        "yes", "true" -> true
        "no", "false" -> false
        else -> null
    }

    override fun toString(): String = if (quoted) "\"$text\"" else text
}

/**
 * A `{ ... }` block. Entries keep source order; repeated keys are preserved.
 * Keyless entries (list items such as `{ 1 2 3 }`) have `key == null`.
 * [tag] is set for tagged blocks like `rgb { 1 2 3 }` / `HSV { .. }`.
 */
class Block(val entries: List<Node>, val tag: String? = null) : Value {

    fun first(key: String): Value? {
        for (e in entries) if (e.key == key) return e.value
        return null
    }

    fun firstNode(key: String): Node? {
        for (e in entries) if (e.key == key) return e
        return null
    }

    fun has(key: String): Boolean = entries.any { it.key == key }

    fun all(key: String): List<Value> = entries.filter { it.key == key }.map { it.value }
    fun nodes(key: String): List<Node> = entries.filter { it.key == key }

    fun block(key: String): Block? = first(key) as? Block
    fun blocks(key: String): List<Block> = entries.mapNotNull { if (it.key == key) it.value as? Block else null }
    fun scalar(key: String): Scalar? = first(key) as? Scalar
    fun string(key: String): String? = scalar(key)?.text
    fun int(key: String): Int? = scalar(key)?.asInt()
    fun double(key: String): Double? = scalar(key)?.asDouble()
    fun bool(key: String): Boolean? = scalar(key)?.asBool()

    /** All scalar values of a repeated key, e.g. several `add_core_of = X`. */
    fun strings(key: String): List<String> =
        entries.mapNotNull { if (it.key == key) (it.value as? Scalar)?.text else null }

    /** Keyless scalar items, e.g. the province ids in `provinces = { 1 2 3 }`. */
    fun items(): List<String> = entries.mapNotNull { if (it.key == null) (it.value as? Scalar)?.text else null }
    fun intItems(): List<Int> = entries.mapNotNull { if (it.key == null) (it.value as? Scalar)?.asInt() else null }
    fun numberItems(): List<Double> =
        entries.mapNotNull { if (it.key == null) (it.value as? Scalar)?.asDouble() else null }

    /** Keyed entries only, in order. */
    fun keyed(): List<Node> = entries.filter { it.key != null }

    override fun toString(): String = "Block(${tag ?: ""}${entries.size} entries)"
}

/** One `key op value` entry (or a keyless list item when [key] is null). [line] is 1-based. */
class Node(val key: String?, val op: Op, val value: Value, val line: Int = 0) {
    val block: Block? get() = value as? Block
    val scalar: Scalar? get() = value as? Scalar
    override fun toString(): String = "${key ?: ""} ${op.text} $value"
}

class ParseError(val line: Int, val message: String) {
    override fun toString(): String = "line $line: $message"
}

/** Result of parsing a document: [root] is the implicit top-level block. */
class ParseResult(
    val root: Block,
    val errors: List<ParseError>,
    val constants: Map<String, String>,
    val encoding: String,
) {
    val ok: Boolean get() = errors.isEmpty()
}
