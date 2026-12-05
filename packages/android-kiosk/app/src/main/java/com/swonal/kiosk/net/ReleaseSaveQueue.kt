package com.swonal.kiosk.net

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch

/**
 * The saves of remembered lifts, run one at a time in the order they were enqueued.
 *
 * [enqueue] never suspends and takes no lock (an unlimited channel's trySend), so the repository calls it under
 * its telemetry lock, in the same block that decides the lift: the queue order is then the order releases and
 * logs happened in, and a Complete Set's re-save with the logged reps lands after its release's own save. One
 * coroutine on [scope] drains it. A failed save is logged and the next one still runs.
 *
 * Pure (besides the coroutine it starts) so it can be unit-tested without Android.
 */
class ReleaseSaveQueue<T : Any>(
    scope: CoroutineScope,
    private val save: suspend (T) -> Unit
) {
    private sealed interface Entry<out T> {
        class Save<T>(val item: T) : Entry<T>
        /** Completed once every entry before it has run: what [awaitAll] waits for. */
        class Barrier(val reached: CompletableDeferred<Unit>) : Entry<Nothing>
    }

    private val entries = Channel<Entry<T>>(Channel.UNLIMITED)

    init {
        scope.launch {
            for (entry in entries) {
                when (entry) {
                    is Entry.Barrier -> entry.reached.complete(Unit)
                    is Entry.Save -> try {
                        save(entry.item)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Throwable) {
                        // Fail-soft: a failure only loses this save, never the ones after it
                        runCatching { android.util.Log.w("ReleaseSaveQueue", "Saving a remembered lift failed", e) }
                    }
                }
            }
        }
    }

    /** Queues [item] after everything enqueued so far. Never suspends; false only once the queue is closed. */
    fun enqueue(item: T): Boolean = entries.trySend(Entry.Save(item)).isSuccess

    /** Waits until every save enqueued before this call has run (saved, refused or failed). */
    suspend fun awaitAll() {
        val reached = CompletableDeferred<Unit>()
        if (entries.trySend(Entry.Barrier(reached)).isSuccess) reached.await()
    }
}
