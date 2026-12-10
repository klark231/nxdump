package com.nxdump

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import com.nxdump.core.Analyzer
import com.nxdump.core.Container
import com.nxdump.core.Keys
import com.nxdump.core.Nup
import com.nxdump.core.Source
import org.json.JSONArray
import org.json.JSONObject
import java.io.Closeable
import java.io.File
import java.io.FileInputStream
import java.io.IOException

data class LibFile(val uri: String, val name: String, val size: Long, val modified: Long)

data class Entry(
    val uri: String, val fileName: String, val size: Long, val modified: Long,
    val kind: Int, val titleId: Long, val appId: Long, val version: Long,
    val name: String, val displayVersion: String, val hasIcon: Boolean, val error: String?,
) {
    /** From a NUP file (unencrypted dump: no keys, its updates are file trees rather than patches). */
    val isNup: Boolean get() = fileName.endsWith(".nup", ignoreCase = true)
}

data class Game(val appId: Long, val base: Entry, val updates: List<Entry>, val dlc: List<Entry>) {
    val dlcCount: Int get() = dlc.size
}

fun openContainer(ctx: Context, uri: Uri, name: String): Container {
    val pfd = ctx.contentResolver.openFileDescriptor(uri, "r") ?: throw IOException("Cannot open $name")
    val fis = FileInputStream(pfd.fileDescriptor)
    val src = Source.OfChannel(fis.channel, Closeable { fis.close(); pfd.close() })
    try {
        return Container.open(src, name, src)
    } catch (e: Exception) {
        src.close()
        throw e
    }
}

/** A NUP file opened for reading; closing it closes the file. */
class NupFile(val nup: Nup, private val src: Closeable) : Closeable {
    override fun close() = src.close()
}

fun openNup(ctx: Context, uri: Uri, name: String): NupFile {
    val pfd = ctx.contentResolver.openFileDescriptor(uri, "r") ?: throw IOException("Cannot open $name")
    val fis = FileInputStream(pfd.fileDescriptor)
    val src = Source.OfChannel(fis.channel, Closeable { fis.close(); pfd.close() })
    try {
        return NupFile(Nup.open(src, name), src)
    } catch (e: Exception) {
        src.close()
        throw e
    }
}

object Library {
    private val EXT = listOf(".nsp", ".xci", ".nsz", ".xcz", ".nup")

    /** Folders are searched this deep (game / update / DLC folders nested in each other, version folders...). */
    const val MAX_DEPTH = 10

    fun iconFile(ctx: Context, titleId: Long): File =
        File(File(ctx.filesDir, "icons").apply { mkdirs() }, "%016x.jpg".format(titleId))

