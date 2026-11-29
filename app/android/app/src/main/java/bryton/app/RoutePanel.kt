// A GPX file from the phone, read by the Rust core (importRoute) into the FIT course the unit follows, then sent by
// FileSession.sendRoute to the unit's \Courses. The route is not kept on the phone.

package bryton.app

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import uniffi.bryton_app_core.DraftException
import uniffi.bryton_app_core.RouteView
import uniffi.bryton_app_core.importRoute

/** As the iOS app: a GPX over 8 MB is refused before it is read whole. */
private const val GPX_MAX = 8 shl 20

@Composable
fun RoutePanel(session: FileSession) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var route by remember { mutableStateOf<RouteView?>(null) }
    var problem by remember { mutableStateOf<String?>(null) }
    var reading by remember { mutableStateOf(false) }
    // */*: pickers rarely know a .gpx's type (often application/octet-stream); the core refuses what is not GPX
    val pick = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        reading = true
        problem = null
        scope.launch {
            val result = withContext(Dispatchers.IO) { runCatching { readRoute(context, uri) } }
            route = result.getOrNull()
            problem = result.exceptionOrNull()?.let { it.message ?: "Could not read the file." }
            reading = false
        }
    }

    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        OutlinedButton(onClick = { pick.launch(arrayOf("*/*")) }, enabled = !reading) {
            Text(if (reading) "Reading…" else "Import GPX")
        }
        problem?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        route?.let { v -> RouteCard(session, v) }
    }
}

@Composable
private fun RouteCard(session: FileSession, v: RouteView) {
    Text(v.name, style = MaterialTheme.typography.titleMedium)
    Text("%.1f km, %d m up".format(v.distanceM.toDouble() / 1000, v.ascentM.toLong()))
    if (v.thinned) Text("Thinned to the points the unit keeps.", style = MaterialTheme.typography.bodySmall)
    v.notes.forEach { Text(it, style = MaterialTheme.typography.bodySmall) }
    val cut = v.name.take(session.routeNameMax).trimEnd()
    if (cut != v.name) {
        Text("The unit will name it \"$cut\" (this link takes ${session.routeNameMax} characters).", style = MaterialTheme.typography.bodySmall)
    }
    val idle = session.phase == FileSession.Phase.Idle || session.phase == FileSession.Phase.Failed
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Button(onClick = { session.sendRoute(v) }, enabled = session.ready && idle) { Text("Send to the unit") }
    }
    session.routeStatus?.let { Text(it) }
}

private fun readRoute(context: Context, uri: Uri): RouteView {
    val bytes = context.contentResolver.openInputStream(uri)?.use { it.readNBytes(GPX_MAX + 1) }
        ?: throw IOException("Could not open the file.")
    if (bytes.size > GPX_MAX) throw IOException("That file is too big for a route (8 MB at most).")
    try {
        return importRoute(bytes, displayName(context, uri))
    } catch (e: DraftException.Invalid) {
        throw IOException(e.reason)
    }
}

/** The file's name without its extension: the route's name when the GPX has none. */
private fun displayName(context: Context, uri: Uri): String =
    context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
        ?.use { c -> if (c.moveToFirst()) c.getString(0) else null }
        ?.substringBeforeLast('.')
        ?: "Route"
