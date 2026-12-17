package com.dijji.sdk.internal

import kotlinx.coroutines.CoroutineExceptionHandler

/**
 * The one coroutine exception handler every SDK scope installs.
 *
 * An analytics SDK must never be able to take the host app down. A
 * [kotlinx.coroutines.SupervisorJob] does not give you that on its own — it
 * stops a failing child from cancelling its siblings, but an uncaught
 * throwable still propagates to the thread's default uncaught-exception
 * handler, which on Android means the process dies.
 *
 * This matters most for [Error] subclasses, because they are not caught by the
 * `catch (e: Exception)` blocks scattered through the SDK:
 *
 *   • NoSuchMethodError — a framework call newer than the host app's minSdk
 *     that slipped past an API guard (see Context.networkType)
 *   • OutOfMemoryError  — a large image or payload on a low-memory device
 *
 * Swallow, log, carry on. Dropping a batch of analytics is always preferable
 * to crashing someone's app.
 */
internal object DijjiSafeScope {

    val handler: CoroutineExceptionHandler = CoroutineExceptionHandler { _, t ->
        // Log.w itself must not throw here — this is the last line of defence.
        runCatching { Log.w("Background task failed: ${t::class.java.simpleName}: ${t.message}") }
    }
}
