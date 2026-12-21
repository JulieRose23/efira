package com.efira.app.modem

import com.efira.app.core.CellTech
import com.efira.app.core.NodeKey
import java.io.File
import java.io.IOException
import java.util.Locale

/**
 * Where the phone was on the cells of the eNBs and gNBs that no file has ([Sight]), kept in [dir], a small file for each:
 * every pass by a site adds to what its place is worked out from ([SitePlacer]). For one thread at a time.
 */
internal class SiteFinder(private val dir: File) {
    /** The last sites, for the phone goes back and forth between a few. */
    private val recent = object : LinkedHashMap<NodeKey, List<Sight>>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: Map.Entry<NodeKey, List<Sight>>) = size > 12
    }

    /** Adds [more]; the site's place by all there is now, or null where the phone has been at each of them before. */
    fun add(node: NodeKey, more: List<Sight>): WorkedOutPlace? {
        val before = sights(node)
        val after = more.fold(before, SitePlacer::add)
        recent[node] = after
        // Sights joined to one at the same spot hardly change it.
        if (after.size == before.size && after.indices.all { after[it].cell == before[it].cell && after[it].distanceM.rounded() == before[it].distanceM.rounded() }) return null
        write(node, after)
        return SitePlacer.place(after)
    }

    /** By what is kept; null if nothing is. */
    fun place(node: NodeKey): WorkedOutPlace? = SitePlacer.place(sights(node))

    fun forget(node: NodeKey) {
        recent -= node
        file(node).delete()
    }

    /** Forgets all but [nodes]. */
    fun keep(nodes: Set<NodeKey>) {
        recent.keys.retainAll(nodes)
        val names = nodes.mapTo(HashSet()) { file(it).name }
        dir.listFiles()?.forEach { if (it.name !in names) it.delete() }
    }

    private fun sights(node: NodeKey): List<Sight> = recent.getOrPut(node) {
        runCatching { file(node).takeIf { it.isFile }?.useLines { lines -> lines.mapNotNull(::read).toList() } }.getOrNull().orEmpty()
    }

    private fun write(node: NodeKey, sights: List<Sight>) {
        runCatching {
            dir.mkdirs()
            val next = File(dir, NEXT)
            next.writeText(sights.joinToString("") { "${it.cell};%.6f;%.6f;%s;%s;%d\n".format(Locale.ROOT, it.lat, it.lon, it.rsrp?.let { level -> "%.1f".format(Locale.ROOT, level) }.orEmpty(), it.distanceM.rounded()?.toString().orEmpty(), it.count) })
            if (!next.renameTo(file(node))) throw IOException("not renamed")
        }
    }

    private fun read(line: String): Sight? {
        val parts = line.split(';')
        if (parts.size < 6) return null
        return Sight(parts[0].toLongOrNull() ?: return null, parts[1].toDoubleOrNull() ?: return null, parts[2].toDoubleOrNull() ?: return null, parts[3].toDoubleOrNull(), parts[4].toDoubleOrNull(), parts[5].toIntOrNull() ?: 1)
    }

    private fun Double?.rounded(): Long? = this?.let(Math::round)

    private fun file(node: NodeKey) = File(dir, "${node.network}-${if (node.tech == CellTech.NR) "gnb${node.gnbBits}" else "enb"}-${node.node}" + if (node.part > 0) "-${node.part}" else "")

    private companion object {
        const val NEXT = "next"
    }
}
