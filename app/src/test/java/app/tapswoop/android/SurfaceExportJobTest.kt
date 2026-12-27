package app.tapswoop.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.concurrent.AbstractExecutorService
import java.util.concurrent.TimeUnit

/**
 * JVM coverage for [SurfaceExportJob]'s stop rules.
 *
 * android.jar's org.json is a stub that throws under JVM tests (see
 * TapSwoopServerTest), so JSONObject-level paths — a worker result settling,
 * `status(done)` delivering it, and the completed-but-unconsumed slot reap
 * in `start()` — cannot be driven here. Those paths share the boolean
 * predicate and slot bookkeeping exercised below: the completion race is
 * asserted through [SurfaceExportJob.preserveCompletedResult]'s boolean
 * form, and slot freeing through `close()` (which clears the slot without
 * constructing a JSONObject).
 */
class SurfaceExportJobTest {

    /** Executor that captures work instead of running it, so `start()` bookkeeping is observable. */
    private class CapturingExecutor : AbstractExecutorService() {
        val tasks = mutableListOf<Runnable>()

        override fun execute(command: Runnable) {
            tasks.add(command)
        }

        override fun shutdown() = Unit

        override fun shutdownNow(): MutableList<Runnable> = mutableListOf()

        override fun isShutdown(): Boolean = false

        override fun isTerminated(): Boolean = false

        override fun awaitTermination(timeout: Long, unit: TimeUnit): Boolean = true
    }

    private fun jobAt(startedMs: Long = 0L) = SurfaceExportJob.Job(startedMs)

    // ------------------------------------------------------------------ //
    // stopped(): progress-aware idle bounds
    // ------------------------------------------------------------------ //

    @Test
    fun unprotectedExportWithAdvancingFramesIsNotStopped() {
        val job = jobAt()
        // No status poll since t=0 (renderer backgrounded, FGS refused), but
        // frames kept landing: idle time counts from the last frame, not
        // from the last poll, so the 60 s bound does not fire.
        job.noteFrameProgress(frame = 120, nowMs = 50_000L)
        assertFalse(job.stopped(nowMs = 70_000L, protected = false))
        assertFalse(job.stopped(nowMs = 109_000L, protected = false))
        // Once frames freeze too, the 60 s unprotected bound applies again.
        assertTrue(job.stopped(nowMs = 50_000L + 61_000L, protected = false))
    }

    @Test
    fun unprotectedExportWithFrozenFramesIsStoppedAfter60Seconds() {
        val job = jobAt()
        assertFalse(job.stopped(nowMs = 59_000L, protected = false))
        assertTrue(job.stopped(nowMs = 61_000L, protected = false))
    }

    @Test
    fun protectedExportWithFrozenFramesIsNotStoppedBefore30Minutes() {
        val job = jobAt()
        assertFalse(job.stopped(nowMs = 29L * 60_000L, protected = true))
        assertTrue(job.stopped(nowMs = 31L * 60_000L, protected = true))
    }

    @Test
    fun protectedExportWithAdvancingFramesIsNotStopped() {
        val job = jobAt()
        job.noteFrameProgress(frame = 900, nowMs = 25L * 60_000L)
        assertFalse(job.stopped(nowMs = 26L * 60_000L, protected = true))
    }

    @Test
    fun cancelledJobIsAlwaysStopped() {
        val job = jobAt()
        job.noteFrameProgress(frame = 10, nowMs = 1_000L)
        job.cancelled = true
        // Neither fresh polls, fresh frames, nor FGS protection resurrect it.
        assertTrue(job.stopped(nowMs = 1_000L, protected = true))
        assertTrue(job.stopped(nowMs = 1_000L, protected = false))
    }

    @Test
    fun freshPollAloneKeepsUnprotectedJobAlive() {
        val job = jobAt()
        // The pre-existing behavior: regular polling counts as activity even
        // with no frame progress.
        job.lastPoll = 55_000L
        assertFalse(job.stopped(nowMs = 70_000L, protected = false))
    }

    // ------------------------------------------------------------------ //
    // Completion race
    // ------------------------------------------------------------------ //

    @Test
    fun cleanlyCompletedResultIsPreservedDespitePollTimeout() {
        // Encoding finished (path present, no error) just before the poll
        // timeout flipped isStopped() true: the predicate ignores poll state
        // entirely, so the completed file is kept.
        assertTrue(
            SurfaceExportJob.preserveCompletedResult(
                hasPath = true,
                hasError = false,
                cancelled = false,
                closed = false,
            ),
        )
    }

    @Test
    fun completedResultIsNotPreservedWhenCancelledOrClosed() {
        assertFalse(
            SurfaceExportJob.preserveCompletedResult(
                hasPath = true,
                hasError = false,
                cancelled = true,
                closed = false,
            ),
        )
        assertFalse(
            SurfaceExportJob.preserveCompletedResult(
                hasPath = true,
                hasError = false,
                cancelled = false,
                closed = true,
            ),
        )
    }

    @Test
    fun failedResultIsNotPreserved() {
        // An encode failure (error, no path) remains discardable when stopped.
        assertFalse(
            SurfaceExportJob.preserveCompletedResult(
                hasPath = false,
                hasError = true,
                cancelled = false,
                closed = false,
            ),
        )
        assertFalse(
            SurfaceExportJob.preserveCompletedResult(
                hasPath = false,
                hasError = false,
                cancelled = false,
                closed = false,
            ),
        )
    }

    // ------------------------------------------------------------------ //
    // Slot lifecycle through start()/close() (no JSONObject required)
    // ------------------------------------------------------------------ //

    @Test
    fun startMarksSurfaceActiveAndRunningJobBlocksNewStart() {
        val executor = CapturingExecutor()
        val surfaceCalls = mutableListOf<Boolean>()
        val job = SurfaceExportJob(
            worker = executor,
            isProtected = { false },
            clockMs = { 0L },
            discardPath = { },
            setSurfaceActive = { surfaceCalls.add(it) },
        )

        val firstId = job.start(File("video.mp4"), "plan.plan")
        assertTrue(firstId.isNotEmpty())
        assertEquals(listOf(true), surfaceCalls)

        // A still-running job occupies the slot: a second start is refused
        // and must not disturb the surface-protection source.
        assertEquals("", job.start(File("video.mp4"), "plan.plan"))
        assertEquals(listOf(true), surfaceCalls)
        assertEquals(1, executor.tasks.size)
    }

    @Test
    fun closeCancelsJobClearsSurfaceActiveAndStaysClosed() {
        val executor = CapturingExecutor()
        val surfaceCalls = mutableListOf<Boolean>()
        val job = SurfaceExportJob(
            worker = executor,
            isProtected = { true },
            clockMs = { 0L },
            discardPath = { },
            setSurfaceActive = { surfaceCalls.add(it) },
        )

        val firstId = job.start(File("video.mp4"), "plan.plan")
        assertTrue(firstId.isNotEmpty())

        // close() cancels the running job, frees the slot and drops the
        // surface source — the same slot-clearing the completed-result reap
        // in start() performs (that path needs a JSONObject result, which
        // the android.jar stub cannot construct under JVM tests).
        job.close()
        assertEquals(listOf(true, false), surfaceCalls)

        // A closed owner stays closed.
        assertEquals("", job.start(File("video.mp4"), "plan.plan"))
    }
}
