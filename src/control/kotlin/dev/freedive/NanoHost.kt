package dev.freedive

import android.app.Activity
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.WindowManager
import java.lang.ref.WeakReference
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

// AICore runs Gemini Nano only for the top foreground app. This invisible page puts Freedive on top
// for one request. It takes no touches and no focus, so the app below keeps its keyboard.
class NanoHost : Activity() {
    private var visit: Visit? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(
            WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            overrideActivityTransition(OVERRIDE_TRANSITION_OPEN, 0, 0)
            overrideActivityTransition(OVERRIDE_TRANSITION_CLOSE, 0, 0)
        }
        val token = intent.getLongExtra(EXTRA_TOKEN, -1L)
        val current = synchronized(lock) { waiting?.takeIf { it.token == token && !it.closed } }
        if (current == null) {
            close()
            return
        }
        visit = current
        current.host = WeakReference(this)
    }

    override fun onTopResumedActivityChanged(isTopResumedActivity: Boolean) {
        super.onTopResumedActivityChanged(isTopResumedActivity)
        if (isTopResumedActivity) visit?.top?.countDown()
    }

    override fun onDestroy() {
        visit?.top?.countDown()
        visit = null
        super.onDestroy()
    }

    internal fun close() {
        if (isFinishing) return
        finish()
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            @Suppress("DEPRECATION")
            overridePendingTransition(0, 0)
        }
    }

    private class Visit(val token: Long) {
        val top = CountDownLatch(1)
        @Volatile var host: WeakReference<NanoHost>? = null
        @Volatile var closed = false
    }

    companion object {
        private const val EXTRA_TOKEN = "dev.freedive.NANO_TOKEN"
        private const val TOP_WAIT_MS = 1500L
        private const val SETTLE_MS = 120L
        private val lock = Any()
        private var waiting: Visit? = null
        private val tokens = AtomicLong()
        private val main by lazy { Handler(Looper.getMainLooper()) }

        // Call from a worker thread. Without the service, on the main thread or while another
        // request holds the page, the block runs directly.
        internal fun <T> foreground(block: () -> T): T {
            val service = ControlService.connected
            if (service == null || Looper.myLooper() == Looper.getMainLooper()) return block()
            val visit = Visit(tokens.incrementAndGet())
            val claimed = synchronized(lock) {
                if (waiting != null) false else {
                    waiting = visit
                    true
                }
            }
            if (!claimed) return block()
            try {
                val started = try {
                    service.startActivity(
                        Intent(service, NanoHost::class.java)
                            .putExtra(EXTRA_TOKEN, visit.token)
                            .addFlags(
                                Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION or
                                    Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS
                            )
                    )
                    true
                } catch (_: Exception) {
                    false
                }
                if (started) {
                    try {
                        if (visit.top.await(TOP_WAIT_MS, TimeUnit.MILLISECONDS)) Thread.sleep(SETTLE_MS)
                    } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                    }
                }
                return block()
            } finally {
                synchronized(lock) {
                    visit.closed = true
                    if (waiting === visit) waiting = null
                }
                main.post { visit.host?.get()?.close() }
            }
        }
    }
}
