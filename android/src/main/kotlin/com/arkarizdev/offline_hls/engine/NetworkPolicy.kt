package com.arkarizdev.offline_hls.engine

import com.arkarizdev.offline_hls.HlsJobPhase

/** Capabilities of the active network; null elsewhere means no network. */
data class NetCaps(val internet: Boolean, val validated: Boolean)

/** Pure decision: is there a suitable network, and which phase does an idle job show. */
object NetworkPolicy {
    fun suitable(caps: NetCaps?): Boolean = caps != null && caps.internet && caps.validated

    /** Phase for a job waiting its turn (just enqueued, stopped by the system, or retrying). */
    fun idlePhase(caps: NetCaps?): HlsJobPhase =
        if (suitable(caps)) HlsJobPhase.QUEUED else HlsJobPhase.WAITING_NETWORK
}
