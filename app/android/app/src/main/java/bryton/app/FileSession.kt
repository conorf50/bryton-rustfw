// The unit's rides (list, download) and courses (list, send, delete). All protocol logic is the Rust core's
// FileClient; this class moves bytes between the transport and the core, keeps the timers and saves the ride. The
// Android twin of the iOS RideBrowser.swift, without its workouts, calendar, profile and background sync.

package bryton.app

import android.app.Application
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import java.io.File
import java.io.IOException
import uniffi.bryton_app_core.FileClient
import uniffi.bryton_app_core.FileError
import uniffi.bryton_app_core.FileEvent
import uniffi.bryton_app_core.Progress
import uniffi.bryton_app_core.RideEntry
import uniffi.bryton_app_core.UnitFolder
import uniffi.bryton_app_core.fitWhole
import uniffi.bryton_app_core.rereadCopy

class FileSession(app: Application) : AndroidViewModel(app) {
    enum class Phase { Idle, Listing, Routes, Downloading, Writing, Failed }

    val store = RideStore(app)
    val routes = RouteStore(app).apply { reload(viewModelScope) }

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
    /** The courses of the unit's last LIST_IN of `\Courses`. */
    var unitRoutes by mutableStateOf<List<UnitRoute>>(emptyList())
        private set
    var routesListed by mutableStateOf(false)
        private set
    /** Why the unit's courses could not be listed. */
    var routeListError by mutableStateOf<String?>(null)
        private set
    /** Why the last delete from the unit failed. */
    var routeMessage by mutableStateOf<String?>(null)
        private set
    /** unitRoutes is the unit's list as it is: no send or delete since. */
    private var routesFresh = false
    /** The course being sent, for the ledger once the unit has it; null while a delete runs. */
    private var routeSending: SentRoute? = null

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

    private fun busy() = phase == Phase.Listing || phase == Phase.Routes || phase == Phase.Downloading || phase == Phase.Writing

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

    /** Sends phone route `r`'s FIT course to the unit's `\Courses` as `name`, cut to what this link takes. */
    fun sendRoute(r: PhoneRoute, name: String) {
        val t = transport
        if (t == null || !ready || busy()) {
            routeStatus = "Not connected to the unit, or it is busy with another transfer. Try again in a moment."
            return
        }
        val fit = r.view.fit
        val cmd = client.courseWriteCommand(name, fit, t.writeLength.toUInt(), now())
        if (cmd == null) {
            routeStatus = "The unit does not take this name (letters, digits, spaces, - and _), or the file is over 1 MB."
            return
        }
        message = null
        routeStatus = "Sending…"
        routeSending = SentRoute(unitNameOf(name), fit.size.toUInt(), r.name)
        progress = Progress(0u, fit.size.toUInt(), 0u)
        phase = Phase.Writing
        t.write(cmd)
    }

    /** The name the unit gives a course sent as `name` on this link (the core's cut: ASCII, so characters are bytes). */
    fun unitNameOf(name: String) = name.take(routeNameMax).trimEnd()

    /** Lists the unit's `\Courses` (LIST_IN of folder 2): names are not in it, only keys, sizes and checks. */
    fun refreshRoutes() {
        val t = transport ?: return
        if (!ready || busy()) return
        routeListError = null
        phase = Phase.Routes
        t.write(client.listInCommand(UnitFolder.COURSES, now()))
    }

    /** Removes a course of the last list from the unit, then lists again. The unit refuses the one it follows (BUSY). */
    fun deleteRoute(u: UnitRoute) {
        routeMessage = null
        val t = transport
        if (t == null || !ready || busy()) {
            routeMessage = "The unit is busy with another transfer. Try again in a moment."
            return
        }
        val cmd = if (routesFresh && u in unitRoutes) client.deleteCommand(u.key, now()) else null
        if (cmd == null) {
            routeMessage = "The unit's list changed. Look again."
            refreshRoutes()
            return
        }
        message = null
        routeSending = null
        phase = Phase.Writing
        t.write(cmd)
    }

    private fun becameReady() {
        ready = true
        when {
            phase == Phase.Downloading -> resume()
            !listed -> refresh()
            !routesFresh -> refreshRoutes()
        }
    }

    private fun lost() {
        ready = false
        if (phase == Phase.Downloading) message = "Link lost, resuming…"
        if (phase == Phase.Routes || phase == Phase.Listing) phase = Phase.Idle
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
            // back to Idle first: refresh and refreshRoutes start nothing while a list is under way
            Phase.Listing -> {
                phase = Phase.Idle
                refresh()
            }
            Phase.Routes -> {
                phase = Phase.Idle
                refreshRoutes()
            }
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
            FileEvent.Listed -> if (phase == Phase.Routes) listedRoutes() else listedRides()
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
            FileEvent.Written, FileEvent.Deleted -> if (phase == Phase.Writing) endWrite(null)
            FileEvent.Busy -> busyAnswer()
            is FileEvent.Failed -> when (phase) {
                Phase.Writing -> endWrite(routeText(event.error, deleting = routeSending == null))
                Phase.Routes -> routesRefused(
                    if (event.error == FileError.BAD_REQUEST) "This unit's software does not list routes yet."
                    else "The unit could not list its routes: ${text(event.error)}",
                )
                else -> fail(text(event.error))
            }
            else -> {}
        }
    }

    private fun listedRoutes() {
        val keys = client.filesIn(UnitFolder.COURSES)
        val checks = client.filesInChecks(UnitFolder.COURSES)
        unitRoutes = keys.zip(checks) { e, c -> UnitRoute(e.name, e.size, c) }
        routesListed = true
        routesFresh = true
        routeListError = null
        phase = Phase.Idle
    }

    /** A course list refused: the old list stays, the section says why. */
    private fun routesRefused(why: String) {
        routeListError = why
        phase = Phase.Idle
    }

    private fun listedRides() {
        val unit = client.entries()
        val onUnit = unit.map { it.name }.toSet()
        rides = (unit + store.list().filter { it.name !in onUnit }).sortedByDescending { it.name }
        listed = true
        phase = Phase.Idle
        refreshRoutes()
    }

    private fun busyAnswer() {
        if (phase == Phase.Writing) return endWrite(routeText(FileError.BUSY, deleting = routeSending == null))
        if (phase == Phase.Routes) return routesRefused("The unit is riding or its card is lent to a computer: the list of routes comes later.")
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

    /** A course sent or deleted: its own outcome, then the courses are listed again (after a drop, on becameReady). */
    private fun endWrite(error: String?) {
        phase = Phase.Idle
        val s = routeSending
        if (s == null) {
            routeMessage = error
        } else {
            routeStatus = error ?: "Sent. The route is in the unit's COURSES."
            if (error == null) routes.remember(s)
        }
        routeSending = null
        if (error != null) client.abort() // late answers of the dropped write are ignored
        routesFresh = false
        refreshRoutes()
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

        fun routeText(e: FileError, deleting: Boolean): String = when (e) {
            FileError.FULL -> "The unit's course list is full (64). Delete a route from the unit first."
            FileError.BAD_REQUEST -> "A route with that name exists on the unit: rename or delete it first."
            FileError.NOT_FOUND, FileError.MISMATCH ->
                if (deleting) "That route is no longer on the unit. The list was refreshed." else text(e)
            FileError.BUSY ->
                if (deleting) {
                    "The unit is following this route, or is riding, or its card is lent to a computer. Stop following it on the unit, then try again."
                } else {
                    "The unit is riding or its card is lent to a computer. Try again later."
                }
            FileError.READ_ONLY -> "This unit's software cannot receive routes from the phone yet."
            else -> text(e)
        }
    }
}
