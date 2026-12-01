// Copyright 2026 Timbereye, Inc.
// SPDX-License-Identifier: Apache-2.0
//
// Licensed under the Apache License, Version 2.0 (the "License"); you may not use this file
// except in compliance with the License. You may obtain a copy of the License at
// http://www.apache.org/licenses/LICENSE-2.0. Unless required by applicable law or agreed to in
// writing, software distributed under the License is distributed on an "AS IS" BASIS, WITHOUT
// WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
package com.timbereye.api

/**
 * A minimal JSON Schema (2020-12 subset) validator, enough for the request schemas of the OpenAPI
 * document and strict about what it does not understand: an unsupported keyword fails the test
 * instead of being ignored, so a new constraint in the YAML can never pass silently.
 * `$ref`s point at `#/components/schemas/<Name>` and resolve against [schemas].
 */
class SchemaValidator(private val schemas: Map<String, Any?>) {
    private val annotations = setOf("description", "title", "examples", "example", "default", "discriminator", "contentMediaType", "contentEncoding")
    private val known = annotations + setOf(
        "\$ref", "type", "properties", "required", "items", "minItems", "maxItems", "enum", "const", "pattern", "minimum", "maximum",
        "exclusiveMinimum", "oneOf", "anyOf", "additionalProperties", "minLength", "maxLength", "maxProperties", "propertyNames", "format",
    )

    /** All violations of [value] against schema [name]; empty when valid. */
    fun validate(name: String, value: Any?): List<String> {
        val errors = ArrayList<String>()
        check(resolve(name), value, "$", errors)
        return errors
    }

    @Suppress("UNCHECKED_CAST")
    private fun resolve(name: String): Map<String, Any?> = schemas[name] as? Map<String, Any?> ?: error("schema $name is not in the committed copy")

    @Suppress("UNCHECKED_CAST")
    private fun check(schema: Map<String, Any?>, v: Any?, path: String, errors: MutableList<String>) {
        for (k in schema.keys) require(k in known) { "unsupported schema keyword '$k' at $path: extend SchemaValidator" }
        (schema["\$ref"] as? String)?.let { check(resolve(it.substringAfterLast('/')), v, path, errors) }
        schema["type"]?.let { t ->
            val types = if (t is List<*>) t.map { it as String } else listOf(t as String)
            if (types.none { matchesType(it, v) }) {
                errors += "$path: expected $types, got ${v?.let { it::class.simpleName } ?: "null"}"
                return
            }
        }
        if ("const" in schema && schema["const"] != v) errors += "$path: expected const ${schema["const"]}, got $v"
        (schema["enum"] as? List<*>)?.let { if (v !in it) errors += "$path: $v not in enum $it" }
        if (v is String) {
            (schema["pattern"] as? String)?.let { if (!Regex(it).containsMatchIn(v)) errors += "$path: '$v' does not match $it" }
            (schema["minLength"] as? Number)?.let { if (v.length < it.toInt()) errors += "$path: shorter than $it" }
            (schema["maxLength"] as? Number)?.let { if (v.length > it.toInt()) errors += "$path: longer than $it" }
            if (schema["format"] == "date-time" && !Regex("""\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}(\.\d+)?(Z|[+-]\d{2}:\d{2})""").matches(v)) errors += "$path: '$v' is not a date-time"
            if (schema["format"] != null && schema["format"] != "date-time") errors += "$path: unsupported format ${schema["format"]}"
        }
        if (v is Number) {
            (schema["minimum"] as? Number)?.let { if (v.toDouble() < it.toDouble()) errors += "$path: $v < minimum $it" }
            (schema["maximum"] as? Number)?.let { if (v.toDouble() > it.toDouble()) errors += "$path: $v > maximum $it" }
            (schema["exclusiveMinimum"] as? Number)?.let { if (v.toDouble() <= it.toDouble()) errors += "$path: $v <= exclusiveMinimum $it" }
        }
        if (v is List<*>) {
            (schema["minItems"] as? Number)?.let { if (v.size < it.toInt()) errors += "$path: fewer than $it items" }
            (schema["maxItems"] as? Number)?.let { if (v.size > it.toInt()) errors += "$path: more than $it items" }
            (schema["items"] as? Map<String, Any?>)?.let { s -> v.forEachIndexed { i, x -> check(s, x, "$path[$i]", errors) } }
        }
        if (v is Map<*, *>) {
            val props = schema["properties"] as? Map<String, Any?> ?: emptyMap()
            (schema["required"] as? List<*>)?.forEach { if (v[it] == null && !v.containsKey(it)) errors += "$path: missing required '$it'" }
            (schema["maxProperties"] as? Number)?.let { if (v.size > it.toInt()) errors += "$path: more than $it properties" }
            (schema["propertyNames"] as? Map<String, Any?>)?.let { s -> v.keys.forEach { k -> check(s, k, "$path.<$k>", errors) } }
            for ((k, x) in v) {
                val p = props[k]
                when {
                    p != null -> check(p as Map<String, Any?>, x, "$path.$k", errors)
                    schema["additionalProperties"] == false -> errors += "$path: unexpected property '$k'"
                    schema["additionalProperties"] is Map<*, *> -> check(schema["additionalProperties"] as Map<String, Any?>, x, "$path.$k", errors)
                }
            }
        }
        (schema["anyOf"] as? List<*>)?.let { alts ->
            if (alts.none { sub -> mutableListOf<String>().also { check(sub as Map<String, Any?>, v, path, it) }.isEmpty() }) errors += "$path: matches no anyOf branch"
        }
        (schema["oneOf"] as? List<*>)?.let { alts ->
            val ok = alts.count { sub -> mutableListOf<String>().also { check(sub as Map<String, Any?>, v, path, it) }.isEmpty() }
            if (ok != 1) errors += "$path: matches $ok oneOf branches, expected exactly 1"
        }
    }

    private fun matchesType(t: String, v: Any?): Boolean = when (t) {
        "object" -> v is Map<*, *>
        "array" -> v is List<*>
        "string" -> v is String
        "boolean" -> v is Boolean
        "null" -> v == null
        "number" -> v is Number
        "integer" -> v is Long || v is Int || (v is Double && v == Math.floor(v))
        else -> error("unsupported type $t")
    }
}
