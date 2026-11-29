// The unit's ride list. All protocol logic is the Rust core's FileClient; this class moves bytes between the transport
// and the core and keeps the 1 s silence timer. The Android twin of the list part of the iOS RideBrowser.swift.

package bryton.app

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import uniffi.bryton_app_core.FileClient
import uniffi.bryton_app_core.FileError
import uniffi.bryton_app_core.FileEvent
import uniffi.bryton_app_core.RideEntry

class FileSession : ViewModel() {
    enum class Phase { Idle, Listing, Failed }

    var rides by mutableStateOf<List<RideEntry>>(emptyList())
        private set
    var phase by mutableStateOf(Phase.Idle)
        private set
    var ready by mutableStateOf(false)
        private set
    var message by mutableStateOf<String?>(null)
        private set
    var debug by mutableStateOf("")
        private set

    private val client = FileClient()
    private var transport: FileTransport? = null
    /** The unit's LIST answered at least once on this run. */
    var listed by mutableStateOf(false)
        private set
    private val main = Handler(Looper.getMainLooper())
    private val tick = object : Runnable {
        override fun run() {
            silence()
            main.postDelayed(this, 1000)
        }
    }

    /** Takes the transport once: the session outlives the activity (a rotation keeps the link). */
    fun use(t: FileTransport) {
        if (transport != null) return
        transport = t
        t.onData = { data(it) }
        t.onReady = { becameReady() }
        t.onLost = { ready = false }
        t.onWriteDone = {}
        t.onError = { message = it }
        t.onDebug = { debug = it }
        t.start()
        main.postDelayed(tick, 1000)
    }

    fun refresh() {
        val t = transport ?: return
        if (!ready) return
        message = null
        phase = Phase.Listing
        t.write(client.listCommand(now()))
    }

    private fun becameReady() {
        ready = true
        if (!listed) refresh()
    }

    /** No answer for a while: the core says when; a list is simply asked again. */
    private fun silence() {
        if (!ready || !client.silent(now())) return
        if (phase == Phase.Listing) refresh()
    }

    private fun data(d: ByteArray) {
        when (val event = client.onData(d, now())) {
            FileEvent.Listed -> {
                rides = client.entries().sortedByDescending { it.name }
                listed = true
                phase = Phase.Idle
            }
            FileEvent.Busy -> fail(text(FileError.BUSY))
            is FileEvent.Failed -> fail(text(event.error))
            else -> {}
        }
    }

    private fun fail(m: String) {
        message = m
        phase = Phase.Failed
    }

    override fun onCleared() {
        main.removeCallbacks(tick)
        transport?.close()
        client.close()
    }

    private companion object {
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
    }
}
