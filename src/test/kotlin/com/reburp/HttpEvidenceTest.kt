package com.reburp

import burp.api.montoya.http.message.HttpRequestResponse
import java.lang.reflect.Proxy
import kotlin.test.Test
import kotlin.test.assertEquals

class HttpEvidenceTest {
    @Test fun nullNotesPreserveBothMessages() {
        // Montoya can return null from the Java notes() method on unannotated evidence.
        fun stub(type: Class<*>, text: String = ""): Any =
            Proxy.newProxyInstance(type.classLoader, arrayOf(type)) { _, method, _ ->
                when (method.name) {
                    "annotations" -> stub(method.returnType)
                    "notes" -> null
                    "request", "response" -> stub(method.returnType, method.name)
                    "toString" -> text
                    "url" -> "https://example.com/"
                    "method" -> "GET"
                    "statusCode" -> 200.toShort()
                    "toByteArray" -> stub(method.returnType)
                    "length" -> text.length
                    else -> error(method.name)
                }
            }

        val exchange = stub(HttpRequestResponse::class.java) as HttpRequestResponse
        val entry = exchange.toDto()
        assertEquals("", entry.notes)
        assertEquals("request", entry.request)
        assertEquals("response", entry.response)
    }
}
