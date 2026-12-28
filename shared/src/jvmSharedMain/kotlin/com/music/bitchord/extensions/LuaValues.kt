package com.music.bitchord.extensions

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import org.luaj.vm2.LuaTable
import org.luaj.vm2.LuaValue

/**
 * Bidirectional Lua <-> JSON conversion at the extension boundary.
 *
 * Lua tables cross as JSON objects: sequential integer keys `1..n` become
 * arrays, anything else becomes an object. Numbers cross as doubles, which
 * the providers round where they need integers. `nil`/JSON null both mean
 * absent. Tables nested deeper than [MAX_DEPTH] are refused rather than
 * recursed forever.
 */
internal object LuaValues {
    private const val MAX_DEPTH = 32

    fun toJson(value: LuaValue, depth: Int = 0): JsonElement {
        if (depth > MAX_DEPTH) error("extension value nested too deep")
        // NOTE: LuaJ's isstring()/isnumber() follow Lua coercion semantics
        // (numeric strings count as numbers, numbers count as strings), so
        // match on the exact JVM type instead of those predicates.
        return when {
            value is org.luaj.vm2.LuaNil -> JsonNull
            value is org.luaj.vm2.LuaBoolean -> JsonPrimitive(value.toboolean())
            value is org.luaj.vm2.LuaString -> JsonPrimitive(value.tojstring())
            value is org.luaj.vm2.LuaNumber -> {
                // Lua has only doubles; GraphQL Ints reject `50.0`, so whole
                // numbers cross as longs.
                val d = value.todouble()
                if (d % 1.0 == 0.0 && kotlin.math.abs(d) < 9e15) JsonPrimitive(value.tolong())
                else JsonPrimitive(d)
            }
            value is LuaTable -> tableToJson(value, depth)
            else -> error("extension returned unsupported value: ${value.typename()}")
        }
    }

    private fun tableToJson(table: LuaTable, depth: Int): JsonElement {
        var n = 0
        var sequential = true
        val keys = mutableListOf<LuaValue>()
        var key = table.next(LuaValue.NIL).arg1()
        while (!key.isnil()) {
            keys += key
            n++
            if (!key.isint() || key.toint() != n) sequential = false
            key = table.next(key).arg1()
        }
        // Lua has one table type, so an empty table is ambiguous. The bridge
    // contract says empty means an empty list: providers only ever send
    // empty arrays (filters, items), never empty objects.
    if (n == 0) return JsonArray(emptyList())
        if (sequential) {
            return JsonArray((1..n).map { toJson(table.get(it), depth + 1) })
        }
        return buildJsonObject {
            for (k in keys) {
                if (k.isstring() || k.isnumber()) {
                    put(k.tojstring(), toJson(table.get(k), depth + 1))
                }
            }
        }
    }

    fun fromJson(element: JsonElement, depth: Int = 0): LuaValue {
        if (depth > MAX_DEPTH) error("extension value nested too deep")
        return when (element) {
            is JsonNull -> LuaValue.NIL
            is JsonArray -> LuaTable().also { table ->
                element.forEachIndexed { index, child ->
                    table.set(index + 1, fromJson(child, depth + 1))
                }
            }
            is JsonObject -> LuaTable().also { table ->
                for ((k, v) in element) table.set(k, fromJson(v, depth + 1))
            }
            is JsonPrimitive -> when {
                element.isString -> LuaValue.valueOf(element.content)
                else -> element.content.toBooleanStrictOrNull()?.let { LuaValue.valueOf(it) }
                    ?: element.content.toDoubleOrNull()?.let { LuaValue.valueOf(it) }
                    ?: LuaValue.valueOf(element.content)
            }
        }
    }
}
