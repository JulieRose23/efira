package com.efira.app.ui.modem

import android.content.ClipData
import android.content.Context
import android.content.Intent
import androidx.core.content.FileProvider
import com.efira.app.R
import com.efira.app.core.CellIdFormat
import com.efira.app.map.ModemTrack
import com.efira.app.map.ServedCell
import com.efira.app.modem.LatLon
import com.efira.app.modem.Rat
import com.efira.app.modem.ResolvedCell
import com.efira.app.modem.Sample
import com.efira.app.modem.log.Timed
import java.io.File
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

/**
 * A SIM's track as CSV, a row per reading: when, where (the fix the map puts the reading at; empty without one), the
 * speed, the serving cell and its station, then the levels and rates. The web viewer's track CSV has the same columns.
 */
internal object TrackCsv {
    val COLUMNS = listOf(
        "time_utc", "time_local", "sim", "lat", "lon", "speed_kmh", "rat", "mcc", "mnc", "tac", "station", "site_lat", "site_lon",
        "cell_id", "enb_gnb_cell", "pci", "arfcn", "band",
        "rsrp_dbm", "rsrq_db", "sinr_db", "rssi_dbm", "nr_rsrp_dbm", "nr_rsrq_db", "nr_sinr_db", "dl_mbps", "ul_mbps", "tx_dbm",
    )

    /** UTF-8 byte order mark: without it spreadsheets read the file in the system's code page and garble non-Latin site names. */
    const val BOM = '﻿'

    private val UTC = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'").withZone(ZoneOffset.UTC)
    private val POWERS = longArrayOf(1, 10, 100, 1_000, 10_000, 100_000, 1_000_000, 10_000_000)

    /**
     * Writes [samples] of SIM [slot] with [places] (both in time order). [cells] resolves each cell as it was when it
     * first served; the station is the panel's (servedStations). `cell_id` is the whole ECI, NCI or CID in decimal;
     * `enb_gnb_cell` splits it as the customization writes it (base, gNB ID length).
     */
    fun write(
        out: Appendable, slot: Int, places: List<Timed<LatLon>>, samples: List<Sample>, cells: Map<Long, ResolvedCell>,
        nci: NciShow, ids: IdFormats, zone: ZoneId,
    ) {
        val local = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS").withZone(zone)
        val served = samples.mapNotNull { it.cellId }.distinct().mapIndexed { index, id -> ServedCell(id, index, 0L, 0L, 0L, 0) }
        val stations = HashMap<Long, ServedStation>()
        for (station in servedStations(served, cells, nci, ids)) for (cell in station.cells) stations[cell.id] = station
        out.append(BOM).append(COLUMNS.joinToString(",")).append('\n')
        val row = StringBuilder(256)
        for (sample in samples) {
            row.setLength(0)
            val id = sample.cellId
            val radio = id?.let { cells[it]?.cell }
            val station = id?.let { stations[it] }
            val rat = sample.rat ?: radio?.rat
            val place = placeAt(places, sample.at)
            val instant = Instant.ofEpochMilli(sample.at)
            row.append(UTC.format(instant)).append(',')
            row.append(local.format(instant)).append(',')
            row.append(slot + 1).append(',')
            row.number(place?.lat, 6).append(',')
            row.number(place?.lon, 6).append(',')
            row.number(place?.let { ModemTrack.speedAt(places, sample.at) }?.times(3.6), 1).append(',')
            row.append(rat?.label.orEmpty()).append(',')
            row.text(radio?.mcc).append(',')
            row.text(radio?.mnc).append(',')
            radio?.tac?.let { row.append(it) }
            row.append(',')
            row.text(station?.title).append(',')
            row.number(station?.lat, 6).append(',')
            row.number(station?.lon, 6).append(',')
            (radio?.cellId ?: id)?.let { row.append(it) }
            row.append(',')
            row.text(id?.let { split(radio?.cellId ?: it, radio?.rat ?: rat, radio?.mcc, radio?.mnc, nci, ids) }).append(',')
            radio?.pci?.let { row.append(it) }
            row.append(',')
            radio?.arfcn?.let { row.append(it) }
            row.append(',')
            (radio?.band ?: radio?.bandName?.drop(1)?.toIntOrNull())?.let { row.append(it) }
            row.append(',')
            row.number(sample.rsrp, 2).append(',')
            row.number(sample.rsrq, 2).append(',')
            row.number(sample.sinr, 2).append(',')
            row.number(sample.rssi, 2).append(',')
            row.number(sample.nrRsrp, 2).append(',')
            row.number(sample.nrRsrq, 2).append(',')
            row.number(sample.nrSinr, 2).append(',')
            row.number(sample.down, 2).append(',')
            row.number(sample.up, 2).append(',')
            row.number(sample.pusch, 2)
            out.append(row).append('\n')
        }
    }

