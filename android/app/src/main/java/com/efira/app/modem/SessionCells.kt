package com.efira.app.modem

import com.efira.app.modem.log.ModemSession

/**
 * What a whole [ModemSession] says of the cells the phone was on, as the live collecting would take it bit by bit: [met],
 * those that became certain, each as it was last, and [seen], where the phone was on them.
 */
class SessionCells private constructor(val met: List<Met>, val seen: List<SightCollector.Seen>) {
    /** [cell] was certain at [at]. */
    class Met(val cell: RadioCell, val at: Long)

    companion object {
        /** Between two reports of the progress. */
        private const val STEPS = 500

        /** [progress] gets the share done, 0–1, and may throw to stop. [stepM] as in [SightCollector.upTo]. */
        fun of(session: ModemSession, stepM: Double, progress: (Float) -> Unit = {}): SessionCells {
            val cells = CellCollector(session, session.firstAt)
            val sights = SightCollector(session, cells)
            val met = LinkedHashMap<Triple<Int?, Rat, Long?>, Met>()
            val seen = LinkedHashMap<Triple<Int?, Rat, Long?>, SightCollector.Seen>()
            fun key(cell: RadioCell) = Triple(FileCellIndex.networkOf(cell.mcc, cell.mnc), cell.rat, cell.cellId)
            val tracks = List(CellCollector.SLOTS) { session.samplesUpTo(it) }
            val all = tracks.sumOf { it.size }
            val at = IntArray(tracks.size)
            var done = 0
            while (true) {
                // Both SIMs' readings in the order they came; those of one round have one time.
                val next = tracks.indices.filter { at[it] < tracks[it].size }.minOfOrNull { tracks[it][at[it]].at } ?: break
                for (slot in tracks.indices) while (at[slot] < tracks[slot].size && tracks[slot][at[slot]].at <= next) {
                    at[slot]++
                    if (++done % STEPS == 0) progress(done.toFloat() / all)
                }
                for (cell in cells.upTo(next)) met[key(cell)] = Met(cell, next)
                for (each in sights.upTo(next, stepM)) seen[key(each.cell)] = each.after(seen[key(each.cell)])
            }
            return SessionCells(met.values.toList(), seen.values.toList())
        }

        private fun SightCollector.Seen.after(before: SightCollector.Seen?) = SightCollector.Seen(cell, sights.fold(before?.sights.orEmpty(), SitePlacer::add))
    }
}
