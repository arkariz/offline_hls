package com.arkarizdev.offline_hls.engine

import com.arkarizdev.offline_hls.HlsJobPhase
import org.junit.Assert.assertEquals
import org.junit.Test

class NetworkPolicyTest {
    private val online = NetCaps(internet = true, validated = true)

    @Test
    fun noNetworkWaits() {
        assertEquals(HlsJobPhase.WAITING_NETWORK, NetworkPolicy.idlePhase(null))
    }

    @Test
    fun unvalidatedOrNoInternetWaits() {
        assertEquals(HlsJobPhase.WAITING_NETWORK, NetworkPolicy.idlePhase(online.copy(validated = false)))
        assertEquals(HlsJobPhase.WAITING_NETWORK, NetworkPolicy.idlePhase(online.copy(internet = false)))
    }

    @Test
    fun validatedNetworkIsQueued() {
        assertEquals(HlsJobPhase.QUEUED, NetworkPolicy.idlePhase(online))
    }

    @Test
    fun unmeteredOnlyNeedsAnUnmeteredNetwork() {
        val cellular = NetCaps(internet = true, validated = true, notMetered = false)
        assertEquals(HlsJobPhase.QUEUED, NetworkPolicy.idlePhase(cellular))
        assertEquals(HlsJobPhase.WAITING_NETWORK, NetworkPolicy.idlePhase(cellular, unmeteredOnly = true))
        assertEquals(HlsJobPhase.QUEUED, NetworkPolicy.idlePhase(online, unmeteredOnly = true))
        assertEquals(HlsJobPhase.WAITING_NETWORK, NetworkPolicy.idlePhase(null, unmeteredOnly = true))
        assertEquals(false, NetworkPolicy.requestAllowed(cellular, unmeteredOnly = true))
        assertEquals(true, NetworkPolicy.requestAllowed(cellular, unmeteredOnly = false))
        assertEquals(true, NetworkPolicy.requestAllowed(null, unmeteredOnly = false))
    }
}
