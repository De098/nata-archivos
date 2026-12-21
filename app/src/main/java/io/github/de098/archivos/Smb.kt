package io.github.de098.archivos

import com.hierynomus.msdtyp.AccessMask
import com.hierynomus.msdtyp.FileTime
import com.hierynomus.mserref.NtStatus
import com.hierynomus.msfscc.FileAttributes
import com.hierynomus.msfscc.fileinformation.FileBasicInformation
import com.hierynomus.mssmb2.SMB2CreateDisposition
import com.hierynomus.mssmb2.SMB2CreateOptions
import com.hierynomus.mssmb2.SMB2Dialect
import com.hierynomus.mssmb2.SMB2ShareAccess
import com.hierynomus.mssmb2.SMBApiException
import com.hierynomus.security.bc.BCSecurityProvider
import com.hierynomus.smbj.SMBClient
import com.hierynomus.smbj.SmbConfig
import com.hierynomus.smbj.auth.AuthenticationContext
import com.hierynomus.smbj.connection.Connection
import com.hierynomus.smbj.session.Session
import com.hierynomus.smbj.share.DiskShare
import com.rapid7.client.dcerpc.mssrvs.ServerService
import com.rapid7.client.dcerpc.transport.SMBTransportFactories
import com.hierynomus.msfscc.FileSystemInformationClass
import com.hierynomus.msfscc.fileinformation.ShareInfo
import com.hierynomus.mssmb2.messages.SMB2QueryInfoRequest
import com.hierynomus.protocol.commons.buffer.Buffer
import com.hierynomus.protocol.commons.buffer.Endian
import java.io.FilterInputStream
import java.io.FilterOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.util.EnumSet
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * Samba (SMB 2 y 3) con smbj. Una conexión abierta por servidor guardado, que se reutiliza mientras siga viva; si se
 * cae (wifi que va y viene, servidor que se duerme…), la siguiente operación vuelve a conectar sola una vez.
 */
object Smb : Origen {

    data class Partes(val id: String, val compartida: String, val camino: String) {
        /** Camino como lo quiere Samba (con «\»). */
        val smb get() = camino.replace('/', '\\')
    }

    fun partes(r: String): Partes {
        val s = r.removePrefix("smb://")
        val id = s.substringBefore('/')
        val resto = s.substringAfter('/', "").trim('/')
        return Partes(id, resto.substringBefore('/'), resto.substringAfter('/', ""))
    }

    private class Enlace(val con: Conexion, val cliente: SMBClient, val conexion: Connection, val sesion: Session, val host: String) {
        val compartidas = ConcurrentHashMap<String, DiskShare>()
        @Volatile var listaCompartidas: List<Entrada>? = null
        fun vivo() = conexion.isConnected
        fun cerrar() {
            try { compartidas.values.forEach { try { it.close() } catch (_: Exception) {} } } catch (_: Exception) {}
            try { sesion.close() } catch (_: Exception) {}
            try { conexion.close(true) } catch (_: Exception) {}
            try { cliente.close() } catch (_: Exception) {}
        }
    }

    private val enlaces = ConcurrentHashMap<String, Enlace>()
    private val cerrojos = ConcurrentHashMap<String, Any>()

    /** Versiones de SMB que se ofrecen, de la más nueva a la más vieja. */
    fun dialectos(s: String): List<SMB2Dialect> = when (s) {
        "3" -> listOf(SMB2Dialect.SMB_3_1_1, SMB2Dialect.SMB_3_0_2, SMB2Dialect.SMB_3_0)
        "3.1.1" -> listOf(SMB2Dialect.SMB_3_1_1)
        "3.0.2" -> listOf(SMB2Dialect.SMB_3_0_2)
        "3.0" -> listOf(SMB2Dialect.SMB_3_0)
        "2.1" -> listOf(SMB2Dialect.SMB_2_1)
        "2.0.2" -> listOf(SMB2Dialect.SMB_2_0_2)
        "2" -> listOf(SMB2Dialect.SMB_2_1, SMB2Dialect.SMB_2_0_2)
        else -> listOf(SMB2Dialect.SMB_3_1_1, SMB2Dialect.SMB_3_0_2, SMB2Dialect.SMB_3_0, SMB2Dialect.SMB_2_1, SMB2Dialect.SMB_2_0_2)
    }

    fun nombreDialecto(d: SMB2Dialect?): String = when (d) {
        SMB2Dialect.SMB_3_1_1 -> "3.1.1"; SMB2Dialect.SMB_3_0_2 -> "3.0.2"; SMB2Dialect.SMB_3_0 -> "3.0"
        SMB2Dialect.SMB_2_1 -> "2.1"; SMB2Dialect.SMB_2_0_2 -> "2.0.2"; else -> "?"
    }