    fun treeName(ctx: Context, tree: String): String? = try {
        val t = Uri.parse(tree)
        val doc = DocumentsContract.buildDocumentUriUsingTree(t, DocumentsContract.getTreeDocumentId(t))
        ctx.contentResolver.query(doc, arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME), null, null, null)
            ?.use { if (it.moveToFirst()) it.getString(0) else null }
    } catch (e: Exception) {
        null
    }

    fun listTree(ctx: Context, tree: Uri, maxDepth: Int = MAX_DEPTH): List<LibFile> {
        val out = ArrayList<LibFile>()
        val cols = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE, DocumentsContract.Document.COLUMN_SIZE,
            DocumentsContract.Document.COLUMN_LAST_MODIFIED,
        )
        fun walk(docId: String, depth: Int) {
            val dirs = ArrayList<String>()
            try {
                val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, docId)
                ctx.contentResolver.query(children, cols, null, null, null)?.use { c ->
                    while (c.moveToNext()) {
                        val id = c.getString(0)
                        val name = c.getString(1) ?: continue
                        if (c.getString(2) == DocumentsContract.Document.MIME_TYPE_DIR) {
                            dirs.add(id)
                        } else if (EXT.any { name.endsWith(it, ignoreCase = true) }) {
                            val u = DocumentsContract.buildDocumentUriUsingTree(tree, id)
                            out.add(LibFile(u.toString(), name, c.getLong(3), c.getLong(4)))
                        }
                    }
                }
            } catch (e: Exception) {
            }
            if (depth < maxDepth) dirs.forEach { walk(it, depth + 1) }
        }
        walk(DocumentsContract.getTreeDocumentId(tree), 0)
        return out
    }

    fun stat(ctx: Context, uri: Uri): LibFile? = try {
        ctx.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)
            ?.use { c ->
                if (c.moveToFirst()) LibFile(uri.toString(), c.getString(0) ?: "file", c.getLong(1), 0L) else null
            }
    } catch (e: Exception) {
        null
    }

    /** keys may be null: NUP files are still read; NSP / XCI files are listed as needing prod.keys. */
    fun scan(
        ctx: Context, files: List<LibFile>, keys: Keys?, cache: List<Entry>,
        cancelled: () -> Boolean, progress: (Int, Int) -> Unit,
    ): List<Entry> {
        val byUri = cache.groupBy { it.uri }
        val out = ArrayList<Entry>()
        files.forEachIndexed { i, f ->
            if (cancelled()) return out
            progress(i, files.size)
            val hit = byUri[f.uri]?.takeIf { l ->
                l.isNotEmpty() && l.all { it.size == f.size && it.modified == f.modified } &&
                    !(keys != null && l.any { it.error == NEEDS_KEYS })  // (read again once keys are there)
            }
            if (hit != null) out.addAll(hit) else out.addAll(analyze(ctx, f, keys))
        }
        progress(files.size, files.size)
        return out
    }

    const val NEEDS_KEYS = "prod.keys is needed for NSP / XCI files (Settings \u2192 Keys)"

    private fun analyze(ctx: Context, f: LibFile, keys: Keys?): List<Entry> = try {
        if (f.name.endsWith(".nup", ignoreCase = true)) {
            openNup(ctx, Uri.parse(f.uri), f.name).use { n -> entries(ctx, f, Analyzer.analyze(n.nup)) }
        } else if (keys == null) {
            listOf(Entry(f.uri, f.name, f.size, f.modified, -1, 0, 0, 0, f.name, "", false, NEEDS_KEYS))
        } else openContainer(ctx, Uri.parse(f.uri), f.name).use { c -> entries(ctx, f, Analyzer.analyze(c, keys)) }
    } catch (e: Exception) {
        listOf(Entry(f.uri, f.name, f.size, f.modified, -1, 0, 0, 0, f.name, "", false, e.message ?: "Unreadable file"))
    }

    private fun entries(ctx: Context, f: LibFile, infos: List<Analyzer.Info>): List<Entry> =
            infos.map { i ->
                val icon: ByteArray? = i.icon
                if (icon != null) try { iconFile(ctx, i.titleId).writeBytes(icon) } catch (e: Exception) { }
                val kind = if (i.error != null && i.titleId == 0L) -1 else i.kind
                Entry(
                    f.uri, f.name, f.size, f.modified, kind, i.titleId, i.appId, i.version,
                    i.name.ifBlank { f.name.substringBeforeLast('.') }, i.displayVersion, icon != null, i.error,
                )
            }

    fun group(entries: List<Entry>): List<Game> {
        val ok = entries.filter { it.kind >= 0 && it.error == null }
        return ok.filter { it.kind == Analyzer.BASE }.distinctBy { it.appId }.map { b ->
            Game(
                b.appId, b,
                // an NSP / XCI update patches an NSP / XCI base; a NUP update is a file tree for a NUP base
                ok.filter { it.kind == Analyzer.UPDATE && it.appId == b.appId && it.isNup == b.isNup }
                    .distinctBy { it.version }.sortedByDescending { it.version },
                // one entry per DLC title; if several versions are present keep the newest
                ok.filter { it.kind == Analyzer.DLC && it.appId == b.appId }
                    .groupBy { it.titleId }.map { (_, v) -> v.maxBy { it.version } }.sortedBy { it.titleId },
            )
        }.sortedBy { it.base.name.lowercase() }
    }

    /** Updates and DLC found whose base game isn't in the library (shown so it's clear they were seen). */
    fun orphans(entries: List<Entry>, games: List<Game>): List<Entry> {
        val ok = entries.filter { it.kind >= 0 && it.error == null }
        val used = games.flatMap { g -> listOf(g.base) + g.updates + g.dlc }.map { it.uri to it.titleId }.toSet()
        return ok.filter { it.kind != Analyzer.BASE && (it.uri to it.titleId) !in used }
            .distinctBy { it.uri to it.titleId }
            .map { e ->
                val base = games.find { it.appId == e.appId }
                val why = if (e.kind == Analyzer.UPDATE && base != null)
                    "Update for ${base.base.name}, but it's ${if (e.isNup) "a NUP" else "an NSP / XCI"} file and the game is " +
                        "${if (base.base.isNup) "a NUP" else "an NSP / XCI"} file: add the game in the same format"
                else "${if (e.kind == Analyzer.UPDATE) "Update" else "DLC"} ${versionText(e)}for ${"%016X".format(e.appId)}: " +
                    "its base game isn't in the library"
                e.copy(error = why)
            }
    }

    private fun versionText(e: Entry) = if (e.kind == Analyzer.UPDATE) "${if (e.displayVersion.isNotBlank()) "v${e.displayVersion}" else "v${e.version}"} " else ""

    // ---- cache -------------------------------------------------------------------------------
    private fun cacheFile(ctx: Context) = File(ctx.filesDir, "library_v2.json")
    fun clearCache(ctx: Context) { cacheFile(ctx).delete() }

    fun loadCache(ctx: Context): List<Entry> = try {
        val a = JSONArray(cacheFile(ctx).readText())
        (0 until a.length()).map { i ->
            val o = a.getJSONObject(i)
            Entry(
                o.getString("uri"), o.getString("file"), o.getLong("size"), o.getLong("mod"), o.getInt("kind"),
                o.getString("tid").toULong(16).toLong(), o.getString("app").toULong(16).toLong(), o.getLong("ver"),
                o.getString("name"), o.getString("dv"), o.getBoolean("icon"), if (o.isNull("err")) null else o.getString("err"),
            )
        }
    } catch (e: Exception) {
        emptyList()
    }

    fun saveCache(ctx: Context, list: List<Entry>) {
        val a = JSONArray()
        list.forEach { e ->
            a.put(JSONObject().put("uri", e.uri).put("file", e.fileName).put("size", e.size).put("mod", e.modified)
                .put("kind", e.kind).put("tid", "%016x".format(e.titleId)).put("app", "%016x".format(e.appId))
                .put("ver", e.version).put("name", e.name).put("dv", e.displayVersion).put("icon", e.hasIcon)
                .put("err", e.error ?: JSONObject.NULL))
        }
        try { cacheFile(ctx).writeText(a.toString()) } catch (e: Exception) { }
    }
}
