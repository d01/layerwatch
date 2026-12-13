package app.layerwatch.protocol

import java.io.Closeable
import java.io.IOException

/**
 * Runs [block] on this resource and returns its result, leaving the resource open; if
 * [block] throws, closes the resource and rethrows. A failure to close is attached to the
 * original exception as suppressed, as `use {}` does, so it neither replaces it nor is lost.
 */
internal inline fun <C : Closeable, R> C.closeOnFailure(block: (C) -> R): R {
    try {
        return block(this)
    } catch (e: Throwable) {
        try {
            close()
        } catch (closeFailure: IOException) {
            e.addSuppressed(closeFailure)
        }
        throw e
    }
}
