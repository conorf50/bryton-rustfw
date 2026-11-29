// Routes: the phone's (imported GPX files, sent from here) and the unit's (its \Courses, deleted or named from here).
// The GPX is read and the FIT course written by the Rust core (route.rs); this file only draws and moves it. The
// Android twin of the iOS RouteViews.swift, without the route page's map and elevation.

package bryton.app

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import uniffi.bryton_app_core.DraftException
import uniffi.bryton_app_core.RouteView
import uniffi.bryton_app_core.importRoute
import uniffi.bryton_app_core.routeName

/** As the iOS app: a GPX over 8 MB is refused before it is read whole. */
private const val GPX_MAX = 8 shl 20

/** "Routes" on the phone: the imported ones, each sent or deleted from here, and the import. */
@Composable
fun PhoneRoutes(session: FileSession) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val store = session.routes
    var problem by remember { mutableStateOf<String?>(null) }
    var reading by remember { mutableStateOf(false) }
    var sending by remember { mutableStateOf<PhoneRoute?>(null) }
    var deleting by remember { mutableStateOf<PhoneRoute?>(null) }
    // */*: pickers rarely know a .gpx's type (often application/octet-stream); the core refuses what is not GPX
    val pick = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        reading = true
        problem = null
        scope.launch {
            val result = withContext(Dispatchers.IO) { runCatching { readRoute(context, uri) } }
            result.onSuccess { v ->
                problem = runCatching { store.keep(v) }.exceptionOrNull()?.let { "Could not keep the route: ${it.message}" }
            }
            result.onFailure { problem = it.message ?: "Could not read the file." }
            reading = false
        }
    }

    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text("Routes", style = MaterialTheme.typography.titleMedium)
        for (r in store.items) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(r.name)
                    val up = if (r.view.hasAlt) ", ${r.view.ascentM} m up" else ""
                    val onUnit = if (store.onUnit(r, session.unitRoutes)) "  ·  on the unit" else ""
                    Text("%.1f km".format(r.view.distanceM.toDouble() / 1000) + up + onUnit, style = MaterialTheme.typography.bodySmall)
                }
                TextButton(onClick = { sending = r }) { Text("Send") }
                TextButton(onClick = { deleting = r }) { Text("Delete") }
            }
        }
        if (store.items.isEmpty()) {
            Text("Export a GPX from a planner (Komoot, RideWithGPS, BRouter...), then import it here.", style = MaterialTheme.typography.bodySmall)
        }
        OutlinedButton(onClick = { pick.launch(arrayOf("*/*")) }, enabled = !reading) {
            Text(if (reading) "Reading…" else "Import GPX")
        }
        problem?.let { Text(it, color = MaterialTheme.colorScheme.error) }
    }

    sending?.let { r -> SendRouteDialog(session, r) { sending = null } }
    deleting?.let { r ->
        AlertDialog(
            onDismissRequest = { deleting = null },
            title = { Text("Delete ${r.name} from the phone?") },
            text = { Text("A copy already on the unit stays there.") },
            confirmButton = {
                TextButton(onClick = {
                    store.remove(r)
                    deleting = null
                }) { Text("Delete") }
            },
            dismissButton = { TextButton(onClick = { deleting = null }) { Text("Cancel") } },
        )
    }
}