    private fun config(c: Conexion): SmbConfig = SmbConfig.builder()
        .withDialects(dialectos(c.smb))
        .withEncryptData(c.cifrar)
        // las cifras de BouncyCastle sin registrarlo en Java: Android trae uno recortado sin MD4 (hace falta para NTLM)
        .withSecurityProvider(BCSecurityProvider())
        // usuario y contraseña con NTLM (Kerberos necesita piezas de Java que Android no trae)
        .withAuthenticators(com.hierynomus.smbj.auth.NtlmAuthenticator.Factory())
        .withSigningRequired(false)
        .withDfsEnabled(false)
        .withTimeout(40, TimeUnit.SECONDS)
        .withSoTimeout(60, TimeUnit.SECONDS)
        .build()

    /** ¿Contesta algo en ese puerto? (rápido, antes de la conexión de verdad, que tarda mucho en rendirse) */
    fun responde(host: String, puerto: Int, ms: Int = 2500): Boolean = try {
        Socket().use { it.connect(InetSocketAddress(host, puerto), ms); true }
    } catch (_: Exception) { false }

    /**
     * Conecta y entra con el usuario. clave = la contraseña en claro (al probar desde el formulario); si es null se usa
     * la guardada. Lanza IOException con la clave del error para la página.
     */
    private fun conectar(c: Conexion, clave: String? = null): Enlace {
        val ultimo = Conexiones.ultimoHost(Origenes.ctx, c.id)
        val hosts = c.hosts().sortedBy { if (it == ultimo) 0 else 1 }
        if (hosts.isEmpty()) throw IOException("falta_host")
        val host = hosts.firstOrNull { responde(it, c.puerto) } ?: throw IOException("no_responde")
        val cliente = SMBClient(config(c))
        try {
            val conexion = try { cliente.connect(host, c.puerto) } catch (e: Exception) { throw IOException(clave(e, "no_responde"), e) }
            val auth = when {
                c.invitado -> AuthenticationContext.guest()
                c.usuario.isBlank() -> AuthenticationContext.anonymous()
                else -> AuthenticationContext(c.usuario, (clave ?: Cifra.descifrar(c.claveCifrada)).toCharArray(), c.dominio.ifBlank { null })
            }
            val sesion = try { conexion.authenticate(auth) } catch (e: Exception) { try { conexion.close(true) } catch (_: Exception) {}; throw IOException(clave(e, "clave_mal"), e) }
            if (c.id.isNotEmpty()) Conexiones.ponerUltimoHost(Origenes.ctx, c.id, host)
            return Enlace(c, cliente, conexion, sesion, host)
        } catch (e: Exception) {
            try { cliente.close() } catch (_: Exception) {}
            throw e
        }
    }

    private fun enlace(id: String): Enlace {
        enlaces[id]?.let { if (it.vivo()) return it }
        synchronized(cerrojos.getOrPut(id) { Any() }) {
            enlaces[id]?.let { if (it.vivo()) return it else { enlaces.remove(id); it.cerrar() } }
            val c = Conexiones.buscar(Origenes.ctx, id) ?: throw IOException("sin_conexion")
            return conectar(c).also { enlaces[id] = it }
        }
    }

    /** Cierra la conexión (al cambiar o borrar el servidor, o con «Desconectar»). */
    fun cerrar(id: String) { enlaces.remove(id)?.cerrar() }
    fun cerrarTodo() { enlaces.keys.toList().forEach { cerrar(it) } }
    fun conectado(id: String) = enlaces[id]?.vivo() == true

    /** Datos de la conexión abierta, para «Información del servidor». */
    fun estado(id: String): org.json.JSONObject? {
        val e = enlaces[id]?.takeIf { it.vivo() } ?: return null
        val cc = e.conexion.connectionContext
        val o = org.json.JSONObject().put("host", e.host).put("smb", nombreDialecto(e.conexion.negotiatedProtocol?.dialect))
        try { o.put("cifrado", e.sesion.shouldEncryptData()) } catch (_: Exception) {}
        try { o.put("firma", e.sesion.isSigningRequired) } catch (_: Exception) {}
        try { o.put("invitado", e.sesion.isGuest || e.sesion.isAnonymous) } catch (_: Exception) {}
        try { cc.serverName?.let { o.put("servidor", it) } } catch (_: Exception) {}
        return o
    }

