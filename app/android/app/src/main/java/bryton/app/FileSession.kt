// The unit's rides (list, download) and the route send. All protocol logic is the Rust core's FileClient; this class
// moves bytes between the transport and the core, keeps the timers and saves the ride. The Android twin of the iOS
// RideBrowser.swift, without its workouts, calendar, profile and background sync.

package bryton.app

import android.app.Application
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import java.io.File
import java.io.IOException
import uniffi.bryton_app_core.FileClient
import uniffi.bryton_app_core.FileError
import uniffi.bryton_app_core.FileEvent
import uniffi.bryton_app_core.Progress
import uniffi.bryton_app_core.RideEntry
import uniffi.bryton_app_core.RouteView
import uniffi.bryton_app_core.fitWhole
import uniffi.bryton_app_core.rereadCopy

class FileSession(app: Application) : AndroidViewModel(app) {
    enum class Phase { Idle, Listing, Downloading, Writing, Failed }

    val store = RideStore(app)

    /** The unit's rides and the phone's (a ride deleted from the unit stays listed), newest first. */
    var rides by mutableStateOf(store.list())
        private set
    /** The names of the rides on the phone. */
    var saved by mutableStateOf(store.list().map { it.name }.toSet())
        private set
    var phase by mutableStateOf(Phase.Idle)
        private set
    var ready by mutableStateOf(false)
        private set
    /** The unit's LIST answered at least once on this run. */
    var listed by mutableStateOf(false)
        private set
    var message by mutableStateOf<String?>(null)
        private set
    var debug by mutableStateOf("")
        private set
    var progress by mutableStateOf(Progress(0u, 0u, 0u))
        private set
    /** The ride being downloaded. */
    var wanted by mutableStateOf<String?>(null)
        private set
    /** How the last route send ended, in words, or "Sending…" while it runs. */
    var routeStatus by mutableStateOf<String?>(null)
        private set

    private val client = FileClient()
    private var transport: FileTransport? = null
    private var busyRetries = 0
    private val main = Handler(Looper.getMainLooper())
    private val retry = Runnable { resume() }
    private val tick = object : Runnable {
        override fun run() {
            silence()
            main.postDelayed(this, 1000)
        }
    }

    /** The most characters of a route's name the unit takes on this link (the core cuts the rest). */
    val routeNameMax: Int get() = ((transport?.writeLength ?: 20) - COURSE_HEAD).coerceIn(1, 20)

    /** Takes the transport once: the session outlives the activity (a rotation keeps the link). */
    fun use(t: FileTransport) {
        if (transport != null) return
        transport = t
        t.onData = { data(it) }
        t.onReady = { becameReady() }
        t.onLost = { lost() }
        t.onWriteDone = { writeDone() }
        t.onError = { message = it }
        t.onDebug = { debug = it }
        t.start()
        main.postDelayed(tick, 1000)
    }

    private fun busy() = phase == Phase.Listing || phase == Phase.Downloading || phase == Phase.Writing

    fun refresh() {
        val t = transport ?: return
        if (!ready || busy()) return
        message = null
        phase = Phase.Listing
        t.write(client.listCommand(now()))
    }

    fun download(r: RideEntry) {
        val t = transport ?: return
        if (!ready || busy()) return
        val cmd = client.readCommand(r.name, now()) ?: return
        main.removeCallbacks(retry)
        message = null
        busyRetries = 0
        wanted = r.name
        progress = Progress(0u, r.size, 0u)
        phase = Phase.Downloading
        t.write(cmd)
    }

    /** The phone's copy of a ride if it is whole; a damaged one is set aside and read again when the unit has it. */
    fun shareable(name: String): File? {
        val copy = store.file(name)
        if (runCatching { fitWhole(copy.readBytes()) }.getOrDefault(false)) return copy
        val entry = client.entries().firstOrNull { it.name == name }
        if (entry == null || !rereadCopy(copyWhole = false, unitLists = true, linkReady = ready)) {
            message = "The phone's copy of this ride is damaged. Connect to the unit to read it again."
            return null
        }
        val asideOk = try {
            store.setAside(name)
        } catch (e: IOException) {
            false
        }
        if (!asideOk) {
            message = "The phone's copy of this ride is damaged, and three damaged copies are already set aside."
            return null
        }
        saved = saved - name
        download(entry)
        message = "The phone's copy was damaged: reading it again from the unit."
        return null
    }

    fun cancel() {
        main.removeCallbacks(retry)
        transport?.write(client.cancelCommand())
        wanted = null
        phase = Phase.Idle
    }

    /** Sends a route's FIT course to the unit's `\Courses`, under its name cut to what this link takes. */
    fun sendRoute(v: RouteView) {
        val t = transport
        if (t == null || !ready || busy()) {
            routeStatus = "Not connected to the unit, or it is busy with another transfer. Try again in a moment."
            return
        }
        val cmd = client.courseWriteCommand(v.name, v.fit, t.writeLength.toUInt(), now())
        if (cmd == null) {
            routeStatus = "The unit does not take this name (letters, digits, spaces, - and _), or the file is over 1 MB."
            return
        }
        message = null
        routeStatus = "Sending…"
        progress = Progress(0u, v.fit.size.toUInt(), 0u)
        phase = Phase.Writing
        t.write(cmd)
    }

