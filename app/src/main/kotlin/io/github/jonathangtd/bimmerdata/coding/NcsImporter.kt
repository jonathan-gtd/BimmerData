/*
 * BimmerData - Copyright (C) 2026 Jonathan G - GPL-3.0-or-later, see LICENSE.
 */
package io.github.jonathangtd.bimmerdata.coding

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import io.github.jonathangtd.bimmerdata.live.coding.NcsData
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException

/**
 * Copies the user's NCS Expert data into app storage (`filesDir/ncs`): the `DATEN` folder of NCS
 * Expert (one sub-folder per chassis group), the `daten` folder of an SP-Daten chassis, or a folder
 * holding several of them, picked with ACTION_OPEN_DOCUMENT_TREE. Only the files the coding uses
 * are taken ([NcsData.isNcsFile]: tables, `*.Cxx`, keyword tables, NcsDummy's `Translations.csv`),
 * keeping the sub-folders. A new import replaces the previous data once complete. The same from the
 * app's folder on the phone ([deviceDir], filled with `adb push`), see [importDeviceFolderIfNew].
 */
class NcsImporter(context: Context) {
    private val appContext = context.applicationContext

    val ncsDir: File = File(appContext.filesDir, "ncs")
    private val tmpDir = File(appContext.filesDir, "ncs.import")
    private val oldDir = File(appContext.filesDir, "ncs.old")

    data class Progress(val filesDone: Int, val filesTotal: Int, val current: String)

    /** A file to copy: its path under the data folder and how to open it. */
    private class Doc(val path: String, val size: Long, val open: () -> java.io.InputStream?)

    /**
     * The app's own folder on the shared storage, `Android/data/<package>/files/ncs-import/`: NCS
     * data pushed there (`adb push`) is imported by the coding screen without the folder picker.
     */
    val deviceDir: File? = appContext.getExternalFilesDir(null)?.let { File(it, DEVICE_FOLDER) }

    private val sourceFile = File(appContext.filesDir, "ncs.source")

    /** Runs on [Dispatchers.IO]; cancel the calling coroutine to abort. Returns the number of files copied. */
    suspend fun import(treeUri: Uri, onProgress: (Progress) -> Unit): Int = withContext(Dispatchers.IO) {
        val docs = ArrayList<Doc>()
        list(treeUri, DocumentsContract.getTreeDocumentId(treeUri), "", 0, docs)
        copy(docs, onProgress).also { sourceFile.delete() }
    }

    /**
     * Imports [deviceDir] when it holds NCS data that was not imported yet (or changed since):
     * returns the number of files copied, null when there is nothing new.
     */
    suspend fun importDeviceFolderIfNew(onProgress: (Progress) -> Unit): Int? = withContext(Dispatchers.IO) {
        val dir = deviceDir?.takeIf { it.isDirectory } ?: return@withContext null
        val files = dir.walkTopDown().maxDepth(MaxDepth + 1).filter { it.isFile && NcsData.isNcsFile(it.name) }.toList()
        if (files.isEmpty()) return@withContext null
        val signature = "${files.size}/${files.sumOf { it.length() }}/${files.maxOf { it.lastModified() }}"
        if (sourceFile.isFile && sourceFile.readText() == signature && ncsDir.isDirectory) return@withContext null
        val docs = files.map { f -> Doc(f.relativeTo(dir).invariantSeparatorsPath, f.length()) { f.inputStream() } }
        copy(docs, onProgress).also { sourceFile.writeText(signature) }
    }

    private suspend fun copy(docs: List<Doc>, onProgress: (Progress) -> Unit): Int = withContext(Dispatchers.IO) {
        if (docs.none { it.path.substringAfterLast('/').uppercase().endsWith("SGFAM.DAT") }) {
            throw IOException("No NCS Expert data in this folder (no <chassis>SGFAM.DAT): pick the DATEN folder of NCS Expert or the daten folder of an SP-Daten chassis")
        }
        tmpDir.deleteRecursively()
        if (!tmpDir.mkdirs()) throw IOException("Cannot create $tmpDir")
        try {
            val buffer = ByteArray(64 * 1024)
            var last = 0L
            docs.forEachIndexed { index, doc ->
                ensureActive()
                val target = File(tmpDir, doc.path)
                target.parentFile?.mkdirs()
                if (doc.path.split('/').any { safeName(it) == null }) throw IOException("Bad file name ${doc.path}")
                (doc.open() ?: throw IOException("Cannot read ${doc.path}")).use { input ->
                    target.outputStream().use { output ->
                        while (true) {
                            val n = input.read(buffer)
                            if (n < 0) break
                            output.write(buffer, 0, n)
                        }
                    }
                }
                val now = System.nanoTime()
                if (now - last > 100_000_000L || index == docs.size - 1) {
                    last = now
                    onProgress(Progress(index + 1, docs.size, doc.path))
                }
            }
            oldDir.deleteRecursively()
            if (ncsDir.exists() && !ncsDir.renameTo(oldDir)) throw IOException("Cannot replace $ncsDir")
            if (!tmpDir.renameTo(ncsDir)) {
                oldDir.renameTo(ncsDir)
                throw IOException("Cannot move the imported files in place")
            }
            oldDir.deleteRecursively()
            docs.size
        } catch (ex: Throwable) {
            tmpDir.deleteRecursively()
            throw ex
        }
    }

    /** Removes the imported data. */
    fun clear() {
        ncsDir.deleteRecursively()
    }

    private fun list(treeUri: Uri, parentId: String, prefix: String, depth: Int, out: MutableList<Doc>) {
        val children = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, parentId)
        val projection = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
            DocumentsContract.Document.COLUMN_SIZE,
        )
        val dirs = ArrayList<Pair<String, String>>()
        appContext.contentResolver.query(children, projection, null, null, null)?.use { c ->
            while (c.moveToNext()) {
                val id = c.getString(0) ?: continue
                val name = safeName(c.getString(1) ?: continue) ?: continue
                if (c.getString(2) == DocumentsContract.Document.MIME_TYPE_DIR) {
                    dirs += id to name
                } else if (NcsData.isNcsFile(name)) {
                    val uri = DocumentsContract.buildDocumentUriUsingTree(treeUri, id)
                    out += Doc(prefix + name, if (c.isNull(3)) 0 else c.getLong(3)) { appContext.contentResolver.openInputStream(uri) }
                }
            }
        } ?: throw IOException("Cannot list the selected folder")
        if (depth < MaxDepth) dirs.forEach { (id, name) -> list(treeUri, id, "$prefix$name/", depth + 1, out) }
    }

    companion object {
        const val DEVICE_FOLDER = "ncs-import"
        private const val MaxDepth = 3

        /** A plain file or folder name (no separator, no `..`), else null. */
        internal fun safeName(name: String): String? = name.takeIf { it.isNotBlank() && it != "." && it != ".." && '/' !in it && '\\' !in it && '\u0000' !in it }
    }
}