    /** «Probar» del formulario: conecta con lo escrito (sin guardar), mira la versión y las carpetas compartidas. */
    fun probar(c: Conexion, clave: String?): org.json.JSONObject {
        val e = conectar(c, clave)
        try {
            val o = org.json.JSONObject().put("host", e.host).put("smb", nombreDialecto(e.conexion.negotiatedProtocol?.dialect))
            try { o.put("cifrado", e.sesion.shouldEncryptData()) } catch (_: Exception) {}
            val a = org.json.JSONArray()
            try { compartidasDe(e).forEach { a.put(it.nombre) } } catch (_: Exception) {}
            return o.put("compartidas", a)
        } finally { e.cerrar() }
    }

    private fun compartidasDe(e: Enlace): List<Entrada> {
        val t = SMBTransportFactories.SRVSVC.getTransport(e.sesion)
        return ServerService(t).shares1
            .filter { (it.type and 0xFFFF) == 0 }   // solo carpetas de disco (fuera impresoras y la IPC$)
            .map { Entrada(it.netName, "smb://${e.con.id}/${it.netName}", true, 0, 0, it.netName.endsWith("$")) }
            .sortedBy { it.nombre.lowercase() }
    }

    private fun compartida(e: Enlace, nombre: String): DiskShare {
        e.compartidas[nombre]?.let { if (it.isConnected) return it }
        val s = try { e.sesion.connectShare(nombre) } catch (x: Exception) { throw IOException(clave(x, "no_compartida"), x) }
        if (s !is DiskShare) { try { s.close() } catch (_: Exception) {}; throw IOException("no_compartida") }
        e.compartidas[nombre] = s
        return s
    }

    /** Hace f con la compartida de esa ruta; si la conexión se había caído, reconecta y lo intenta otra vez. */
    private fun <T> con(r: String, f: (DiskShare, Partes) -> T): T {
        val p = partes(r)
        if (p.compartida.isEmpty()) throw IOException("no_carpeta")
        var primera = true
        while (true) {
            val e = enlace(p.id)
            try {
                return f(compartida(e, p.compartida), p)
            } catch (x: Exception) {
                val caida = x !is SMBApiException && x !is IOException || !e.vivo() ||
                    (x is SMBApiException && (x.status == NtStatus.STATUS_NETWORK_NAME_DELETED || x.status == NtStatus.STATUS_USER_SESSION_DELETED))
                if (primera && caida) { primera = false; cerrar(p.id); continue }
                throw if (x is IOException && x.message?.all { it.isLetter() || it == '_' } == true) x else IOException(clave(x, "error"), x)
            }
        }
    }

    /** Traduce un error de Samba o de red a una clave de texto de la página. */
    fun clave(x: Throwable, porDefecto: String): String {
        var t: Throwable? = x
        while (t != null) {
            if (t is SMBApiException) return when (t.status) {
                NtStatus.STATUS_OBJECT_NAME_NOT_FOUND, NtStatus.STATUS_OBJECT_PATH_NOT_FOUND, NtStatus.STATUS_DELETE_PENDING -> "no_existe"
                NtStatus.STATUS_ACCESS_DENIED -> "sin_permiso"
                NtStatus.STATUS_OBJECT_NAME_COLLISION -> "ya_existe"
                NtStatus.STATUS_LOGON_FAILURE -> "clave_mal"
                NtStatus.STATUS_ACCOUNT_DISABLED, NtStatus.STATUS_PASSWORD_EXPIRED -> "cuenta_mal"
                NtStatus.STATUS_BAD_NETWORK_NAME -> "no_compartida"
                NtStatus.STATUS_DISK_FULL -> "lleno"
                NtStatus.STATUS_SHARING_VIOLATION -> "en_uso"
                NtStatus.STATUS_DIRECTORY_NOT_EMPTY -> "no_vacia"
                NtStatus.STATUS_OBJECT_NAME_INVALID -> "nombre_mal"
                NtStatus.STATUS_NOT_SUPPORTED -> "no_soportado"
                else -> porDefecto
            }
            if (t is java.net.UnknownHostException) return "host_mal"
            if (t is java.net.ConnectException || t is java.net.SocketTimeoutException || t is java.net.NoRouteToHostException) return "no_responde"
            val m = t.message ?: ""
            if (m.contains("dialect", ignoreCase = true)) return "version_smb"
            if (m.contains("encrypt", ignoreCase = true)) return "sin_cifrado"
            t = t.cause
        }
        return porDefecto
    }

    private fun entrada(r: String, nombre: String, atrib: Long, tam: Long, fecha: Long): Entrada {
        val carpeta = atrib and FileAttributes.FILE_ATTRIBUTE_DIRECTORY.value != 0L
        val oculto = nombre.startsWith(".") || atrib and FileAttributes.FILE_ATTRIBUTE_HIDDEN.value != 0L
        return Entrada(nombre, r, carpeta, if (carpeta) 0 else tam, fecha, oculto)
    }

