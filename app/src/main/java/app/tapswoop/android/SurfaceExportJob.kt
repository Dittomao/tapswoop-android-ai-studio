package app.tapswoop.android

import android.os.SystemClock
import android.util.Log
import org.json.JSONObject
import java.io.File
import java.util.UUID
import java.util.concurrent.ExecutorService

/** One job per WebView. Progress is polled without blocking the JS interface
 * thread. Cancellation waits for codec teardown before reporting completion. */
internal class SurfaceExportJob(
    private val worker: ExecutorService,
    private val isProtected: () -> Boolean = { ExportForegroundService.isActive() },
    private val clockMs: () -> Long = { SystemClock.elapsedRealtime() },
    private val discardPath: (String) -> Unit = { ExportStreams.discard(it) },
) {
    private class Job(startedMs: Long) {
        val id = UUID.randomUUID().toString()
        @Volatile var frame = 0
        @Volatile var cancelled = false
        @Volatile var lastPoll = startedMs
        var result: JSONObject? = null

        fun stopped(nowMs: Long, protected: Boolean): Boolean {
            val timeoutMs = if (protected) PROTECTED_POLL_TIMEOUT_MS else UNPROTECTED_POLL_TIMEOUT_MS
            return cancelled || nowMs - lastPoll > timeoutMs
        }
    }

    private var active: Job? = null
    private var closed = false

    @Synchronized
    fun start(video: File, planPath: String, audioPath: String? = null): String {
        if (closed) return ""
        // Reap any completed-but-unconsumed job left behind after a poll timeout
        // so the slot cannot wedge future exports.
        active?.let { existing ->
            val stale = existing.result ?: return ""
            discard(stale)
            active = null
        }
        val job = Job(clockMs())
        active = job
        val isStopped = { job.stopped(clockMs(), isProtected()) }
        worker.execute {
            val result = try {
                val plan = ExportStreams.surfacePlan(planPath)
                val preparedAudio = audioPath?.takeIf { it.isNotEmpty() }
                    ?.let { ExportStreams.preparedSurfaceAudio(it) }
                check(!isStopped())
                ExportStreams.renderSurface(video, plan, isStopped, preparedAudio) { job.frame = it }
            } catch (error: Throwable) {
                if (!job.cancelled) Log.w("SurfaceExport", "Falling back to WebCodecs", error)
                JSONObject().put("error", "Android surface export unavailable")
            }
            synchronized(this) {
                if (closed || isStopped()) {
                    discard(result)
                    job.result = JSONObject().put("error", "Export stopped")
                    // Release the slot once codec teardown finished so a caller
                    // that issued a single cancel call and moved on cannot wedge
                    // all future surface exports.
                    if (active === job && job.cancelled) active = null
                } else {
                    job.result = result
                }
            }
        }
        return job.id
    }

    @Synchronized
    fun status(id: String, cancel: Boolean): JSONObject {
        val job = active?.takeIf { it.id == id }
            ?: return JSONObject().put("done", true).put("error", "Unknown job")
        job.lastPoll = clockMs()
        if (cancel) job.cancelled = true
        val result = job.result ?: return JSONObject().put("frame", job.frame)
        active = null
        if (cancel) {
            discard(result)
            return JSONObject().put("done", true)
        }
        return result.put("done", true)
    }

    @Synchronized
    fun close() {
        closed = true
        active?.let {
            it.cancelled = true
            it.result?.let(::discard)
        }
        active = null
    }

    private fun discard(result: JSONObject) {
        if (result.has("path")) discardPath(result.getString("path"))
    }

    companion object {
        const val UNPROTECTED_POLL_TIMEOUT_MS = 60_000L
        /** Allow backgrounded multi-minute exports while ExportForegroundService holds FGS + wake lock. */
        const val PROTECTED_POLL_TIMEOUT_MS = 30L * 60_000L
    }
}
