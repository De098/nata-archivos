package io.github.de098.archivos

import android.content.Context
import android.net.Uri
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.io.RandomAccessFile

/**
 * Rutas de la app (texto, para que viajen tal cual entre Kotlin y la página):
 *  - «local:/storage/emulated/0/DCIM»: el almacenamiento del móvil (ruta absoluta)
 *  - «smb://<id>/» (raíz de un servidor: lista sus carpetas compartidas) y «smb://<id>/<compartida>/a/b»
 *  - «uri:content://…»: lo que otra app nos pasa con «Compartir» (solo se puede leer)
 */
object Ruta {
    fun esLocal(r: String) = r.startsWith("local:")
    fun esSmb(r: String) = r.startsWith("smb://")
    fun esUri(r: String) = r.startsWith("uri:")

    fun local(f: File) = "local:" + f.absolutePath
    fun archivo(r: String) = File(r.removePrefix("local:"))

    /** Nombre del último trozo (en la raíz de un servidor, vacío). */
    fun nombre(r: String): String = when {
        esUri(r) -> Uri.parse(r.removePrefix("uri:")).lastPathSegment?.substringAfterLast('/') ?: "archivo"
        else -> r.trimEnd('/').substringAfterLast('/').let { if (esSmb(r) && Smb.partes(r).compartida.isEmpty()) "" else it }
    }

    /** Carpeta de arriba, o null si ya es la raíz (del móvil o de un servidor). */
    fun padre(r: String): String? {
        if (esLocal(r)) return archivo(r).parentFile?.let { local(it) }
        if (esSmb(r)) {
            val p = Smb.partes(r)
            if (p.compartida.isEmpty()) return null
            if (p.camino.isEmpty()) return "smb://${p.id}/"
            val base = "smb://${p.id}/${p.compartida}"
            val arriba = p.camino.substringBeforeLast('/', "")
            return if (arriba.isEmpty()) base else "$base/$arriba"
        }
        return null
    }

    fun hijo(carpeta: String, nombre: String): String = when {
        esLocal(carpeta) -> local(File(archivo(carpeta), nombre))
        esSmb(carpeta) -> carpeta.trimEnd('/') + "/" + nombre
        else -> throw IOException("no_carpeta")
    }

    /** Nombre provisional (oculto) al lado de r: se escribe ahí entero y luego ocupa su sitio con [Origen.sustituir], para
     *  que un corte a medias no estropee lo que ya había. Siempre el mismo para r: si queda alguno, el siguiente lo pisa. */
    fun provisional(r: String): String =
        hijo(padre(r) ?: throw IOException("solo_lectura"), ".nata-tmp-" + Integer.toHexString(nombre(r).hashCode()))

    /** ¿b está dentro de a (o es a)? Para no copiar una carpeta dentro de sí misma. */
    fun dentro(a: String, b: String): Boolean {
        val x = a.trimEnd('/'); val y = b.trimEnd('/')
        return y == x || y.startsWith("$x/")
    }

    /** Nombre válido para un archivo o carpeta (en Samba también valen las normas de Windows). */
    fun nombreValido(n: String): Boolean =
        n.isNotBlank() && n != "." && n != ".." && n.length <= 255 && n.none { it in "/\\:*?\"<>|" || it < ' ' } && !n.endsWith(" ") && !n.endsWith(".")
}

/** Un archivo o carpeta de una lista. */
data class Entrada(
    val nombre: String,
    val ruta: String,
    val carpeta: Boolean,
    val tam: Long,
    val fecha: Long,
    val oculto: Boolean,
) {
    fun json(): JSONObject = JSONObject().put("n", nombre).put("r", ruta).put("d", carpeta).put("s", tam).put("f", fecha).put("h", oculto)
}

/** Lectura con saltos (para el visor de otras apps y las miniaturas de vídeo de Samba). */
interface Aleatorio : AutoCloseable {
    val tam: Long
    /** Lee hasta len bytes desde pos; -1 si ya no hay más. */
    fun leer(pos: Long, buf: ByteArray, off: Int, len: Int): Int
    /** Solo si se abrió para escribir. */
    fun escribir(pos: Long, buf: ByteArray, off: Int, len: Int) { throw IOException("solo_lectura") }
    fun recortar(t: Long) { throw IOException("solo_lectura") }
}

/** Lo que sabe hacer cada sitio (móvil, Samba, lo compartido por otras apps). */
interface Origen {
    fun listar(r: String): List<Entrada>
    fun info(r: String): Entrada
    fun existe(r: String): Boolean
    fun crearCarpeta(r: String)
    /** Cambia el nombre dentro de la misma carpeta; devuelve la ruta nueva. */
    fun renombrar(r: String, nuevo: String): String
    /** Mover rápido sin copiar (mismo disco o misma compartida). false = no se puede así y hay que copiar. */
    fun moverRapido(r: String, destino: String): Boolean
    /** Como [moverRapido] para un archivo, pero ocupando el sitio del que haya en destino, de una vez. false = no se pudo y
     *  el de destino sigue como estaba. */
    fun sustituir(r: String, destino: String): Boolean
    /** Borra (las carpetas con todo lo de dentro). */
    fun borrar(r: String)
    fun leer(r: String): InputStream
    fun escribir(r: String): OutputStream
    fun aleatorio(r: String, escribir: Boolean = false): Aleatorio
    /** [libre, total] en bytes, o null si no se sabe. */
    fun espacio(r: String): LongArray?
    /** Pone la fecha de modificación (al copiar se conserva la del original). */
    fun ponerFecha(r: String, ms: Long) {}
}

