package app.tapswoop.android

import android.os.SystemClock
import android.util.Log
import org.json.JSONObject
import java.io.File
import java.util.UUID
import java.util.concurrent.ExecutorService
import kotlin.math.max

/** One job per WebView. Progress is polled without blocking the JS interface
 * thread. Cancellation waits for codec teardown before reporting completion. */
internal class SurfaceExportJob(
    private val worker: ExecutorService,
    private val isProtected: () -> Boolean = { ExportForegroundService.isActive() },
    private val clockMs: () -> Long = { SystemClock.elapsedRealtime() },
    private val discardPath: (String) -> Unit = { ExportStreams.discard(it) },
    /**
     * Marks the surface-export source of [ExportForegroundService]. The
     * default resolves the application context through [AppHost] (the job
     * itself holds no Context); JVM tests inject a recording fake instead.
     */
    private val setSurfaceActive: (Boolean) -> Unit = { value ->
        AppHost.applicationContext()?.let { ExportForegroundService.setSurfaceActive(it, value) }
    },
) {
    internal class Job(startedMs: Long) {
        val id = UUID.randomUUID().toString()
        @Volatile var frame = 0
        @Volatile var cancelled = false
        @Volatile var lastPoll = startedMs

        /**
         * Last frame-progress stamp (same clock as [lastPoll]). A job whose
         * frames keep advancing is alive even when nobody polls it — the
         * renderer may be backgrounded with its FGS start refused, yet the
         * encode is still making progress on the worker thread.
         */
        @Volatile var lastFrameProgressMs = startedMs
        var result: JSONObject? = null

        fun noteFrameProgress(frame: Int, nowMs: Long) {
            this.frame = frame
            lastFrameProgressMs = nowMs
        }

        fun stopped(nowMs: Long, protected: Boolean): Boolean {
            if (cancelled) return true
            val timeoutMs = if (protected) PROTECTED_POLL_TIMEOUT_MS else UNPROTECTED_POLL_TIMEOUT_MS
            // Idle means *no sign of life*: neither a status poll nor a new
            // encoded frame. Progress-aware, so an unprotected-but-advancing
            // export is never falsely killed at the 60 s poll bound.
            val lastActivityMs = max(lastPoll, lastFrameProgressMs)
            return nowMs - lastActivityMs > timeoutMs
        }
    }

    private var active: Job? = null
    private var closed = false

    @Synchronized
    fun start(video: File, planPath: String, audioPath: String? = null, webcamFile: File? = null): String {
        if (closed) return ""
        // Reap any completed-but-unconsumed job left behind after a poll timeout
        // so the slot cannot wedge future exports.
        active?.let { existing ->
            val stale = existing.result ?: return ""
            discard(stale)
            setSurfaceActive(false)
            active = null
        }
        val job = Job(clockMs())
        active = job
        setSurfaceActive(true)
        val isStopped = { job.stopped(clockMs(), isProtected()) }
        worker.execute {
            val result = try {
                val plan = ExportStreams.surfacePlan(planPath)
                val preparedAudio = audioPath?.takeIf { it.isNotEmpty() }
                    ?.let { ExportStreams.preparedSurfaceAudio(it) }
                check(!isStopped())
                ExportStreams.renderSurface(
                    video, plan, isStopped, preparedAudio, webcamFile = webcamFile,
                ) { frame ->
                    job.noteFrameProgress(frame, clockMs())
                }
            } catch (error: Throwable) {
                if (!job.cancelled) Log.w("SurfaceExport", "Falling back to WebCodecs", error)
                JSONObject().put("error", "Android surface export unavailable")
            }
            synchronized(this) {
                // Completion race: encoding may have finished cleanly (a
                // complete output file exists) just before the poll-timeout
                // flipped isStopped() true — e.g. the renderer was
                // backgrounded and stopped polling while the last frames
                // drained. A clean result is preserved in that case; only an
                // explicit cancel/close (or a non-clean result while stopped)
                // discards it.
                val preserved = preserveCompletedResult(
                    hasPath = result.has("path"),
                    hasError = result.has("error"),
                    cancelled = job.cancelled,
                    closed = closed,
                )
                if (closed || job.cancelled || (!preserved && isStopped())) {
                    discard(result)
                    job.result = JSONObject().put("error", "Export stopped")
                    // Release the slot once codec teardown finished so a caller
                    // that issued a single cancel call and moved on cannot wedge
                    // all future surface exports.
                    if (active === job && job.cancelled) active = null
                } else {
                    job.result = result
                }
                // The worker has finished encoding either way, so this job no
                // longer needs foreground protection. status(done), cancel
                // and reap clear again — setSurfaceActive(false) is idempotent
                // and only ever runs for the job still occupying the slot.
                setSurfaceActive(false)
            }
        }
        return job.id
    }

    @Synchronized
    fun status(id: String, cancel: Boolean): JSONObject {
        val job = active?.takeIf { it.id == id }
            ?: return JSONObject().put("done", true).put("error", "Unknown job")
        job.lastPoll = clockMs()
        if (cancel) {
            job.cancelled = true
            setSurfaceActive(false)
        }
        val result = job.result ?: return JSONObject().put("frame", job.frame)
        active = null
        setSurfaceActive(false)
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
        setSurfaceActive(false)
    }

    private fun discard(result: JSONObject) {
        if (result.has("path")) discardPath(result.getString("path"))
    }

    companion object {
        const val UNPROTECTED_POLL_TIMEOUT_MS = 60_000L
        /** Allow backgrounded multi-minute exports while ExportForegroundService holds FGS + wake lock. */
        const val PROTECTED_POLL_TIMEOUT_MS = 30L * 60_000L

        /**
         * Completion-race predicate: a result that encoded cleanly (an output
         * `path` and no `error` — the shape `ExportStreams.renderSurface`
         * returns on success) is preserved unless the job was explicitly
         * cancelled or the owner closed. A poll timeout alone never discards
         * a finished file. Booleans instead of the [JSONObject] itself so the
         * predicate is unit-testable (android.jar's org.json is a stub under
         * JVM tests).
         */
        internal fun preserveCompletedResult(
            hasPath: Boolean,
            hasError: Boolean,
            cancelled: Boolean,
            closed: Boolean,
        ): Boolean =
            !cancelled && !closed && !hasError && hasPath
    }
}
