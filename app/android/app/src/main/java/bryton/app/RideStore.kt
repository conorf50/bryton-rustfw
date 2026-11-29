// The rides kept on the phone: filesDir/rides/<YYMMDDhhmmss>.fit, each the bytes the Rust core checked whole.
// A ride here is never deleted or overwritten (AGENTS.md, never lose a ride): tools/lint.py allows only save()'s
// writes, setAside()'s rename and export()'s copy to a file the rider picked.

package bryton.app

import android.content.Context
import android.net.Uri
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import uniffi.bryton_app_core.RideEntry

class RideStore(context: Context) {
    private val dir = File(context.filesDir, "rides").apply { mkdirs() }

    fun file(name: String) = File(dir, "$name.fit")

    /** The rides on the phone, newest first. */
    fun list(): List<RideEntry> =
        (dir.listFiles() ?: emptyArray())
            .filter { it.extension == "fit" && RIDE_NAME.matches(it.nameWithoutExtension) }
            .map { RideEntry(it.nameWithoutExtension, it.length().toUInt()) }
            .sortedByDescending { it.name }

    /** Keeps a ride: a temp file synced to storage, then a rename that refuses to replace a ride already kept. */
    fun save(name: String, bytes: ByteArray): File {
        require(RIDE_NAME.matches(name)) { "not a ride's name: $name" }
        val dest = file(name)
        if (dest.exists()) return dest
        val tmp = File(dir, "$name.fit.tmp")
        FileOutputStream(tmp).use { out ->
            out.write(bytes)
            out.fd.sync()
        }
        Files.move(tmp.toPath(), dest.toPath())
        return dest
    }

    /**
     * Sets a damaged copy aside under the first free `.fit.bad`, `.fit.bad.2`, `.fit.bad.3`, so it can be read
     * again from the unit. False when all three exist: nothing is overwritten and the copy stays where it is.
     */
    fun setAside(name: String): Boolean {
        val src = file(name)
        val bad = listOf("bad", "bad.2", "bad.3").map { File(dir, "$name.fit.$it") }.firstOrNull { !it.exists() }
        if (!src.exists() || bad == null) return false
        Files.move(src.toPath(), bad.toPath())
        return true
    }

    /** Copies a kept ride into `uri`, a new file the rider made in the file picker; the ride here is only read. */
    fun export(context: Context, name: String, uri: Uri): Boolean = runCatching {
        context.contentResolver.openOutputStream(uri)?.use { out -> file(name).inputStream().use { it.copyTo(out) } }
    }.getOrNull() != null

    private companion object {
        // the unit's `YYMMDDhhmmss`: also keeps a name from the radio from reaching outside the folder
        val RIDE_NAME = Regex("[0-9]{12}")
    }
}