object Origenes {
    lateinit var ctx: Context
    fun de(r: String): Origen = when {
        Ruta.esLocal(r) -> Local
        Ruta.esSmb(r) -> Smb
        Ruta.esUri(r) -> Compartido
        else -> throw IOException("ruta_mala")
    }
}

/** El almacenamiento del móvil (con el permiso «Acceso a todos los archivos»). */
object Local : Origen {
    private fun f(r: String) = Ruta.archivo(r)

    private fun entrada(x: File) = Entrada(x.name, Ruta.local(x), x.isDirectory, if (x.isDirectory) 0 else x.length(), x.lastModified(), x.name.startsWith("."))

    override fun listar(r: String): List<Entrada> {
        val d = f(r)
        if (!d.isDirectory) throw IOException("no_existe")
        val l = d.listFiles() ?: throw IOException("sin_permiso")
        return l.map { entrada(it) }
    }

    override fun info(r: String): Entrada { val x = f(r); if (!x.exists()) throw IOException("no_existe"); return entrada(x) }
    override fun existe(r: String) = f(r).exists()

    override fun crearCarpeta(r: String) {
        val x = f(r)
        if (x.exists()) throw IOException("ya_existe")
        if (!x.mkdirs()) throw IOException("no_se_pudo")
    }

    override fun renombrar(r: String, nuevo: String): String {
        val x = f(r); val y = File(x.parentFile, nuevo)
        if (y.exists() && !y.name.equals(x.name, ignoreCase = true)) throw IOException("ya_existe")
        if (!x.renameTo(y)) throw IOException("no_se_pudo")
        return Ruta.local(y)
    }

    override fun moverRapido(r: String, destino: String): Boolean {
        if (!Ruta.esLocal(destino)) return false
        val x = f(r); val y = f(destino)
        if (y.exists()) return false
        return x.renameTo(y)
    }

    override fun sustituir(r: String, destino: String): Boolean {
        if (!Ruta.esLocal(destino)) return false
        val y = f(destino)
        return !y.isDirectory && f(r).renameTo(y)
    }

    override fun borrar(r: String) {
        val x = f(r)
        if (!x.exists()) return
        if (x.isDirectory && !x.deleteRecursively() || x.isFile && !x.delete()) throw IOException("no_se_pudo")
    }

    override fun leer(r: String): InputStream = FileInputStream(f(r))
    override fun escribir(r: String): OutputStream = FileOutputStream(f(r))

    override fun aleatorio(r: String, escribir: Boolean): Aleatorio {
        val raf = RandomAccessFile(f(r), if (escribir) "rw" else "r")
        return object : Aleatorio {
            override val tam get() = raf.length()
            override fun leer(pos: Long, buf: ByteArray, off: Int, len: Int): Int { raf.seek(pos); return raf.read(buf, off, len) }
            override fun escribir(pos: Long, buf: ByteArray, off: Int, len: Int) { raf.seek(pos); raf.write(buf, off, len) }
            override fun recortar(t: Long) = raf.setLength(t)
            override fun close() = raf.close()
        }
    }

    override fun espacio(r: String): LongArray? = try {
        val s = android.os.StatFs(f(r).let { if (it.isDirectory) it else it.parentFile ?: it }.absolutePath)
        longArrayOf(s.availableBytes, s.totalBytes)
    } catch (_: Exception) { null }

    override fun ponerFecha(r: String, ms: Long) { try { f(r).setLastModified(ms) } catch (_: Exception) {} }
}

/** Archivos que otra app nos manda con «Compartir» → «Guardar en…» (solo se leen). */
object Compartido : Origen {
    private fun uri(r: String) = Uri.parse(r.removePrefix("uri:"))

    override fun info(r: String): Entrada {
        var nombre = "archivo"; var tam = -1L
        try {
            Origenes.ctx.contentResolver.query(uri(r), arrayOf(android.provider.OpenableColumns.DISPLAY_NAME, android.provider.OpenableColumns.SIZE), null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    c.getString(0)?.let { if (it.isNotBlank()) nombre = it }
                    if (!c.isNull(1)) tam = c.getLong(1)
                }
            }
        } catch (_: Exception) {}
        return Entrada(nombre.replace('/', '_'), r, false, tam, System.currentTimeMillis(), false)
    }

    override fun leer(r: String): InputStream = Origenes.ctx.contentResolver.openInputStream(uri(r)) ?: throw IOException("no_existe")
    override fun existe(r: String) = true
    override fun listar(r: String): List<Entrada> = throw IOException("no_carpeta")
    override fun crearCarpeta(r: String) = throw IOException("solo_lectura")
    override fun renombrar(r: String, nuevo: String): String = throw IOException("solo_lectura")
    override fun moverRapido(r: String, destino: String) = false
    override fun sustituir(r: String, destino: String) = false
    override fun borrar(r: String) {}
    override fun escribir(r: String): OutputStream = throw IOException("solo_lectura")
    override fun aleatorio(r: String, escribir: Boolean): Aleatorio = throw IOException("solo_lectura")
    override fun espacio(r: String): LongArray? = null
}
