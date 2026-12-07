package to.trel.internal

import android.os.Debug
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import to.trel.Trel
import to.trel.TrelEvent
import java.util.concurrent.atomic.AtomicLong

/**
 * Main-thread watchdog for API < 30 (and as a fast path everywhere): posts a tick to the main
 * looper and checks every second whether it ran; if it has not run within [timeoutMs] while the
 * app is in the foreground, the main thread is stalled and an `ANR` event (mechanism `anr`) is
 * reported once with the main thread's stack. The next report waits for the main thread to
 * recover so one stall produces one event. Time the process spends backgrounded or suspended
 * never counts: the wait restarts when the app is backgrounded or the watchdog oversleeps.
 */
internal class AnrWatchdog(private val trel: Trel, private val timeoutMs: Long) : Thread("trel-anr-watchdog") {
    private val main = Handler(Looper.getMainLooper())

    /** Generation of the last tick the main thread ran; compared with the one awaited. */
    private val serviced = AtomicLong(0)
    private var generation = 0L
    private var awaiting = false
    private var postedAt = 0L

    @Volatile
    private var reported = false

    init {
        isDaemon = true
    }

    private fun postTick() {
        val g = ++generation
        postedAt = SystemClock.uptimeMillis()
        awaiting = true
        main.post { serviced.set(g) }
    }

    private fun reset() {
        awaiting = false
        reported = false
    }

    override fun run() {
        while (!isInterrupted) {
            try {
                if (!awaiting) postTick()
                val sleptFrom = SystemClock.uptimeMillis()
                sleep(INTERVAL_MS)
                val now = SystemClock.uptimeMillis()
                if (Debug.isDebuggerConnected() || Debug.waitingForDebugger()) {
                    reset()
                    continue
                }
                // A backgrounded app is often frozen (cached-app freezer): uptime keeps running
                // while neither thread does, and on thaw the watchdog can wake before the main
                // thread has run the tick. Only a foreground main thread can be "not responding".
                if (!trel.lifecycle.isForeground) {
                    reset()
                    continue
                }
                // The watchdog itself overslept, so this process was suspended rather than the main
                // thread stalled. Start over with a fresh tick; a real hang misses that one too.
                if (now - sleptFrom > INTERVAL_MS + OVERSLEEP_SLACK_MS) {
                    reset()
                    continue
                }
                if (serviced.get() == generation) {
                    reset()
                    continue
                }
                val stalled = now - postedAt
                if (stalled >= timeoutMs && !reported) {
                    reported = true
                    report(stalled)
                }
            } catch (_: InterruptedException) {
                return
            } catch (t: Throwable) {
                Trel.debug("anr watchdog error: $t")
            }
        }
    }

    private fun report(stalledMs: Long) {
        val mainThread = Looper.getMainLooper().thread
        val message = "Application Not Responding for at least ${stalledMs / 1000}s"
        val attrs = trel.baseAttributes(null)
        attrs[Attr.THREAD_NAME] = mainThread.name
        attrs[Attr.THREADS] = allThreadsJson(mainThread)
        val shot = if (trel.options.screenshotOnError) trel.captureScreenshot(trel.options.maskAllText) else null
        if (shot != null) attrs[Attr.SCREENSHOT_ID] = shot
        val event = TrelEvent(
            type = "ANR",
            message = message,
            stacktrace = StackTraces.ofThread(mainThread, "ANR: $message"),
            mechanism = "anr",
            attributes = attrs,
        )
        // The process usually survives a watchdog ANR (or is killed by the system shortly after),
        // so write synchronously and mark the session so a subsequent kill counts as crashed.
        trel.enqueueEvent(event, fatal = true, sync = true)
        trel.session.markCrashed()
        trel.transport.scheduleSoon(0)
    }

    private fun allThreadsJson(mainThread: Thread): String {
        val arr = org.json.JSONArray()
        for ((thread, frames) in Thread.getAllStackTraces()) {
            if (arr.length() >= 32) break
            val stack = buildString {
                append('"').append(thread.name).append("\"\n")
                for (frame in frames.take(40)) append("\tat ").append(frame).append('\n')
            }
            arr.put(
                org.json.JSONObject()
                    .put("name", thread.name)
                    .put("crashed", thread == mainThread)
                    .put("stack", stack),
            )
        }
        return arr.toString().take(48 * 1024)
    }

    private companion object {
        const val INTERVAL_MS = 1_000L
        const val OVERSLEEP_SLACK_MS = 2_000L
    }
}
