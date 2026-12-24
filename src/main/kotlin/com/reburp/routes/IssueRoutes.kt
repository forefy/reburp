package com.reburp.routes

import burp.api.montoya.MontoyaApi
import burp.api.montoya.http.message.HttpRequestResponse
import burp.api.montoya.http.message.requests.HttpRequest
import burp.api.montoya.http.message.responses.HttpResponse
import burp.api.montoya.scanner.audit.issues.AuditIssue
import burp.api.montoya.scanner.audit.issues.AuditIssueConfidence
import burp.api.montoya.scanner.audit.issues.AuditIssueSeverity
import com.reburp.*
import io.ktor.http.*
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import java.net.URI

internal data class EvidenceTarget(val host: String, val port: Int, val https: Boolean)

internal fun CreateIssueRequest.evidenceTarget(): EvidenceTarget? {
    if (http_request == null) {
        require(http_response == null) { "http_response requires http_request" }
        return null
    }
    require(http_request.isNotBlank()) { "http_request must not be blank" }
    require(http_response == null || http_response.isNotBlank()) { "http_response must not be blank" }
    val url = URI(base_url)
    val host = target_host ?: url.host
    require(!host.isNullOrBlank()) { "Provide target_host or a base_url with a host" }
    val https = target_use_https ?: when (url.scheme?.lowercase()) {
        "https" -> true
        "http" -> false
        else -> error("Provide an HTTP(S) base_url or target_use_https")
    }
    val port = target_port ?: url.port.takeUnless { it == -1 } ?: if (https) 443 else 80
    require(port in 1..65535) { "Evidence port must be between 1 and 65535" }
    return EvidenceTarget(host, port, https)
}

fun Routing.issueRoutes(api: MontoyaApi) {
    post("/api/issues") {
        val req = runCatching { call.receive<CreateIssueRequest>() }.getOrElse {
            return@post call.respond(HttpStatusCode.BadRequest, ErrorResponse(it.message ?: "Bad request body"))
        }
        // Name the accepted values rather than letting valueOf's "No enum constant ..." out.
        // The vocabularies come from Montoya so they cannot drift from what Burp accepts.
        val severity = runCatching { AuditIssueSeverity.valueOf(req.severity.uppercase()) }.getOrNull()
            ?: return@post call.respond(
                HttpStatusCode.BadRequest,
                ErrorResponse("Invalid 'severity': '${req.severity}'. Allowed values: ${SEVERITIES.joinToString(", ")}")
            )
        val confidence = runCatching { AuditIssueConfidence.valueOf(req.confidence.uppercase()) }.getOrNull()
            ?: return@post call.respond(
                HttpStatusCode.BadRequest,
                ErrorResponse("Invalid 'confidence': '${req.confidence}'. Allowed values: ${CONFIDENCES.joinToString(", ")}")
            )
        runCatching {
            val typicalSeverity = runCatching {
                AuditIssueSeverity.valueOf((req.typical_severity ?: req.severity).uppercase())
            }.getOrElse { severity }

            val requestResponses: List<HttpRequestResponse> = req.evidenceTarget()?.let { target ->
                val service = httpService(target.host, target.port, target.https)
                val httpReq = HttpRequest.httpRequest(service, requireNotNull(req.http_request))
                val httpRes = req.http_response?.let { HttpResponse.httpResponse(it) }
                listOf(
                    if (httpRes != null) HttpRequestResponse.httpRequestResponse(httpReq, httpRes)
                    else HttpRequestResponse.httpRequestResponse(httpReq, null)
                )
            } ?: emptyList()

            val issue = AuditIssue.auditIssue(
                req.name,
                req.detail,
                req.remediation ?: "",
                req.base_url,
                severity,
                confidence,
                req.background ?: "",
                req.remediation_background ?: "",
                typicalSeverity,
                requestResponses
            )
            api.siteMap().add(issue)
            call.respond(MessageResponse("Issue created: ${req.name}"))
        }.onFailure { call.respond(HttpStatusCode.BadRequest, ErrorResponse(it.message ?: "Error")) }
    }
}

// Derived from Montoya so the accepted values cannot drift from what Burp actually takes.
private val SEVERITIES = AuditIssueSeverity.values().map { it.name }
private val CONFIDENCES = AuditIssueConfidence.values().map { it.name }
