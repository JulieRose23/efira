package com.efira.app.modem.log

import com.efira.app.core.CellFiles
import com.efira.app.core.Settings
import com.efira.app.modem.ModemMonitor
import com.efira.app.modem.Reading
import com.efira.app.modem.SessionCells
import com.efira.app.modem.taStepM
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Goes through saved logs for what the cell files lack of the cells the phone was on then ([CellFiles.collected]), one log
 * after another. Only while new ones are being collected ([CellFiles.collecting]): turning that off stops it. It goes on
 * while its sheet is closed.
 */
class LogSweep(private val monitor: ModemMonitor, private val files: CellFiles, private val settings: Settings, private val scope: CoroutineScope) {
    /**
     * [logs] by their keys, of which the one [at] is being read, [share] of it done; [cells] collected so far, [failed] logs
     * not read. No longer [running], it is what came of it.
     */
    data class State(val logs: List<String>, val at: Int = 0, val share: Float = 0f, val cells: Int = 0, val failed: Int = 0, val running: Boolean = true)

    private val shown = MutableStateFlow<State?>(null)
    val state: StateFlow<State?> = shown
    private var job: Job? = null

    /** Whether it may start: while new cells are being collected. */
    val allowed: StateFlow<Boolean> = files.collecting

    // After the fields: on Main.immediate the first value comes at once, in the constructor.
    init {
        scope.launch { files.collecting.collect { if (!it) stop() } }
    }

    /** The logs there are to go through: saved and not anonymous, whose cells are made up. */
    suspend fun saved(): List<LogStore.Entry> = withContext(Dispatchers.IO) { monitor.logs.list().filter { it.saved && it.isOfUse } }

    private val LogStore.Entry.isOfUse: Boolean get() = !anonymous && !empty

    /** Starts on [entries], the oldest first, so that of a cell the newest log has the last word; instead of one under way. */
    fun start(entries: List<LogStore.Entry>) {
        stop()
        if (!files.collecting.value) return
        val logs = entries.filter { it.isOfUse }.sortedBy { it.startedAt ?: 0L }
        shown.value = State(logs.map { it.key })
        job = scope.launch(Dispatchers.IO) {
            for ((at, entry) in logs.withIndex()) {
                var now = shown.value!!.copy(at = at, share = 0f)
                shown.value = now
                fun tell(share: Float) {
                    ensureActive()
                    // To a hundredth: a log has thousands of chunks.
                    if (share - now.share < 0.01f) return
                    now = now.copy(share = share)
                    shown.value = now
                }
                now = try {
                    now.copy(cells = now.cells + collect(entry, ::tell))
                } catch (stopped: CancellationException) {
                    throw stopped
                } catch (_: Exception) {
                    now.copy(failed = now.failed + 1)
                } catch (_: OutOfMemoryError) {
                    now.copy(failed = now.failed + 1)
                }
                shown.value = now.copy(share = 1f)
            }
            shown.value = shown.value!!.copy(running = false)
            monitor.logs.dropSweepCopy()
        }
    }

    /** How many cells of the log were collected. */
    private suspend fun collect(entry: LogStore.Entry, tell: (Float) -> Unit): Int {
        val session = ModemSession.load(monitor.logs.copyForSweep(entry), monitor.decoder, monitor.gnbLengths) { tell(it * READING_SHARE) }
        val first = session.firstReadingAt?.let { session.readingAt(it).first as? Reading.Cells }
        val found = SessionCells.of(session, first?.snapshot?.source.taStepM(settings.modemTaStep.value)) { tell(READING_SHARE + it * (1 - READING_SHARE)) }
        return files.take(found, monitor::gnbBits)
    }

    fun stop() {
        job?.cancel()
        job = null
        shown.value = null
    }

    private companion object {
        /** How much of a log's time its reading takes. */
        const val READING_SHARE = 0.95f
    }
}
