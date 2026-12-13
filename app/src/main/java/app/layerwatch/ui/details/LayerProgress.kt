package app.layerwatch.ui.details

import app.layerwatch.protocol.JobState

/**
 * The layer the printer is on: 0 while it warms up, before the first layer; null when nothing
 * is printing (no status, as for a past print, or a print that has ended).
 */
internal fun printingLayer(jobState: JobState?, layer: Int?): Int? =
    if (jobState?.isActive == true) layer ?: 0 else null

/**
 * Where [layer] stands in the print running now, for the scrubber's caption. Null when nothing
 * is printing: an ended print may have stopped part-way, so its layers can't all be "printed".
 */
internal fun layerProgress(layer: Int, printingLayer: Int?): String? = when {
    printingLayer == null -> null
    printingLayer == 0 -> if (layer == 1) "up next" else "to print"
    layer == printingLayer -> "now printing"
    layer < printingLayer -> "printed"
    else -> "to print"
}
