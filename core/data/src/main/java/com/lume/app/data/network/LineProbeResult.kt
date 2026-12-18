package com.lume.app.data.network

/** Result of a credential-free probe of one source host. */
data class LineProbeResult(
    val host: String,
    val reachable: Boolean,
    val statusCode: Int?,
    val elapsedMillis: Long?,
    /** Exception type only; URLs, headers, cookies and response bodies are never retained. */
    val failure: String?,
)