    /** The cell ID split into its node (eNB, gNB, RNC) and cell, in the customization's base; null for GSM. */
    private fun split(id: Long, rat: Rat?, mcc: String?, mnc: String?, nci: NciShow, ids: IdFormats): String? = when (rat) {
        Rat.NR -> nci.split(id, mcc, mnc)
        Rat.WCDMA -> (if (ids.wcdmaCell.hex) CellIdFormat.SPLIT_HEX else CellIdFormat.SPLIT).write(id, IdFormats.WCDMA_CELL_BITS)
        Rat.GSM, Rat.CDMA, Rat.EVDO -> null
        // A bare ID without a technology is taken as LTE when it fits in 28 bits, as cellIdentity does.
        null -> if (id < (1L shl 28)) ids.lteSplit(id) else null
        Rat.LTE -> ids.lteSplit(id)
    }

    /**
     * Where the map puts a reading at [at]: the last fix up to ModemTrack.FIX_REACH_MS before it, else the next within
     * ModemTrack.SAMPLE_REACH_MS (ModemTrack.placeAt, by binary search).
     */
    internal fun placeAt(places: List<Timed<LatLon>>, at: Long): LatLon? {
        var low = 0
        var high = places.size
        while (low < high) {
            val middle = (low + high) ushr 1
            if (places[middle].at <= at) low = middle + 1 else high = middle
        }
        places.getOrNull(low - 1)?.takeIf { at - it.at <= ModemTrack.FIX_REACH_MS }?.let { return it.value }
        return places.getOrNull(low)?.takeIf { it.at - at <= ModemTrack.SAMPLE_REACH_MS }?.value
    }

    /** [value] rounded to [decimals] places, trailing zeros dropped; nothing for null or not a number. */
    internal fun StringBuilder.number(value: Double?, decimals: Int): StringBuilder {
        if (value == null || value.isNaN() || value.isInfinite()) return this
        val scale = POWERS[decimals]
        val scaled = Math.round(Math.abs(value) * scale)
        if (value < 0 && scaled != 0L) append('-')
        append(scaled / scale)
        var fraction = scaled % scale
        if (fraction == 0L) return this
        var digits = decimals
        while (fraction % 10 == 0L) {
            fraction /= 10
            digits--
        }
        append('.')
        val text = fraction.toString()
        repeat(digits - text.length) { append('0') }
        return append(text)
    }

    /** [value] as a CSV field: quoted when it holds a comma, a quote or a line break. */
    private fun StringBuilder.text(value: String?): StringBuilder {
        if (value == null) return this
        if (value.none { it == ',' || it == '"' || it == '\n' || it == '\r' }) return append(value)
        return append('"').append(value.replace("\"", "\"\"")).append('"')
    }

    /** «<log>-track.csv», «efira-2026-12-15_14-30-05-track.csv» for the recording; «-sim2» with more than one SIM. */
    fun fileName(log: String?, firstAt: Long, slot: Int, sims: Int, zone: ZoneId): String {
        val base = log?.substringBeforeLast('.')?.takeIf { it.isNotBlank() }
            ?: ("efira-" + DateTimeFormatter.ofPattern("yyyy-MM-dd_HH-mm-ss").withZone(zone).format(Instant.ofEpochMilli(firstAt)))
        return base + "-track" + (if (sims > 1) "-sim${slot + 1}" else "") + ".csv"
    }

    /**
     * Writes the CSV into the cache's share folder, where the FileProvider serves files; only the newest share is kept
     * there, as with shared combinations. Blocking.
     */
    fun save(context: Context, name: String, write: (Appendable) -> Unit): File {
        val dir = File(context.cacheDir, "share").apply { mkdirs() }
        dir.listFiles()?.forEach { it.delete() }
        val file = File(dir, name)
        file.bufferedWriter().use(write)
        return file
    }

    /** Hands [file] to Android's share chooser. */
    fun share(context: Context, file: File) {
        val uri = FileProvider.getUriForFile(context, context.packageName + ".files", file)
        val send = Intent(Intent.ACTION_SEND).setType("text/csv")
            .putExtra(Intent.EXTRA_STREAM, uri)
            .putExtra(Intent.EXTRA_SUBJECT, file.name)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            .also { it.clipData = ClipData.newRawUri(file.name, uri) }
        context.startActivity(Intent.createChooser(send, context.getString(R.string.modem_map_export_share)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }
}
