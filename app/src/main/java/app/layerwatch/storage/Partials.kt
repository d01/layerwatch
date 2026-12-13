package app.layerwatch.storage

import android.util.Log
import java.io.File

/** Downloads are written to `<name>.part` and moved into place once complete. */
object Partials {
    private const val TAG = "layerwatch.storage"

    /**
     * Deletes the `.part` files in [dir] last written more than [maxAgeMs] before [nowMs]:
     * downloads abandoned when the app was killed mid-way. A running download keeps its file's
     * modification time fresh, so the limit only needs to be longer than a stall.
     *
     * @return how many were deleted.
     */
    fun deleteStale(dir: File, maxAgeMs: Long, nowMs: Long = System.currentTimeMillis()): Int =
        dir.listFiles { f -> f.isFile && f.name.endsWith(".part") && nowMs - f.lastModified() > maxAgeMs }
            .orEmpty()
            .count { f ->
                f.delete().also { deleted ->
                    if (!deleted) Log.w(TAG, "couldn't delete abandoned partial ${f.name}")
                }
            }
}