    override fun listar(r: String): List<Entrada> {
        val p = partes(r)
        if (p.compartida.isEmpty()) {
            val e = enlace(p.id)
            e.listaCompartidas?.let { return it }
            val l = try { compartidasDe(e) } catch (_: Exception) {
                // sin permiso para pedir la lista: al menos la compartida apuntada en el servidor
                if (e.con.compartida.isNotEmpty()) listOf(Entrada(e.con.compartida, "smb://${p.id}/${e.con.compartida}", true, 0, 0, false))
                else throw IOException("sin_lista")
            }
            e.listaCompartidas = l
            return l
        }
        return con(r) { s, q ->
            s.list(q.smb).filter { it.fileName != "." && it.fileName != ".." }.map {
                entrada(Ruta.hijo(r, it.fileName), it.fileName, it.fileAttributes, it.endOfFile, it.lastWriteTime.toEpochMillis())
            }
        }
    }

    override fun info(r: String): Entrada {
        val p = partes(r)
        if (p.camino.isEmpty()) return Entrada(p.compartida, r, true, 0, 0, false)
        return con(r) { s, q ->
            val i = s.getFileInformation(q.smb)
            entrada(r, Ruta.nombre(r), i.basicInformation.fileAttributes, i.standardInformation.endOfFile, i.basicInformation.lastWriteTime.toEpochMillis())
        }
    }

    override fun existe(r: String): Boolean {
        val p = partes(r)
        if (p.camino.isEmpty()) return true
        return con(r) { s, q -> s.fileExists(q.smb) || s.folderExists(q.smb) }
    }

    override fun crearCarpeta(r: String) = con(r) { s, q -> s.mkdir(q.smb) }

    override fun renombrar(r: String, nuevo: String): String {
        val dest = Ruta.hijo(Ruta.padre(r) ?: throw IOException("no_se_pudo"), nuevo)
        con(r) { s, q ->
            s.open(q.smb, EnumSet.of(AccessMask.DELETE, AccessMask.FILE_READ_ATTRIBUTES), null, SMB2ShareAccess.ALL,
                SMB2CreateDisposition.FILE_OPEN, null).use { it.rename(partes(dest).smb, false) }
        }
        return dest
    }

    override fun moverRapido(r: String, destino: String) = cambiarSitio(r, destino, false)
    override fun sustituir(r: String, destino: String) = cambiarSitio(r, destino, true)

    private fun cambiarSitio(r: String, destino: String, encima: Boolean): Boolean {
        if (!Ruta.esSmb(destino)) return false
        val a = partes(r); val b = partes(destino)
        if (a.id != b.id || a.compartida != b.compartida || a.camino.isEmpty() || b.camino.isEmpty()) return false
        return try {
            con(r) { s, q ->
                s.open(q.smb, EnumSet.of(AccessMask.DELETE, AccessMask.FILE_READ_ATTRIBUTES), null, SMB2ShareAccess.ALL,
                    SMB2CreateDisposition.FILE_OPEN, null).use { it.rename(b.smb, encima) }
            }
            true
        } catch (_: Exception) { false }
    }

    override fun borrar(r: String) {
        con(r) { s, q ->
            if (s.folderExists(q.smb)) s.rmdir(q.smb, true) else if (s.fileExists(q.smb)) s.rm(q.smb)
        }
    }

    private fun abrirArchivo(s: DiskShare, camino: String, escribir: Boolean, crear: Boolean): com.hierynomus.smbj.share.File =
        s.openFile(camino,
            if (escribir) EnumSet.of(AccessMask.GENERIC_READ, AccessMask.GENERIC_WRITE) else EnumSet.of(AccessMask.GENERIC_READ),
            EnumSet.of(FileAttributes.FILE_ATTRIBUTE_NORMAL),
            if (escribir) EnumSet.of(SMB2ShareAccess.FILE_SHARE_READ) else SMB2ShareAccess.ALL,
            if (crear) SMB2CreateDisposition.FILE_OVERWRITE_IF else SMB2CreateDisposition.FILE_OPEN,
            EnumSet.of(SMB2CreateOptions.FILE_NON_DIRECTORY_FILE))

    override fun leer(r: String): InputStream = con(r) { s, q ->
        val f = abrirArchivo(s, q.smb, escribir = false, crear = false)
        object : FilterInputStream(f.inputStream) {
            override fun close() { try { super.close() } finally { try { f.close() } catch (_: Exception) {} } }
        }
    }

