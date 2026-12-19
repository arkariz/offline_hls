package com.arkarizdev.offline_hls.engine

import com.arkarizdev.offline_hls.HlsJobStatus
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow

/** One stream for the whole process; it lives even when the Flutter UI is gone. */
object JobEvents {
    private val shared = MutableSharedFlow<HlsJobStatus>(
        replay = 0,
        extraBufferCapacity = 256,
        // A slow collector must never hold up the worker.
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )

    val updates: Flow<HlsJobStatus> = shared.asSharedFlow()

    fun emit(status: HlsJobStatus) {
        shared.tryEmit(status)
    }
}
