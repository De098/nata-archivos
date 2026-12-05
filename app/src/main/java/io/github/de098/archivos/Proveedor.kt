package io.github.de098.archivos

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.Handler
import android.os.HandlerThread
import android.os.ParcelFileDescriptor
import android.os.ProxyFileDescriptorCallback
import android.os.storage.StorageManager
import android.provider.OpenableColumns
import android.system.ErrnoException
import android.system.OsConstants
import android.util.Base64
import android.webkit.MimeTypeMap
import java.io.FileNotFoundException

/**
 * Da los archivos a otras apps (abrir, abrir con, compartir) sin copiarlos antes:
 *  - los del móvil, tal cual;
 *  - los de Samba, a trozos según los piden (un vídeo del servidor se ve en VLC y se puede adelantar sin descargarlo).
 * Si la otra app tiene permiso de escritura (abrir para editar), lo que guarda va directo al archivo, también en Samba.
 * No se exporta: solo entra quien recibe el permiso de un archivo concreto.
 */
class Proveedor : ContentProvider() {
    companion object {
        const val AUTORIDAD = "io.github.de098.archivos.ver"

        fun uri(ruta: String): Uri = Uri.Builder().scheme("content").authority(AUTORIDAD)
            .appendPath(Base64.encodeToString(ruta.toByteArray(), Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING))
            .appendPath(Ruta.nombre(ruta)).build()

        fun ruta(u: Uri): String? = try {
            String(Base64.decode(u.pathSegments[0], Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING))
        } catch (_: Exception) { null }

        fun mime(nombre: String): String {
            val ext = nombre.substringAfterLast('.', "").lowercase()
            return when (ext) {
                "" -> "application/octet-stream"
                "mkv" -> "video/x-matroska"; "opus" -> "audio/ogg"; "flac" -> "audio/flac"; "md" -> "text/markdown"
                "apk" -> "application/vnd.android.package-archive"; "heic" -> "image/heic"; "webp" -> "image/webp"
                "kt", "kts", "sh", "conf", "ini", "log", "yml", "yaml", "toml", "srt" -> "text/plain"
                else -> MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "application/octet-stream"
            }
        }
    }

    override fun onCreate(): Boolean { Origenes.ctx = context!!.applicationContext; return true }

    override fun getType(uri: Uri): String = mime(uri.lastPathSegment ?: "")

    override fun query(uri: Uri, proy: Array<out String>?, sel: String?, args: Array<out String>?, orden: String?): Cursor {
        val r = ruta(uri) ?: throw FileNotFoundException()
        val cols = proy?.filter { it == OpenableColumns.DISPLAY_NAME || it == OpenableColumns.SIZE }?.toTypedArray()
            ?: arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
        val c = MatrixCursor(cols)
        val tam: Long? = try { Origenes.de(r).info(r).tam } catch (_: Exception) { null }
        c.addRow(cols.map<String, Any?> { if (it == OpenableColumns.DISPLAY_NAME) Ruta.nombre(r) else tam }.toTypedArray())
        return c
    }

    override fun openFile(uri: Uri, modo: String): ParcelFileDescriptor {
        val r = ruta(uri) ?: throw FileNotFoundException()
        val escribe = modo.contains('w')
        if (Ruta.esLocal(r)) return ParcelFileDescriptor.open(Ruta.archivo(r), ParcelFileDescriptor.parseMode(modo))
        if (!Ruta.esSmb(r)) throw FileNotFoundException()
        val a = try {
            if (escribe && !Smb.existe(r)) Smb.escribir(r).close()   // «crear» desde otra app
            Smb.aleatorio(r, escribe)
        } catch (e: Exception) { throw FileNotFoundException(e.message) }
        if (modo.contains('t') || modo == "w") try { a.recortar(0) } catch (_: Exception) {}
        val sm = context!!.getSystemService(Context.STORAGE_SERVICE) as StorageManager
        // un hilo por archivo abierto: un vídeo que se está viendo no frena a otro archivo
        val hilo = HandlerThread("proveedor").apply { start() }
        val pfdModo = when {
            modo.contains('r') && escribe -> ParcelFileDescriptor.MODE_READ_WRITE
            escribe -> ParcelFileDescriptor.MODE_WRITE_ONLY
            else -> ParcelFileDescriptor.MODE_READ_ONLY
        }
        return sm.openProxyFileDescriptor(pfdModo, object : ProxyFileDescriptorCallback() {
            @Volatile var tam = try { a.tam } catch (_: Exception) { 0L }
            override fun onGetSize(): Long = tam
            override fun onRead(pos: Long, size: Int, data: ByteArray): Int {
                try {
                    var hecho = 0
                    while (hecho < size) {
                        val n = a.leer(pos + hecho, data, hecho, size - hecho)
                        if (n <= 0) break
                        hecho += n
                    }
                    return hecho
                } catch (e: Exception) { throw ErrnoException("read", OsConstants.EIO) }
            }
            override fun onWrite(pos: Long, size: Int, data: ByteArray): Int {
                try { a.escribir(pos, data, 0, size); if (pos + size > tam) tam = pos + size; return size }
                catch (e: Exception) { throw ErrnoException("write", OsConstants.EIO) }
            }
            override fun onFsync() {}
            override fun onRelease() { try { a.close() } catch (_: Exception) {}; hilo.quitSafely() }
        }, Handler(hilo.looper))
    }

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = 0
}
