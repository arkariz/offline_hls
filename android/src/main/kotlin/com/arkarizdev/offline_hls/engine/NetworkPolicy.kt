package com.arkarizdev.offline_hls.engine

import com.arkarizdev.offline_hls.HlsJobPhase

/** Capabilities of the active network; null elsewhere means no network. */
data class NetCaps(val internet: Boolean, val validated: Boolean, val notMetered: Boolean = true)

/** Pure decision: is there a suitable network, and which phase does an idle job show. */
object NetworkPolicy {
    fun suitable(caps: NetCaps?, unmeteredOnly: Boolean = false): Boolean =
        caps != null && caps.internet && caps.validated && (!unmeteredOnly || caps.notMetered)

    /** Whether a request may go out now. Without the restriction it may always try. */
    fun requestAllowed(caps: NetCaps?, unmeteredOnly: Boolean): Boolean = !unmeteredOnly || caps?.notMetered == true

    /** Phase for a job waiting its turn (just enqueued, stopped by the system, or retrying). */
    fun idlePhase(caps: NetCaps?, unmeteredOnly: Boolean = false): HlsJobPhase =
        if (suitable(caps, unmeteredOnly)) HlsJobPhase.QUEUED else HlsJobPhase.WAITING_NETWORK
}
