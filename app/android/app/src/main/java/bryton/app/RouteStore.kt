// Routes on the phone: GPX files read by the Rust core (importRoute) and kept in filesDir/routes as the FIT course the
// unit follows (the bytes that are sent), plus a ledger of what was sent under which name, since the unit's list gives
// a course's check, not its name (docs/app.md, "Routes"). The Android twin of the iOS RouteStore.swift.

package bryton.app

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import uniffi.bryton_app_core.RouteView
import uniffi.bryton_app_core.courseCheck
import uniffi.bryton_app_core.routeClash
import uniffi.bryton_app_core.routeFromFit
import uniffi.bryton_app_core.routeName

/** A route kept on the phone. */
data class PhoneRoute(val name: String, val view: RouteView)

/** A route sent to the unit: the name it got there, the size of the file, and the phone route it came from. */
data class SentRoute(val unitName: String, val size: UInt, val route: String)

/** A name the rider gave on the phone to a unit course it did not send (known by its size and check). */
data class RouteAlias(val size: UInt, val check: UShort, val name: String)

/** A course in the unit's `\Courses` list: its key is its place in the folder, the check is of its name and size. */
data class UnitRoute(val key: String, val size: UInt, val check: UShort)

/** What a unit course is called here; `own`: the rider's name for it, not the one it was sent under. */
data class RouteLabel(val name: String, val own: Boolean)

/** A unit course a send would meet; `same`: it is this very route already (sending it again changes nothing). */
data class RouteClash(val name: String, val same: Boolean)

class RouteStore(context: Context) {
    private val dir = File(context.filesDir, "routes").apply { mkdirs() }
    private val ledger = File(dir, "sent.json")
    private val aliasFile = File(dir, "aliases.json")

    var items by mutableStateOf<List<PhoneRoute>>(emptyList())
        private set
    private var sent by mutableStateOf(readList(ledger) { SentRoute(it.getString("unitName"), it.getLong("size").toUInt(), it.getString("route")) })
    private var aliases by mutableStateOf(readList(aliasFile) { RouteAlias(it.getLong("size").toUInt(), it.getInt("check").toUShort(), it.getString("name")) })

    /** Counts the keeps and deletes: a reload started before the last one holds an older folder and is dropped. */
    private var generation = 0

    private fun file(name: String) = File(dir, "$name.fit")

    /** Reads the folder off the main thread (each course is parsed by the core); runs again if it changed meanwhile. */
    fun reload(scope: CoroutineScope) {
        val started = generation
        scope.launch {
            val list = withContext(Dispatchers.IO) {
                (dir.listFiles() ?: emptyArray()).filter { it.extension == "fit" }.mapNotNull { f ->
                    runCatching { PhoneRoute(f.nameWithoutExtension, routeFromFit(f.readBytes(), f.nameWithoutExtension)) }.getOrNull()
                }
            }
            if (generation == started) items = list.sortedBy { it.name } else reload(scope)
        }
    }

    /** Keeps an imported route; a name already kept for other bytes gets " 2", " 3"... */
    fun keep(v: RouteView): PhoneRoute {
        var name = v.name
        var n = 2
        while (file(name).exists() && !file(name).readBytes().contentEquals(v.fit)) {
            val tail = " $n"
            name = v.name.take(20 - tail.length) + tail
            n += 1
        }
        if (!file(name).exists()) write(file(name), v.fit)
        val r = PhoneRoute(name, v.copy(name = name))
        generation += 1
        items = (items.filter { it.name != name } + r).sortedBy { it.name }
        return r
    }

    fun remove(r: PhoneRoute) {
        file(r.name).delete()
        generation += 1
        items = items.filter { it.name != r.name }
    }

    /** What the phone sent: remembered so the unit's list can be read. */
    fun remember(s: SentRoute) {
        sent = sent.filterNot { routeClash(it.unitName, s.unitName) } + s
        write(ledger, JSONArray(sent.map { JSONObject().put("unitName", it.unitName).put("size", it.size.toLong()).put("route", it.route) }).toString().toByteArray())
    }

    /** A name for a unit course that was not sent from here (only on this phone; the unit keeps its own). */
    fun rename(u: UnitRoute, to: String) {
        val kept = aliases.filterNot { it.size == u.size && it.check == u.check }
        aliases = kept + listOfNotNull(routeName(to)?.let { RouteAlias(u.size, u.check, it) })
        write(aliasFile, JSONArray(aliases.map { JSONObject().put("size", it.size.toLong()).put("check", it.check.toInt()).put("name", it.name) }).toString().toByteArray())
    }

    private fun sentEntry(u: UnitRoute) = sent.firstOrNull { it.size == u.size && courseCheck(it.unitName, it.size) == u.check }

    /** The name a unit course was sent under, if this phone sent it (its check is of that name and size). */
    fun unitName(u: UnitRoute): String? = sentEntry(u)?.unitName

    /** What to call a unit course: the name it was sent under, else the rider's own name for it. */
    fun label(u: UnitRoute): RouteLabel? =
        unitName(u)?.let { RouteLabel(it, false) }
            ?: aliases.firstOrNull { it.size == u.size && it.check == u.check }?.let { RouteLabel(it.name, true) }

    /** Whether the unit holds this route, sent under any name. */
    fun onUnit(p: PhoneRoute, list: List<UnitRoute>) = list.any { sentEntry(it)?.route == p.name }

    /** A send of `route` as `name` would meet this unit course (any case, `_` as a space), by the name it has there. */
    fun clash(name: String, route: PhoneRoute, list: List<UnitRoute>): RouteClash? {
        for (u in list) {
            val l = label(u) ?: continue
            if (!routeClash(l.name, name)) continue
            val e = sentEntry(u)
            return RouteClash(l.name, e != null && e.route == route.name && e.size == route.view.fit.size.toUInt())
        }
        return null
    }

    /** A temp file renamed over the old one, so a cut leaves the old file or the new one, never half of either. */
    private fun write(f: File, bytes: ByteArray) {
        val tmp = File(dir, "${f.name}.tmp")
        tmp.writeBytes(bytes)
        Files.move(tmp.toPath(), f.toPath(), StandardCopyOption.ATOMIC_MOVE)
    }

    private companion object {
        fun <T> readList(f: File, item: (JSONObject) -> T): List<T> = runCatching {
            val a = JSONArray(f.readText())
            (0 until a.length()).map { item(a.getJSONObject(it)) }
        }.getOrDefault(emptyList())
    }
}
