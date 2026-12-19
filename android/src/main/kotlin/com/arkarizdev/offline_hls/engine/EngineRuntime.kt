package com.arkarizdev.offline_hls.engine

import android.content.Context
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** One [JobStore] per process; new status goes straight to [JobEvents]. */
object EngineRuntime {
    private val running = ConcurrentHashMap<String, Mutex>()

    /**
     * One worker per job at a time. A cancelled worker may stop a little late;
     * its replacement waits so they never fight over the files.
     */
    suspend fun <T> exclusively(id: String, block: suspend () -> T): T =
        running.computeIfAbsent(id) { Mutex() }.withLock { block() }

    @Volatile
    private var store: JobStore? = null

    fun store(context: Context): JobStore = store ?: synchronized(this) {
        store ?: JobStore(File(context.applicationContext.noBackupFilesDir, "offline_hls_jobs"), JobEvents::emit)
            .also { store = it }
    }
}
