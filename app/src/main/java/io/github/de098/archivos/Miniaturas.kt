package io.github.de098.archivos

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Matrix
import android.media.ExifInterface
import android.media.MediaDataSource
import android.media.MediaMetadataRetriever
import android.media.ThumbnailUtils
import android.util.Size
import java.io.ByteArrayInputStream
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.Semaphore

/**
 * Miniaturas de fotos, vídeos, música (la carátula) y APK (su icono), del móvil y de Samba. Se guardan en la caché
 * (como mucho unos 150 MB; al pasarse se borran las más viejas). En Samba solo se leen fotos de hasta 40 MB y de los
 * vídeos solo los trozos que hacen falta para sacar un fotograma.
 */
object Miniaturas {
    private const val LADO = 256
    private val samba = Semaphore(3)      // como mucho 3 a la vez contra el servidor
    private val movil = Semaphore(4)

    val IMAGEN = setOf("jpg", "jpeg", "png", "webp", "gif", "bmp", "heic", "heif", "avif")
    val VIDEO = setOf("mp4", "mkv", "webm", "mov", "avi", "3gp", "m4v", "ts", "wmv", "mpg", "mpeg")
    val AUDIO = setOf("mp3", "m4a", "flac", "ogg", "opus", "wav", "aac", "wma")

    fun ext(n: String) = n.substringAfterLast('.', "").lowercase()
    fun tiene(n: String) = ext(n).let { it in IMAGEN || it in VIDEO || it in AUDIO || it == "apk" }

    private fun carpeta(c: Context) = File(c.cacheDir, "miniaturas").apply { mkdirs() }

    private fun clave(r: String, fecha: Long, tam: Long): String {
        val d = MessageDigest.getInstance("SHA-1").digest("$r|$fecha|$tam".toByteArray())
        return d.joinToString("") { "%02x".format(it) }
    }

    /** JPEG de la miniatura, o null si no se puede (la página pone el icono del tipo). */
    fun obtener(c: Context, r: String, conSamba: Boolean): ByteArray? {
        if (Ruta.esSmb(r) && !conSamba) return null
        val e = try { Origenes.de(r).info(r) } catch (_: Exception) { return null }
        if (e.carpeta || !tiene(e.nombre)) return null
        val f = File(carpeta(c), clave(r, e.fecha, e.tam) + ".jpg")
        if (f.exists()) { f.setLastModified(System.currentTimeMillis()); return if (f.length() == 0L) null else f.readBytes() }
        val s = if (Ruta.esSmb(r)) samba else movil
        s.acquire()
        try {
            if (f.exists()) return if (f.length() == 0L) null else f.readBytes()
            val b = try { hacer(c, r, e) } catch (_: Throwable) { null }
            if (b == null) {
                // fallo con un archivo del móvil: se apunta para no reintentarlo cada vez; en Samba puede ser la red
                if (Ruta.esLocal(r)) try { f.writeBytes(ByteArray(0)) } catch (_: Exception) {}
                return null
            }
            val bytes = java.io.ByteArrayOutputStream().also { b.compress(Bitmap.CompressFormat.JPEG, 82, it) }.toByteArray()
            b.recycle()
            try { f.writeBytes(bytes) } catch (_: Exception) {}
            podar(c)
            return bytes
        } finally { s.release() }
    }

    private fun hacer(c: Context, r: String, e: Entrada): Bitmap? {
        val x = ext(e.nombre)
        val tam = Size(LADO, LADO)
        if (Ruta.esLocal(r)) {
            val f = Ruta.archivo(r)
            return when {
                x in IMAGEN -> ThumbnailUtils.createImageThumbnail(f, tam, null)
                x in VIDEO -> ThumbnailUtils.createVideoThumbnail(f, tam, null)
                x in AUDIO -> ThumbnailUtils.createAudioThumbnail(f, tam, null)
                x == "apk" -> iconoApk(c, f.absolutePath)
                else -> null
            }
        }
        return when {
            x in IMAGEN && x != "heic" && x != "heif" && x != "avif" -> imagenRemota(r, e.tam)
            x in IMAGEN || x in VIDEO || x in AUDIO -> conRetriever(r, x in IMAGEN, x in AUDIO)
            else -> null
        }
    }