    private fun becameReady() {
        ready = true
        if (phase == Phase.Downloading) resume() else if (!listed) refresh()
    }

    private fun lost() {
        ready = false
        if (phase == Phase.Downloading) message = "Link lost, resuming…"
        if (phase == Phase.Writing) endWrite("The link dropped. Look at the unit's COURSES before sending again.")
    }

    private fun resume() {
        val cmd = client.resumeCommand(now()) ?: return
        transport?.write(cmd)
    }

    /** No answer for a while (the core says when): a download goes on, a list is asked again, a send is given up. */
    private fun silence() {
        if (!ready || !client.silent(now())) return
        when (phase) {
            Phase.Downloading -> {
                message = "No answer, resuming…"
                resume()
            }
            Phase.Listing -> refresh()
            Phase.Writing -> endWrite("The unit did not answer. Look at its COURSES before sending again.")
            else -> {}
        }
    }

    /** The next WRITE_DATA (or WRITE_END) goes once the stack confirmed the last write. */
    private fun writeDone() {
        if (phase != Phase.Writing) return
        val t = transport ?: return
        val cmd = client.writeNextCommand(t.writeLength.toUInt(), now()) ?: return
        t.write(cmd)
        progress = client.progress()
    }

    private fun data(d: ByteArray) {
        val event = client.onData(d, now())
        if (event is FileEvent.Progress || event is FileEvent.Listed || event is FileEvent.Finished) busyRetries = 0
        // a read cancelled: what was already on the way must not finish or resume it
        val readEvent = event is FileEvent.Progress || event is FileEvent.Partial || event is FileEvent.Finished
        if (wanted == null && readEvent) return
        when (event) {
            FileEvent.Listed -> listedRides()
            FileEvent.Progress -> {
                progress = client.progress()
                message = null
            }
            FileEvent.Partial -> {
                progress = client.progress()
                resume() // the answer ended early but brought bytes: ask for the rest
            }
            FileEvent.Finished -> finish()
            FileEvent.WriteReady -> writeDone()
            FileEvent.Written -> if (phase == Phase.Writing) endWrite(null)
            FileEvent.Busy -> busyAnswer()
            is FileEvent.Failed ->
                if (phase == Phase.Writing) endWrite(routeText(event.error)) else fail(text(event.error))
            else -> {}
        }
    }

    private fun listedRides() {
        val unit = client.entries()
        val onUnit = unit.map { it.name }.toSet()
        rides = (unit + store.list().filter { it.name !in onUnit }).sortedByDescending { it.name }
        listed = true
        phase = Phase.Idle
    }

    private fun busyAnswer() {
        if (phase == Phase.Writing) return endWrite(routeText(FileError.BUSY))
        if (phase != Phase.Downloading) return fail(text(FileError.BUSY))
        busyRetries += 1
        if (busyRetries > 20) return fail("The unit is busy (riding or on USB). Try again later.")
        message = "The unit is busy (riding or on USB). Waiting…"
        main.removeCallbacks(retry)
        main.postDelayed(retry, 3000)
    }

    private fun finish() {
        val name = wanted ?: return
        try {
            store.save(name, client.file())
        } catch (e: IOException) {
            return fail("Could not save the ride: ${e.message}")
        }
        saved = saved + name
        wanted = null
        message = null
        phase = Phase.Idle
    }

    private fun endWrite(error: String?) {
        phase = Phase.Idle
        routeStatus = error ?: "Sent. The route is in the unit's COURSES."
        if (error != null) client.abort() // late answers of the dropped write are ignored
    }

    private fun fail(m: String) {
        main.removeCallbacks(retry)
        message = m
        wanted = null
        phase = Phase.Failed
    }

    override fun onCleared() {
        main.removeCallbacks(tick)
        main.removeCallbacks(retry)
        transport?.close()
        client.close()
    }

    private companion object {
        /** WRITE_BEGIN of a course before its name (app/core/src/files.rs COURSE_HEAD). */
        const val COURSE_HEAD = 12

        fun now(): ULong = SystemClock.elapsedRealtime().toULong()

        fun text(e: FileError): String = when (e) {
            FileError.NOT_FOUND -> "The ride is not on the unit any more."
            FileError.BAD_REQUEST -> "The unit refused the request."
            FileError.CARD -> "The unit could not read its card."
            FileError.TOO_LONG -> "The unit sent more than the list said."
            FileError.SHORT -> "The file arrived short. Try again."
            FileError.COUNT_MISMATCH -> "The transfer was inconsistent. Try again."
            FileError.READ_ONLY -> "This unit's software cannot receive files from the phone yet."
            FileError.FULL -> "The unit's folder is full."
            FileError.MISMATCH -> "The unit received other bytes than were sent. Send it again."
            FileError.NO_CALENDAR -> "The unit has no workout calendar yet."
            FileError.BUSY -> "The unit is riding or its card is lent to a computer. Try again later."
        }

        fun routeText(e: FileError): String = when (e) {
            FileError.FULL -> "The unit's course list is full (64). Delete a route on the unit first."
            FileError.BAD_REQUEST -> "A route with that name is on the unit: rename or delete it there first."
            FileError.BUSY -> "The unit is riding or its card is lent to a computer. Try again later."
            else -> text(e)
        }
    }
}
