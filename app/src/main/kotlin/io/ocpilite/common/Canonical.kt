package io.ocpilite.common

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.node.JsonNodeFactory
import java.security.MessageDigest

/**
 * Canonical JSON: object keys sorted, numbers normalised (12.50 == 12.5). Two semantically equal
 * documents serialise to the same string, so their hashes match even if the sender re-serialised
 * the body differently on a retry.
 */
object Canonical {
    private val factory = JsonNodeFactory.withExactBigDecimals(true)

    fun normalize(node: JsonNode): JsonNode = when {
        node.isObject -> factory.objectNode().also { out ->
            node.properties().map { it.key }.sorted().forEach { k -> out.set<JsonNode>(k, normalize(node.get(k))) }
        }
        node.isArray -> factory.arrayNode().also { out -> node.forEach { out.add(normalize(it)) } }
        node.isNumber -> factory.numberNode(node.decimalValue().stripTrailingZeros())
        else -> node
    }

    fun string(node: JsonNode): String = Json.mapper.writeValueAsString(normalize(node))

    fun sha256(node: JsonNode): String =
        MessageDigest.getInstance("SHA-256").digest(string(node).toByteArray()).joinToString("") { "%02x".format(it) }
}