/** Names the course and sends it, with progress and the unit's refusal in words. */
@Composable
private fun SendRouteDialog(session: FileSession, route: PhoneRoute, close: () -> Unit) {
    var name by remember { mutableStateOf(route.name) }
    var started by remember { mutableStateOf(false) }
    val writing = session.phase == FileSession.Phase.Writing
    val valid = routeName(name) == name
    val unitName = session.unitNameOf(name)
    val clash = if (valid) session.routes.clash(unitName, route, session.unitRoutes) else null
    val footer = when {
        !valid -> "1 to 20 letters, digits, spaces, - and _. Accents are not kept."
        clash?.same == true -> "This route is already on the unit as ${clash.name}. Sending it again changes nothing."
        clash != null -> "A route is already on the unit as ${clash.name}: rename this one or delete that one first."
        unitName != name -> "The unit will name it \"$unitName\" (this link takes ${session.routeNameMax} characters)."
        else -> "The unit lists it as ${name.uppercase()} in COURSES. Sending the same route twice keeps one."
    }
    AlertDialog(
        onDismissRequest = { if (!writing) close() },
        title = { Text("Send to the unit") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(value = name, onValueChange = { name = it }, label = { Text("Name on the unit") }, singleLine = true)
                val bad = !valid || (clash != null && !clash.same)
                Text(footer, style = MaterialTheme.typography.bodySmall, color = if (bad) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant)
                if (started && writing) {
                    val p = session.progress
                    LinearProgressIndicator(
                        progress = { p.received.toFloat() / p.total.coerceAtLeast(1u).toFloat() },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Text("${p.received / 1024u} of ${p.total / 1024u} KB", style = MaterialTheme.typography.bodySmall)
                }
                if (started && !writing) session.routeStatus?.let { Text(it) }
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    started = true
                    session.sendRoute(route, name)
                },
                enabled = session.ready && !writing && valid && (clash == null || clash.same),
            ) { Text("Send") }
        },
        dismissButton = { TextButton(onClick = close, enabled = !writing) { Text("Close") } },
    )
}

/** "Routes on the unit": the courses of its `\Courses` folder, deleted from here, named on this phone. */
@Composable
fun UnitRoutes(session: FileSession) {
    val store = session.routes
    var deleting by remember { mutableStateOf<UnitRoute?>(null) }
    var renaming by remember { mutableStateOf<UnitRoute?>(null) }
    var newName by remember { mutableStateOf("") }
    val idle = session.phase == FileSession.Phase.Idle || session.phase == FileSession.Phase.Failed

    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text("Routes on the unit", style = MaterialTheme.typography.titleMedium)
        for (u in session.unitRoutes) {
            val l = store.label(u)
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(l?.name ?: "Route ${u.key}")
                    val note = when {
                        l == null -> "Not sent from this phone  ·  "
                        l.own -> "Named on this phone  ·  "
                        else -> ""
                    }
                    Text("$note${(u.size / 1024u).coerceAtLeast(1u)} KB", style = MaterialTheme.typography.bodySmall)
                }
                if (store.unitName(u) == null) {
                    TextButton(onClick = {
                        renaming = u
                        newName = l?.name ?: ""
                    }) { Text("Name") }
                }
                TextButton(onClick = { deleting = u }, enabled = session.ready && idle) { Text("Delete") }
            }
        }
        if (session.unitRoutes.isEmpty()) {
            val empty = session.routeListError ?: if (session.routesListed) "No routes on the unit." else "Reading routes…"
            Text(empty, style = MaterialTheme.typography.bodySmall)
        } else {
            session.routeListError?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
        }
        session.routeMessage?.let { Text(it, color = MaterialTheme.colorScheme.error) }
    }

    deleting?.let { u ->
        AlertDialog(
            onDismissRequest = { deleting = null },
            title = { Text("Delete ${store.label(u)?.name ?: "route ${u.key}"} from the unit?") },
            text = { Text("The copy on the phone stays. The unit refuses the route it is following.") },
            confirmButton = {
                TextButton(onClick = {
                    session.deleteRoute(u)
                    deleting = null
                }) { Text("Delete from the unit") }
            },
            dismissButton = { TextButton(onClick = { deleting = null }) { Text("Cancel") } },
        )
    }
    renaming?.let { u ->
        AlertDialog(
            onDismissRequest = { renaming = null },
            title = { Text("Name this route") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(value = newName, onValueChange = { newName = it }, label = { Text("Name") }, singleLine = true)
                    Text(
                        "Only on this phone: the unit lists the file under its own name. 1 to 20 letters, digits, spaces, - and _.",
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    store.rename(u, newName)
                    renaming = null
                }) { Text("Save") }
            },
            dismissButton = { TextButton(onClick = { renaming = null }) { Text("Cancel") } },
        )
    }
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
