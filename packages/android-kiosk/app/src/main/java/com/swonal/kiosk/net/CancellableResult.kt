package com.swonal.kiosk.net

import kotlinx.coroutines.CancellationException

/**
 * Like [runCatching], but a cancelled coroutine stays cancelled: [CancellationException] is rethrown instead
 * of being treated as a failed lookup or save (which would make the caller carry on with fallback settings).
 * Inline, so the block may call suspend functions.
 */
inline fun <T> runCatchingCancellable(block: () -> T): Result<T> =
    try {
        Result.success(block())
    } catch (e: CancellationException) {
        throw e
    } catch (e: Throwable) {
        Result.failure(e)
    }
