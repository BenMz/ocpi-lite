package io.ocpilite.common

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.SerializationFeature
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper

/**
 * A plain mapper for JSONB columns. It is deliberately separate from Micronaut's HTTP mapper:
 * stored JSON is always the raw OCPI (snake_case) document, so it needs no naming strategy.
 */
object Json {
    val mapper: ObjectMapper = jacksonObjectMapper()
        .registerModule(JavaTimeModule())
        .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS)
        .configure(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS, true)

    fun write(node: Any): String = mapper.writeValueAsString(node)
    fun read(text: String): JsonNode = mapper.readTree(text)
}
