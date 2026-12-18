package com.dijji.sdk.internal

import android.content.Context as AndroidContext
import android.os.Handler
import android.os.Looper
import com.dijji.sdk.Dijji
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Polls /t/inbox when the app is foregrounded and dispatches in-app messages
 * to the dijji-messages module via reflection (so dijji-core has no hard
 * dependency on dijji-messages — host apps that don't use in-app messages
 * don't pull in Material Components).
 *
 * Reflection is one-time per init (MessageHost class is resolved once, cached).
 */
internal class InAppHandler(
    private val appCtx: AndroidContext,
    private val api: Api,
    private val ids: Ids,
) {
    // An analytics SDK must never be able to take the host app down.
    // SupervisorJob alone does not do that: with no handler installed, an
    // uncaught throwable from a child coroutine reaches the thread's default
    // uncaught-exception handler and crashes the process. That matters most
    // for Error subclasses (NoSuchMethodError on an API-guard miss, OOM),
    // which `catch (e: Exception)` would not stop either.
    private val coroutineScope = CoroutineScope(
        SupervisorJob() + Dispatchers.IO + DijjiSafeScope.handler
    )
    private val mainHandler = Handler(Looper.getMainLooper())
    private var pollJob: Job? = null

    // Reflection cache — resolved once on first delivered message
    private var messageHostShow: java.lang.reflect.Method? = null
    private var messageHostResolved = false

    fun start(pollSeconds: Int = 30) {
        if (pollJob?.isActive == true) return
        pollJob = coroutineScope.launch {
            while (true) {
                // Per-iteration catch, NOT around the loop. A throw from one
                // poll (flaky network, malformed payload) must not end the
                // loop — if it did, in-app messages would stop for the rest
                // of the app's lifetime with no symptom other than silence.
                // CancellationException is rethrown so stop() still works.
                try {
                    pollOnce()
                } catch (c: kotlinx.coroutines.CancellationException) {
                    throw c
                } catch (t: Throwable) {
                    Log.w("Inbox poll failed, retrying next tick: ${t.message}")
                }
                delay(pollSeconds * 1000L)
            }
        }
    }

    fun stop() {
        pollJob?.cancel()
        pollJob = null
    }

    /**
     * Messages fetched but not yet rendered, because there was no foreground
     * activity at the moment they arrived.
     *
     * Reading the inbox is DESTRUCTIVE — the server stamps delivered_at on
     * every row it returns and will never send them again. So a message that
     * arrives while no activity is resumed (the poll landing during app
     * launch, a configuration change, or the instant before the app
     * backgrounds) used to be silently thrown away: burned server-side,
     * never seen by the user.
     *
     * Observed in production on 2026-12-17: one device was sent two messages,
     * both marked delivered, neither rendered — the second was consumed at
     * the exact second of an app launch.
     *
     * Holding them here and retrying on the next poll costs nothing and makes
     * delivery survive the gap. Bounded so a permanently activity-less
     * process can't grow it without limit.
     */
    private val pending = java.util.ArrayDeque<Triple<String, String, Map<String, Any?>>>()
    private val pendingMax = 10

    private suspend fun pollOnce() {
        // Anything stranded by a previous poll goes first, oldest first.
        while (true) {
            val held = synchronized(pending) { pending.pollFirst() } ?: break
            dispatchToMessageHost(held.first, held.second, held.third)
        }

        val messages = api.getInbox()
        if (messages.isEmpty()) return
        Log.d("Inbox: ${messages.size} message(s) pending")
        messages.forEach { m ->
            // Server (/t/app/inbox) returns { id, kind, config, trigger_id, created_at }
            val kind      = m["kind"]?.toString() ?: return@forEach
            val messageId = m["id"]?.toString() ?: ""
            @Suppress("UNCHECKED_CAST")
            val cfg = (m["config"] as? Map<String, Any?>) ?: emptyMap()
            dispatchToMessageHost(messageId, kind, cfg)
        }
    }

    /** Re-queue a message that had nowhere to render. Oldest dropped at the cap. */
    private fun holdForNextPoll(messageId: String, actionType: String, cfg: Map<String, Any?>) {
        synchronized(pending) {
            if (pending.size >= pendingMax) pending.pollFirst()
            pending.addLast(Triple(messageId, actionType, cfg))
        }
        Log.d("No foreground activity — message $messageId held for next poll")
    }

    /**
     * Reflection-call into com.dijji.messages.MessageHost.show(). Soft-fail if
     * the dependency isn't present — app didn't install dijji-messages, we
     * just log and move on. For 'push' actions the server handles FCM
     * delivery separately, so no UI render needed here.
     */
    private fun dispatchToMessageHost(
        messageId: String,
        actionType: String,
        cfg: Map<String, Any?>,
    ) {
        if (!actionType.startsWith("in_app_")) {
            Log.d("Skip dispatch: action=$actionType is server-side")
            return
        }

        if (!messageHostResolved) {
            messageHostResolved = true
            messageHostShow = try {
                val cls = Class.forName("com.dijji.messages.MessageHost")
                val instance = cls.getField("INSTANCE").get(null) // Kotlin object singleton
                // parameterTypes.size, NOT parameterCount: Method.getParameterCount()
                // is API 26, and these modules ship to apps on minSdk 21. On
                // Android 5-7 that call throws NoSuchMethodError, the resolve
                // is cached as failed, and in-app messages are dead for the
                // whole process lifetime. parameterTypes has existed since API 1.
                cls.methods.firstOrNull { it.name == "show" && it.parameterTypes.size == 4 }
                    ?.also { /* instance method — will invoke on INSTANCE */ }
                    ?: run {
                        Log.w("dijji-messages found but MessageHost.show(4-arg) not visible")
                        null
                    }
            } catch (_: ClassNotFoundException) {
                Log.d("dijji-messages not installed — in-app message skipped ($actionType)")
                null
            } catch (e: Exception) {
                Log.w("dijji-messages resolve failed: ${e.message}")
                null
            }
        }

        val show = messageHostShow ?: return
        mainHandler.post {
            val activity = Dijji.currentActivity()
            if (activity == null) {
                // Do NOT drop it — the server has already marked it delivered.
                holdForNextPoll(messageId, actionType, cfg)
                return@post
            }
            if (activity.isFinishing || activity.isDestroyed) {
                // Mid-transition (launch, rotation, logout). Same deal.
                holdForNextPoll(messageId, actionType, cfg)
                return@post
            }
            try {
                val hostInstance = Class.forName("com.dijji.messages.MessageHost")
                    .getField("INSTANCE").get(null)
                show.invoke(hostInstance, activity, messageId, actionType, cfg)
            } catch (e: Exception) {
                // A render failure is not recoverable by retrying against the
                // same activity, so this one is logged and let go.
                //
                // Unwrap first. show() is invoked reflectively, so anything it
                // throws arrives as InvocationTargetException, whose own
                // message is ALWAYS null -- the real failure is in .cause.
                // Logging e.message alone printed a bare "threw: null" and
                // cost hours of guessing on 2026-12-18, when the real cause
                // was MaterialButton refusing a non-Material host theme.
                val cause = (e as? java.lang.reflect.InvocationTargetException)?.targetException ?: e
                Log.w("MessageHost.show threw: ${cause.javaClass.name}: ${cause.message}")
                cause.stackTrace.take(4).forEach { Log.w("    at $it") }
            }
        }
    }
}
