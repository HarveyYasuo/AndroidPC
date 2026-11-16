package com.harvey.pcruntimeparaandroid.data.telemetry

import org.json.JSONObject

/**
 * Public telemetry transport is deliberately SUSPENDED in AndroidPC 0.7.8.
 *
 * There is no audited, developer-controlled ingestion endpoint. In particular,
 * never submit user data to a placeholder domain or silently switch to a
 * different endpoint. Re-enabling requires an explicit backend review,
 * privacy/consent review, and instrumented tests before release.
 */
internal object TelemetrySink {
    const val UPLOAD_ENABLED: Boolean = false

    /** Fail closed: no outbound telemetry requests can be made by this build. */
    @Suppress("UNUSED_PARAMETER")
    suspend fun send(events: List<JSONObject>): Boolean = false
}
