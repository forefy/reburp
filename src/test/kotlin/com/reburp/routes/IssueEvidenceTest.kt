package com.reburp.routes

import com.reburp.CreateIssueRequest
import com.reburp.openApiJson
import kotlinx.serialization.json.*
import kotlin.test.*

class IssueEvidenceTest {
    private val sample = Json.decodeFromJsonElement<CreateIssueRequest>(
        listOf("paths", "/api/issues", "post", "requestBody", "content", "application/json", "example")
            .fold(Json.parseToJsonElement(openApiJson())) { node, key -> node.jsonObject.getValue(key) }
    )

    @Test fun swaggerExample() {
        assertNotNull(sample.http_response)
        assertEquals(EvidenceTarget("example.com", 443, true), sample.evidenceTarget())
    }

    @Test fun portAndScheme() {
        val http = sample.copy(base_url = "http://example.com/path", http_response = null)
        assertEquals(EvidenceTarget("example.com", 80, false), http.evidenceTarget())
        val custom = http.copy(base_url = "http://example.com:8080/")
        assertEquals(EvidenceTarget("example.com", 8080, false), custom.evidenceTarget())
        assertEquals(EvidenceTarget("other.example", 8443, true),
            custom.copy(target_host = "other.example", target_port = 8443, target_use_https = true).evidenceTarget())
    }

    @Test fun missingEvidence() {
        assertNull(sample.copy(http_request = null, http_response = null).evidenceTarget())
        assertFailsWith<IllegalArgumentException> { sample.copy(http_request = null).evidenceTarget() }
        assertFailsWith<IllegalArgumentException> { sample.copy(base_url = "/relative").evidenceTarget() }
    }
}
