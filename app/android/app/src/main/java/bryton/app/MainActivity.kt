// The app's one screen: asks for Bluetooth, then shows the link, the route import and the rides (download, share).

package bryton.app

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import uniffi.bryton_app_core.RideEntry

class MainActivity : ComponentActivity() {
    private val session: FileSession by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme {
                Surface(Modifier.fillMaxSize()) {
                    RidesScreen(session) { session.use(BleFileTransport(applicationContext)) }
                }
            }
        }
    }
}

private val PERMISSIONS = arrayOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)

@Composable
private fun RidesScreen(session: FileSession, start: () -> Unit) {
    val context = LocalContext.current
    var denied by remember { mutableStateOf(false) }
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { granted ->
        if (granted.values.all { it }) start() else denied = true
    }
    LaunchedEffect(Unit) {
        val have = PERMISSIONS.all { context.checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }
        if (have) start() else ask.launch(PERMISSIONS)
    }

    LazyColumn(
        Modifier.safeDrawingPadding().padding(horizontal = 16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        item {
            Column(Modifier.padding(top = 16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Bryton S510", style = MaterialTheme.typography.headlineSmall)
                val status = when {
                    denied -> "Bluetooth permission refused: allow Nearby devices in the app's settings."
                    !session.ready -> "Looking for the unit…"
                    session.phase == FileSession.Phase.Listing -> "Reading the unit's rides…"
                    session.phase == FileSession.Phase.Routes -> "Reading the unit's routes…"
                    session.phase == FileSession.Phase.Downloading -> "Downloading ${rideTitle(session.wanted ?: "")}…"
                    session.phase == FileSession.Phase.Writing -> "Writing to the unit…"
                    else -> "Connected"
                }
                Text(status)
                session.message?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                if (session.debug.isNotEmpty()) Text(session.debug, style = MaterialTheme.typography.bodySmall)
                Transfer(session)
            }
        }
        item {
            HorizontalDivider()
            PhoneRoutes(session)
        }
        item {
            HorizontalDivider()
            UnitRoutes(session)
        }
        item {
            HorizontalDivider()
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Rides", style = MaterialTheme.typography.titleMedium)
                Button(onClick = { session.refresh() }, enabled = session.ready && (session.phase == FileSession.Phase.Idle || session.phase == FileSession.Phase.Failed)) {
                    Text("Refresh")
                }
            }
            if (session.listed && session.rides.isEmpty()) Text("No rides on the unit.")
        }
        items(session.rides, key = { it.name }) { ride ->
            RideRow(session, ride)
            HorizontalDivider()
        }
    }
}

/** The bar of the download or send under way, with Cancel for a download. */
@Composable
private fun Transfer(session: FileSession) {
    val p = session.progress
    val running = session.phase == FileSession.Phase.Downloading || session.phase == FileSession.Phase.Writing
    if (!running || p.total == 0u) return
    LinearProgressIndicator(progress = { p.received.toFloat() / p.total.toFloat() }, modifier = Modifier.fillMaxWidth())
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("${size(p.received.toLong())} of ${size(p.total.toLong())}", style = MaterialTheme.typography.bodySmall)
        if (session.phase == FileSession.Phase.Downloading) TextButton(onClick = { session.cancel() }) { Text("Cancel") }
    }
}

@Composable
private fun RideRow(session: FileSession, ride: RideEntry) {
    val context = LocalContext.current
    val pick = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        val ok = session.store.export(context, ride.name, uri)
        Toast.makeText(context, if (ok) "Ride saved." else "Could not save the ride there.", Toast.LENGTH_LONG).show()
    }
    Row(
        Modifier.fillMaxWidth().padding(vertical = 4.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(rideTitle(ride.name))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(size(ride.size.toLong()))
            if (ride.name in session.saved) {
                // a damaged copy is read again from the unit instead (shareable)
                TextButton(onClick = { if (session.shareable(ride.name) != null) pick.launch("${ride.name}.fit") }) { Text("Save") }
            } else {
                val idle = session.phase == FileSession.Phase.Idle || session.phase == FileSession.Phase.Failed
                TextButton(onClick = { session.download(ride) }, enabled = session.ready && idle) { Text("Download") }
            }
        }
    }
}

private fun size(bytes: Long) = if (bytes < 1024) "$bytes B" else "${bytes / 1024} KB"

/** `YYMMDDhhmmss` as `20YY-MM-DD hh:mm`; any other name as it is. */
private fun rideTitle(n: String): String {
    if (n.length != 12 || !n.all { it.isDigit() }) return n
    return "20${n.substring(0, 2)}-${n.substring(2, 4)}-${n.substring(4, 6)} ${n.substring(6, 8)}:${n.substring(8, 10)}"
}