    private fun imagenRemota(r: String, tam: Long): Bitmap? {
        if (tam > 40L shl 20) return null
        val datos = Origenes.de(r).leer(r).use { it.readBytes() }
        val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(datos, 0, datos.size, o)
        var m = 1
        while (o.outWidth / (m * 2) >= LADO && o.outHeight / (m * 2) >= LADO) m *= 2
        val b = BitmapFactory.decodeByteArray(datos, 0, datos.size, BitmapFactory.Options().apply { inSampleSize = m }) ?: return null
        val giro = try {
            when (ExifInterface(ByteArrayInputStream(datos)).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)) {
                ExifInterface.ORIENTATION_ROTATE_90 -> 90f; ExifInterface.ORIENTATION_ROTATE_180 -> 180f
                ExifInterface.ORIENTATION_ROTATE_270 -> 270f; else -> 0f
            }
        } catch (_: Exception) { 0f }
        return recortar(if (giro == 0f) b else Bitmap.createBitmap(b, 0, 0, b.width, b.height, Matrix().apply { postRotate(giro) }, true))
    }

    /** Vídeo, música o foto HEIC de Samba: MediaMetadataRetriever leyendo a trozos del servidor. */
    private fun conRetriever(r: String, imagen: Boolean, audio: Boolean): Bitmap? {
        val a = Origenes.de(r).aleatorio(r)
        val mmr = MediaMetadataRetriever()
        try {
            mmr.setDataSource(object : MediaDataSource() {
                override fun readAt(pos: Long, buf: ByteArray, off: Int, size: Int): Int = if (size == 0) 0 else a.leer(pos, buf, off, size)
                override fun getSize(): Long = a.tam
                override fun close() {}
            })
            val b: Bitmap? = when {
                audio -> mmr.embeddedPicture?.let { d -> BitmapFactory.decodeByteArray(d, 0, d.size) }
                imagen -> mmr.getPrimaryImage(MediaMetadataRetriever.BitmapParams())
                else -> mmr.getScaledFrameAtTime(2_000_000, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, LADO * 2, LADO * 2)
            }
            return b?.let { recortar(it) }
        } finally {
            try { mmr.release() } catch (_: Exception) {}
            try { a.close() } catch (_: Exception) {}
        }
    }

    private fun iconoApk(c: Context, ruta: String): Bitmap? {
        val pm = c.packageManager
        val pi = pm.getPackageArchiveInfo(ruta, 0) ?: return null
        val ai = pi.applicationInfo ?: return null
        ai.sourceDir = ruta; ai.publicSourceDir = ruta
        val d = ai.loadIcon(pm)
        val b = Bitmap.createBitmap(LADO, LADO, Bitmap.Config.ARGB_8888)
        d.setBounds(0, 0, LADO, LADO); d.draw(Canvas(b))
        // fondo de la miniatura blanco (JPEG no tiene transparencia)
        val f = Bitmap.createBitmap(LADO, LADO, Bitmap.Config.ARGB_8888)
        Canvas(f).apply { drawColor(android.graphics.Color.WHITE); drawBitmap(b, 0f, 0f, null) }
        b.recycle()
        return f
    }

    /** Cuadrada y de LADO como mucho (la página la recorta igual, pero así pesa menos). */
    private fun recortar(b: Bitmap): Bitmap {
        val l = minOf(b.width, b.height)
        if (l <= 0) return b
        val esc = minOf(1f, LADO.toFloat() / l)
        val m = Matrix().apply { setScale(esc, esc) }
        val r = Bitmap.createBitmap(b, (b.width - l) / 2, (b.height - l) / 2, l, l, m, true)
        if (r !== b) b.recycle()
        return r
    }

    @Volatile private var ultimaPoda = 0L
    private fun podar(c: Context) {
        val ahora = System.currentTimeMillis()
        if (ahora - ultimaPoda < 60_000) return
        ultimaPoda = ahora
        val l = carpeta(c).listFiles() ?: return
        var total = l.sumOf { it.length() }
        if (total < 150L shl 20) return
        for (f in l.sortedBy { it.lastModified() }) { total -= f.length(); f.delete(); if (total < 100L shl 20) break }
    }

    fun borrarCache(c: Context) { carpeta(c).deleteRecursively() }
    fun tamCache(c: Context): Long = carpeta(c).listFiles()?.sumOf { it.length() } ?: 0L
}
