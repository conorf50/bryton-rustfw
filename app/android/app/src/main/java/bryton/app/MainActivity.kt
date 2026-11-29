// The app's one screen: asks for Bluetooth, then shows the link and the unit's rides.

package bryton.app

import android.Manifest
import android.content.pm.PackageManager
import android.os.Bundle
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
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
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

    Column(Modifier.safeDrawingPadding().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("Bryton S510", style = MaterialTheme.typography.headlineSmall)
        val status = when {
            denied -> "Bluetooth permission refused: allow Nearby devices in the app's settings."
            !session.ready -> "Looking for the unit…"
            session.phase == FileSession.Phase.Listing -> "Reading the unit's rides…"
            else -> "Connected"
        }
        Text(status)
        session.message?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        if (session.debug.isNotEmpty()) Text(session.debug, style = MaterialTheme.typography.bodySmall)
        Button(
            onClick = { session.refresh() },
            enabled = session.ready && session.phase != FileSession.Phase.Listing,
        ) { Text("Refresh") }
        if (session.listed && session.rides.isEmpty()) Text("No rides on the unit.")
        LazyColumn {
            items(session.rides, key = { it.name }) { ride ->
                RideRow(ride)
                HorizontalDivider()
            }
        }
    }
}

@Composable
private fun RideRow(ride: RideEntry) {
    Row(Modifier.fillMaxWidth().padding(vertical = 12.dp), horizontalArrangement = Arrangement.SpaceBetween) {
        Text(rideTitle(ride.name))
        Text("${ride.size.toLong() / 1024} KB")
    }
}

/** `YYMMDDhhmmss` as `20YY-MM-DD hh:mm`; any other name as it is. */
private fun rideTitle(n: String): String {
    if (n.length != 12 || !n.all { it.isDigit() }) return n
    return "20${n.substring(0, 2)}-${n.substring(2, 4)}-${n.substring(4, 6)} ${n.substring(6, 8)}:${n.substring(8, 10)}"
}
