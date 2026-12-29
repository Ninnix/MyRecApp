package org.myrec.app

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import java.io.File
import java.io.FileNotFoundException

class SharedImages : ContentProvider() {
    companion object {
        private val movieName = Regex("[0-9a-f]{64}\\.mp4")
        private val projectId = Regex("[A-Za-z0-9-]{1,100}")
        private fun movieFile(context: Context, id: String, name: String): File {
            if (!id.matches(projectId) || !name.matches(movieName)) throw FileNotFoundException()
            val root = File(context.filesDir, "movie-exports").canonicalFile
            val file = File(File(root, id), name)
            if (!file.isFile || file != file.canonicalFile) throw FileNotFoundException("Movie is unavailable")
            return file
        }
        fun movie(context: Context, file: File): Uri {
            val id = file.parentFile!!.name
            require(movieFile(context, id, file.name) == file.canonicalFile)
            return Uri.Builder().scheme("content").authority(context.packageName + ".images")
                .appendPath("movie").appendPath(id).appendPath(file.name).build()
        }
        fun directory(context: Context) = File(context.cacheDir,"shared-images").apply {
            check(isDirectory || mkdirs()) { "Cannot prepare shared images" }
        }
        fun uri(context: Context, file: File): Uri {
            require(file.isFile && file.extension in listOf("jpg","png") && file.canonicalFile.parentFile == directory(context).canonicalFile)
            return Uri.Builder().scheme("content").authority(context.packageName + ".images").appendPath(file.name).build()
        }
    }
    override fun onCreate() = true
    private fun file(uri: Uri): File {
        val path = uri.pathSegments
        if (path.size == 3 && path[0] == "movie") return movieFile(context!!, path[1], path[2])
        if (path.size != 1) throw FileNotFoundException()
        val name = uri.lastPathSegment ?: throw FileNotFoundException("No image selected")
        val root = directory(context!!).canonicalFile
        val file = File(root,name).canonicalFile
        if (file.parentFile != root || file.extension !in listOf("jpg","png") || !file.isFile) throw FileNotFoundException("Image is unavailable")
        return file
    }
    override fun getType(uri: Uri): String = when (file(uri).extension) {
        "mp4" -> "video/mp4"
        "png" -> "image/png"
        else -> "image/jpeg"
    }
    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        if (mode != "r") throw SecurityException("Shared files are read only")
        return ParcelFileDescriptor.open(file(uri),ParcelFileDescriptor.MODE_READ_ONLY)
    }
    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, args: Array<out String>?, sort: String?): Cursor {
        val file = file(uri)
        val columns = projection ?: arrayOf(OpenableColumns.DISPLAY_NAME,OpenableColumns.SIZE)
        return MatrixCursor(columns).apply { addRow(columns.map { column -> when (column) {
            OpenableColumns.DISPLAY_NAME -> if (file.extension == "mp4") "MyRec.mp4" else file.name.substringAfter('_')
            OpenableColumns.SIZE -> file.length()
            else -> null
        } }) }
    }
    override fun insert(uri: Uri, values: ContentValues?): Uri? = throw UnsupportedOperationException("Read only")
    override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<out String>?): Int = throw UnsupportedOperationException("Read only")
    override fun delete(uri: Uri, selection: String?, args: Array<out String>?): Int = throw UnsupportedOperationException("Read only")
}
