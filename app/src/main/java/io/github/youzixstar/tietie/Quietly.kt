package io.github.youzixstar.tietie

/**
 * Best-effort cleanup helper: runs [block] and ignores any thrown exception.
 *
 * Prefer this over discarding `runCatching`'s `Result` in teardown paths — it
 * returns `Unit` explicitly and states the intent without compiler warnings.
 */
internal inline fun quietly(block: () -> Unit) {
    try {
        block()
    } catch (_: Throwable) {
        // Intentionally swallowed in best-effort cleanup, same as discarding runCatching.
    }
}