    override fun escribir(r: String): OutputStream = con(r) { s, q ->
        val f = abrirArchivo(s, q.smb, escribir = true, crear = true)
        object : FilterOutputStream(f.outputStream) {
            // FilterOutputStream escribe byte a byte: aquí se pasa el trozo entero
            override fun write(b: ByteArray, off: Int, len: Int) = out.write(b, off, len)
            override fun close() { try { super.close() } finally { try { f.close() } catch (_: Exception) {} } }
        }
    }

    override fun aleatorio(r: String, escribir: Boolean): Aleatorio = con(r) { s, q ->
        val f = abrirArchivo(s, q.smb, escribir, crear = false)
        object : Aleatorio {
            override val tam: Long get() = f.fileInformation.standardInformation.endOfFile
            override fun leer(pos: Long, buf: ByteArray, off: Int, len: Int): Int = f.read(buf, pos, off, len)
            override fun escribir(pos: Long, buf: ByteArray, off: Int, len: Int) { f.write(buf, pos, off, len) }
            override fun recortar(t: Long) = f.setLength(t)
            override fun close() { try { f.close() } catch (_: Exception) {} }
        }
    }

    /** Copia dentro de la misma compartida sin pasar por el móvil (lo hace el servidor). false = no se pudo así. */
    fun copiaEnServidor(de: String, a: String): Boolean {
        val x = partes(de); val y = partes(a)
        if (x.id != y.id || x.compartida != y.compartida) return false
        return try {
            con(de) { s, _ ->
                abrirArchivo(s, x.smb, escribir = false, crear = false).use { o ->
                    abrirArchivo(s, y.smb, escribir = true, crear = true).use { d -> o.remoteCopyTo(d) }
                }
            }
            true
        } catch (_: Exception) {
            try { borrar(a) } catch (_: Exception) {}
            false
        }
    }

    /** Espacio del disco donde está esa carpeta (Samba lo da por carpeta: una compartida puede tener discos montados dentro). */
    override fun espacio(r: String): LongArray? = try {
        con(r) { s, q ->
            if (q.camino.isEmpty()) s.shareInformation.let { longArrayOf(it.callerFreeSpace, it.totalSpace) }
            else s.openDirectory(q.smb, EnumSet.of(AccessMask.FILE_READ_ATTRIBUTES), null, SMB2ShareAccess.ALL,
                SMB2CreateDisposition.FILE_OPEN, null).use { d ->
                val b = s.queryInfo(d.fileId, SMB2QueryInfoRequest.SMB2QueryInfoType.SMB2_0_INFO_FILESYSTEM, null, null,
                    FileSystemInformationClass.FileFsFullSizeInformation).outputBuffer
                ShareInfo.parseFsFullSizeInformation(Buffer.PlainBuffer(b, Endian.LE)).let { longArrayOf(it.callerFreeSpace, it.totalSpace) }
            }
        }
    } catch (_: Exception) { null }

    /** Nombre del volumen de una compartida («volume =» en Samba); vacío si no tiene o es el de la compartida. */
    fun etiqueta(r: String): String = try {
        con(r) { s, q ->
            s.openDirectory("", EnumSet.of(AccessMask.FILE_READ_ATTRIBUTES), null, SMB2ShareAccess.ALL,
                SMB2CreateDisposition.FILE_OPEN, null).use { d ->
                val b = s.queryInfo(d.fileId, SMB2QueryInfoRequest.SMB2QueryInfoType.SMB2_0_INFO_FILESYSTEM, null, null,
                    FileSystemInformationClass.FileFsVolumeInformation).outputBuffer
                // FileFsVolumeInformation: fecha (8), serie (4), largo de la etiqueta (4), objetos (1), reservado (1), etiqueta UTF-16
                if (b.size < 18) "" else {
                    val largo = (b[12].toInt() and 0xff) or ((b[13].toInt() and 0xff) shl 8) or
                        ((b[14].toInt() and 0xff) shl 16) or ((b[15].toInt() and 0xff) shl 24)
                    val e = String(b, 18, largo.coerceIn(0, b.size - 18), Charsets.UTF_16LE).trim()
                    if (e.equals(q.compartida, ignoreCase = true)) "" else e
                }
            }
        }
    } catch (_: Exception) { "" }

    override fun ponerFecha(r: String, ms: Long) {
        try {
            con(r) { s, q ->
                s.setFileInformation(q.smb, FileBasicInformation(FileBasicInformation.DONT_SET, FileBasicInformation.DONT_SET,
                    FileTime.ofEpochMillis(ms), FileBasicInformation.DONT_SET, 0L))
            }
        } catch (_: Exception) {}
    }
}
