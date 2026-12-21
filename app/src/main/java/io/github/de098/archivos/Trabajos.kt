package io.github.de098.archivos

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import org.json.JSONArray
import org.json.JSONObject
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.nio.charset.Charset
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/**
 * Copiar, mover, borrar (a la papelera o del todo), recuperar, comprimir, extraer y sincronizar, de uno en uno y en
 * segundo plano (servicio con aviso fijo y barra de progreso; en Android 16+, también en la barra de arriba).
 * Mientras dura, el móvil no se duerme ni apaga el wifi (si no, las copias largas a Samba se cortan).
 */
class Trabajo(val id: Int, val tipo: String, val origenes: List<String>, val destino: String) {
    @Volatile var estado = "espera"          // espera, marcha, pregunta, hecho, error, cancelado
    @Volatile var hechos = 0L
    @Volatile var total = 0L
    @Volatile var archivos = 0
    @Volatile var archivosTotal = 0
    @Volatile var actual = ""
    @Volatile var error = ""
    @Volatile var errorNombre = ""
    @Volatile var saltados = 0
    @Volatile var cancelar = false
    @Volatile var pregunta = ""              // nombre del archivo que ya existe, mientras se espera respuesta
    @Volatile var politica = ""              // «hacer lo mismo con todos»: reemplazar, saltar o ambos
    @Volatile var inicio = 0L
    @Volatile var fin = 0L
    @Volatile var resultado = ""             // ruta del zip o carpeta creada (para abrirla al acabar)
    @Volatile var nombrePrimero: String? = null   // el nombre a enseñar si la ruta no lo dice (papelera, sincronizar)
    val respuestas = LinkedBlockingQueue<Pair<String, Boolean>>()

    fun json(): JSONObject = JSONObject().put("id", id).put("tipo", tipo).put("estado", estado).put("hechos", hechos)
        .put("total", total).put("archivos", archivos).put("archivosTotal", archivosTotal).put("actual", actual)
        .put("error", error).put("errorNombre", errorNombre).put("saltados", saltados).put("pregunta", pregunta)
        .put("destino", destino).put("inicio", inicio).put("fin", fin).put("n", origenes.size)
        .put("primero", nombrePrimero ?: origenes.firstOrNull()?.let { Ruta.nombre(it) } ?: "").put("resultado", resultado)

    fun activo() = estado == "espera" || estado == "marcha" || estado == "pregunta"
}

class Cancelado : Exception()

object Trabajos {
    val lista = CopyOnWriteArrayList<Trabajo>()
    private val siguiente = AtomicInteger(1)
    /** La página quiere saber de los cambios (la pone MainActivity mientras está abierta). */
    @Volatile var oyente: (() -> Unit)? = null
    @Volatile private var ultimoAviso = 0L

    fun nuevo(c: Context, tipo: String, origenes: List<String>, destino: String, nombre: String? = null): Trabajo {
        val t = Trabajo(siguiente.getAndIncrement(), tipo, origenes, destino)
        t.nombrePrimero = nombre
        lista.add(t)
        // los terminados hace rato se quitan de la lista
        val ahora = System.currentTimeMillis()
        lista.removeAll { !it.activo() && it.fin in 1 until ahora - 30 * 60_000L }
        c.startForegroundService(Intent(c, ServicioTrabajos::class.java))
        avisar(true)
        return t
    }

    fun cancelar(id: Int) {
        lista.firstOrNull { it.id == id }?.let {
            it.cancelar = true; it.respuestas.offer("saltar" to false)
            // si aún estaba en cola, se queda cancelado ya (antes seguía «esperando turno» hasta que le tocaba)
            synchronized(it) { if (it.estado == "espera") { it.estado = "cancelado"; it.fin = System.currentTimeMillis() } }
        }
        avisar(true)
    }

    fun responder(id: Int, que: String, todos: Boolean) { lista.firstOrNull { it.id == id }?.respuestas?.offer(que to todos) }

    fun quitarTerminados() { lista.removeAll { !it.activo() }; avisar(true) }

    fun json(): String { val a = JSONArray(); lista.forEach { a.put(it.json()) }; return a.toString() }

    fun avisar(ya: Boolean = false) {
        val ahora = System.currentTimeMillis()
        if (!ya && ahora - ultimoAviso < 300) return
        ultimoAviso = ahora
        try { oyente?.invoke() } catch (_: Exception) {}
        ServicioTrabajos.actual?.pintar()
    }

    // ---------- el trabajo en sí ----------

    fun hacer(c: Context, t: Trabajo) {
        synchronized(t) {
            if (t.cancelar || t.estado != "espera") { if (t.estado == "espera") t.estado = "cancelado"; t.fin = System.currentTimeMillis(); avisar(true); return }
            t.estado = "marcha"; t.inicio = System.currentTimeMillis()
        }
        avisar(true)
        try {
            when (t.tipo) {
                "copiar", "mover" -> copiar(t, t.tipo == "mover")
                "borrar" -> borrar(t, papelera = true)
                "eliminar" -> borrar(t, papelera = false)
                "recuperar" -> recuperar(t)
                "vaciar" -> vaciar(t)
                "comprimir" -> comprimir(t)
                "extraer" -> extraer(t)
                "sincro" -> sincro(c, t)
            }
            t.estado = if (t.cancelar) "cancelado" else "hecho"
        } catch (_: Cancelado) {
            t.estado = "cancelado"
        } catch (e: Exception) {
            t.estado = "error"
            t.error = e.message?.takeIf { m -> m.all { it.isLetter() || it == '_' } } ?: Smb.clave(e, "error")
        }
        t.pregunta = ""; t.fin = System.currentTimeMillis()
        avisar(true)
    }

    private fun parar(t: Trabajo) { if (t.cancelar) throw Cancelado() }

    /** Cuenta archivos y bytes de lo que hay que copiar (para la barra). */
    private fun contar(t: Trabajo, e: Entrada) {
        parar(t)
        if (e.carpeta) {
            t.actual = e.nombre; avisar()
            for (h in Origenes.de(e.ruta).listar(e.ruta)) contar(t, h)
        } else { t.archivosTotal++; t.total += maxOf(0L, e.tam) }
    }

    /** «foto.jpg» → «foto (1).jpg», «foto (2).jpg»… el primero que no exista. */
    fun nombreLibre(carpeta: String, nombre: String): String {
        val o = Origenes.de(carpeta)
        val punto = nombre.lastIndexOf('.').let { if (it <= 0) nombre.length else it }
        val base = nombre.substring(0, punto); val ext = nombre.substring(punto)
        var i = 1
        while (true) {
            val r = Ruta.hijo(carpeta, "$base ($i)$ext")
            if (!o.existe(r)) return r
            i++
        }
    }

    /** Ya existe: pregunta a la página (o usa la respuesta de «con todos»). Devuelve reemplazar, saltar o ambos. */
    private fun decidir(t: Trabajo, nombre: String): String {
        if (t.politica.isNotEmpty()) return t.politica
        t.respuestas.clear()
        t.pregunta = nombre; t.estado = "pregunta"; avisar(true)
        var r: Pair<String, Boolean>? = null
        while (r == null) { parar(t); r = t.respuestas.poll(500, TimeUnit.MILLISECONDS) }
        parar(t)
        t.pregunta = ""; t.estado = "marcha"
        if (r.second) t.politica = r.first
        avisar(true)
        return r.first
    }

    private fun copiar(t: Trabajo, mover: Boolean) {
        val entradas = t.origenes.map { Origenes.de(it).info(it) }
        for (e in entradas) {
            if (e.carpeta && Ruta.dentro(e.ruta, t.destino)) throw IOException("dentro_de_si")
        }
        // mover dentro del mismo sitio no necesita contar: es cambiar el nombre
        for (e in entradas) contar(t, e)
        for (e in entradas) {
            parar(t)
            var dst = Ruta.hijo(t.destino, e.nombre)
            if (dst == e.ruta) {
                if (mover) { t.hechos += e.tam; t.archivos++; continue }
                dst = nombreLibre(t.destino, e.nombre)      // pegar en la misma carpeta: «nombre (1)»
            }
            copiarUno(t, e, dst, mover)
        }
        t.resultado = t.destino
    }

    /** true si se copió entero (para saber si se puede borrar el original al mover). */
    private fun copiarUno(t: Trabajo, e: Entrada, dstIn: String, mover: Boolean): Boolean {
        parar(t)
        var dst = dstIn
        val od = Origenes.de(dst); val oo = Origenes.de(e.ruta)
        t.actual = e.nombre
        val existe = od.existe(dst)
        var reemplazar = false
        if (existe) {
            val destinoEsCarpeta = try { od.info(dst).carpeta } catch (_: Exception) { false }
            // un archivo y una carpeta con el mismo nombre: se quedan los dos (reemplazar borraría la carpeta entera)
            if (e.carpeta != destinoEsCarpeta) dst = nombreLibre(Ruta.padre(dst)!!, e.nombre)
            else if (!e.carpeta) {
                when (decidir(t, e.nombre)) {
                    "saltar" -> { t.saltados++; saltarCuenta(t, e); return false }
                    "ambos" -> dst = nombreLibre(Ruta.padre(dst)!!, e.nombre)
                    else -> reemplazar = true      // el que hay no se toca hasta tener el nuevo entero
                }
            }
        }
        // mover en el mismo disco o la misma compartida: al momento
        if (mover && (if (reemplazar) oo.sustituir(e.ruta, dst) else !(e.carpeta && existe && od.existe(dst)) && oo.moverRapido(e.ruta, dst))) {
            saltarCuenta(t, e, contarComoHecho = true); return true
        }
        if (e.carpeta) {
            if (!od.existe(dst)) od.crearCarpeta(dst)
            var todo = true
            for (h in oo.listar(e.ruta)) if (!copiarUno(t, h, Ruta.hijo(dst, h.nombre), mover)) todo = false
            // solo si ha quedado vacía: lo que haya llegado mientras tanto (una foto recién hecha) no se ha copiado
            if (mover && todo && oo.listar(e.ruta).isEmpty()) oo.borrar(e.ruta)
            return todo
        }
        // archivo
        val salida = if (reemplazar) Ruta.provisional(dst) else dst
        if (!mover && Ruta.esSmb(e.ruta) && Ruta.esSmb(dst) && e.tam > 1_000_000 && Smb.copiaEnServidor(e.ruta, salida)) {
            t.hechos += e.tam
        } else {
            val antes = t.hechos
            try {
                oo.leer(e.ruta).use { i -> od.escribir(salida).use { o ->
                    val b = ByteArray(1 shl 20)
                    while (true) {
                        parar(t)
                        val n = i.read(b); if (n < 0) break
                        o.write(b, 0, n); t.hechos += n; avisar()
                    }
                } }
            } catch (x: Exception) {
                try { od.borrar(salida) } catch (_: Exception) {}      // nada de archivos a medias
                if (x is Cancelado) throw x
                t.errorNombre = e.nombre
                throw x
            }
            // si el tamaño cambió por el camino, la barra no se pasa
            if (e.tam >= 0) t.hechos = antes + e.tam
        }
        if (e.fecha > 0) od.ponerFecha(salida, e.fecha)
        if (reemplazar && !od.sustituir(salida, dst)) {
            try { od.borrar(salida) } catch (_: Exception) {}
            t.errorNombre = e.nombre
            throw IOException("no_se_pudo")
        }
        t.archivos++
        if (mover) oo.borrar(e.ruta)
        return true
    }

    /** Lo saltado (o movido al momento) cuenta en la barra como hecho. */
    private fun saltarCuenta(t: Trabajo, e: Entrada, contarComoHecho: Boolean = true) {
        if (!contarComoHecho) return
        if (!e.carpeta) { t.hechos += maxOf(0L, e.tam); t.archivos++; return }
        try { for (h in Origenes.de(e.ruta).listar(e.ruta)) saltarCuenta(t, h) } catch (_: Exception) {}
    }

    /** papelera = mandarlo a la papelera (si se puede); si no, o si ya está en una papelera, se borra del todo. */
    private fun borrar(t: Trabajo, papelera: Boolean) {
        t.archivosTotal = t.origenes.size
        val raices = mutableSetOf<String>()
        for (r in t.origenes) {
            parar(t)
            t.actual = Ruta.nombre(r); avisar()
            when {
                Papelera.esDePapelera(r) && Ruta.nombre(Ruta.padre(r) ?: "") == Papelera.CARPETA -> Papelera.borrarDelTodo(r)
                papelera && !Papelera.esDePapelera(r) && Papelera.raiz(r) != null -> {
                    try { raices.add(Papelera.mandar(r)) } catch (x: Exception) { t.errorNombre = t.actual; throw x }
                }
                else -> Origenes.de(r).borrar(r)
            }
            t.archivos++
        }
        // de paso, lo que lleve más de 30 días en esas papeleras se borra ya
        for (x in raices) try { Papelera.listar(x) } catch (_: Exception) {}
    }

    private fun recuperar(t: Trabajo) {
        t.archivosTotal = t.origenes.size
        var ultimo = ""
        for (r in t.origenes) {
            parar(t)
            t.actual = t.nombrePrimero ?: ""; avisar()
            ultimo = Papelera.recuperar(r)
            t.archivos++
        }
        t.resultado = Ruta.padre(ultimo) ?: ""
    }

    private fun vaciar(t: Trabajo) {
        for (raiz in t.origenes) Papelera.vaciar(raiz) { n -> parar(t); t.actual = n; t.archivos++; avisar() }
    }

    /** Sincronizar (a mano): origenes = [id de la sincronización]. */
    private fun sincro(c: Context, t: Trabajo) {
        val n = Sincro.ejecutar(c, t.origenes.first(), { actual, hechos, total, archivos, archivosTotal ->
            t.actual = actual; t.hechos = hechos; t.total = total; t.archivos = archivos; t.archivosTotal = archivosTotal; avisar()
        }, { t.cancelar })
        t.archivos = n
        t.resultado = t.destino
    }

    // ---------- ZIP ----------

    private class Contador(i: InputStream, val t: Trabajo) : FilterInputStream(i) {
        override fun read(): Int = super.read().also { if (it >= 0) t.hechos++ }
        override fun read(b: ByteArray, off: Int, len: Int): Int = super.read(b, off, len).also { if (it > 0) { t.hechos += it; avisar() } }
    }

    /** Extrae un .zip en una carpeta nueva con su nombre, dentro de destino. */
    private fun extraer(t: Trabajo) {
        val zip = t.origenes.first()
        val oz = Origenes.de(zip)
        val e = oz.info(zip)
        t.total = e.tam; t.archivosTotal = 0
        val base = e.nombre.substringBeforeLast('.').ifBlank { e.nombre }
        val od = Origenes.de(t.destino)
        var carpeta = Ruta.hijo(t.destino, base)
        if (od.existe(carpeta)) carpeta = nombreLibre(t.destino, base)
        od.crearCarpeta(carpeta)
        t.resultado = carpeta
        try {
            extraerCon(t, zip, carpeta, Charsets.UTF_8)
        } catch (x: IllegalArgumentException) {
            // nombres que no son UTF-8 (zip hechos en Windows antiguos): otra vez con la tabla de MS-DOS
            od.borrar(carpeta); od.crearCarpeta(carpeta); t.hechos = 0; t.archivos = 0
            extraerCon(t, zip, carpeta, Charset.forName("IBM437"))
        } catch (x: Exception) {
            if (x is Cancelado) try { od.borrar(carpeta) } catch (_: Exception) {}
            throw x
        }
    }

    private fun extraerCon(t: Trabajo, zip: String, carpeta: String, cs: Charset) {
        val od = Origenes.de(carpeta)
        ZipInputStream(Contador(Origenes.de(zip).leer(zip).buffered(1 shl 16), t), cs).use { z ->
            val b = ByteArray(1 shl 16)
            while (true) {
                parar(t)
                val en: ZipEntry = z.nextEntry ?: break
                // nada de «../» ni rutas absolutas: todo se queda dentro de la carpeta
                val trozos = en.name.replace('\\', '/').split('/').filter { it.isNotEmpty() && it != "." && it != ".." }
                    .map { n -> n.map { if (it in ":*?\"<>|" || it < ' ') '_' else it }.joinToString("") }
                if (trozos.isEmpty()) continue
                var r = carpeta
                for ((i, n) in trozos.withIndex()) {
                    r = Ruta.hijo(r, n)
                    val ultimo = i == trozos.size - 1
                    if ((!ultimo || en.isDirectory) && !od.existe(r)) od.crearCarpeta(r)
                }
                if (en.isDirectory) continue
                t.actual = trozos.last()
                od.escribir(r).use { o -> while (true) { val n = z.read(b); if (n < 0) break; o.write(b, 0, n); parar(t) } }
                if (en.time > 0) od.ponerFecha(r, en.time)
                t.archivos++
            }
        }
    }

    /** Comprime lo elegido en destino (la ruta del .zip ya viene decidida). */
    private fun comprimir(t: Trabajo) {
        val entradas = t.origenes.map { Origenes.de(it).info(it) }
        for (e in entradas) contar(t, e)
        val od = Origenes.de(t.destino)
        try {
            ZipOutputStream(od.escribir(t.destino).buffered(1 shl 16)).use { z ->
                val b = ByteArray(1 shl 16)
                fun meter(e: Entrada, dentro: String) {
                    parar(t)
                    val nombre = if (dentro.isEmpty()) e.nombre else "$dentro/${e.nombre}"
                    if (e.carpeta) {
                        z.putNextEntry(ZipEntry("$nombre/").apply { if (e.fecha > 0) time = e.fecha }); z.closeEntry()
                        for (h in Origenes.de(e.ruta).listar(e.ruta)) meter(h, nombre)
                        return
                    }
                    t.actual = e.nombre; avisar()
                    z.putNextEntry(ZipEntry(nombre).apply { if (e.fecha > 0) time = e.fecha })
                    Origenes.de(e.ruta).leer(e.ruta).use { i -> while (true) { parar(t); val n = i.read(b); if (n < 0) break; z.write(b, 0, n); t.hechos += n; avisar() } }
                    z.closeEntry(); t.archivos++
                }
                for (e in entradas) meter(e, "")
            }
            t.resultado = t.destino
        } catch (x: Exception) {
            try { od.borrar(t.destino) } catch (_: Exception) {}
            throw x
        }
    }
}

/** El servicio en primer plano que va haciendo la cola de trabajos. */
class ServicioTrabajos : Service() {
    companion object {
        @Volatile var actual: ServicioTrabajos? = null
        const val CANAL = "trabajos"
        const val CANAL_FIN = "terminados"
        const val AVISO = 1
        const val CANCELAR = "cancelar"
        /** La app está a la vista: no hace falta el aviso de «terminado». */
        @Volatile var appALaVista = false
        /** Un solo aviso de «terminado» para copias y sincronizaciones: el nuevo sustituye al anterior. */
        const val AVISO_FIN = 2

        private fun abrir(c: Context): PendingIntent = PendingIntent.getActivity(c, 0,
            Intent(c, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP), PendingIntent.FLAG_IMMUTABLE)

        private fun canales(c: Context) {
            val nm = c.getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(NotificationChannel(CANAL, c.getString(R.string.ch_trabajos), NotificationManager.IMPORTANCE_LOW))
            nm.createNotificationChannel(NotificationChannel(CANAL_FIN, c.getString(R.string.ch_terminados), NotificationManager.IMPORTANCE_DEFAULT))
        }

        /**
         * El aviso de progreso, el mismo para copiar/mover/borrar… y para la sincronización automática.
         * pct de 0 a 100, o -1 si aún no se sabe. En Android 16+ sale como «actualización en directo» (pastilla con el % arriba).
         */
        fun avisoProgreso(c: Context, titulo: String, texto: String?, pct: Int, cancelar: PendingIntent?): Notification {
            canales(c)
            val b = Notification.Builder(c, CANAL).setSmallIcon(R.drawable.ic_aviso).setOngoing(true).setOnlyAlertOnce(true)
                .setContentIntent(abrir(c)).setCategory(Notification.CATEGORY_PROGRESS).setContentTitle(titulo)
            if (!texto.isNullOrEmpty()) b.setContentText(texto)
            if (pct >= 0) b.setProgress(100, pct, false) else b.setProgress(0, 0, true)
            if (Build.VERSION.SDK_INT >= 36) {
                b.addExtras(android.os.Bundle().apply { putBoolean("android.requestPromotedOngoing", true) })
                b.setStyle(Notification.ProgressStyle().setStyledByProgress(true).setProgressIndeterminate(pct < 0).setProgress(maxOf(0, pct)))
                if (pct >= 0) b.setShortCriticalText("$pct %")
            }
            if (cancelar != null) b.addAction(Notification.Action.Builder(null, c.getString(R.string.cancelar), cancelar).build())
            return b.build()
        }

        /** El aviso de «terminado», también común a copias y sincronizaciones. */
        fun avisoTerminado(c: Context, titulo: String, texto: String) {
            canales(c)
            val n = Notification.Builder(c, CANAL_FIN).setSmallIcon(R.drawable.ic_aviso).setAutoCancel(true)
                .setContentTitle(titulo).setContentText(texto).setContentIntent(abrir(c)).build()
            try { c.getSystemService(NotificationManager::class.java).notify(AVISO_FIN, n) } catch (_: Exception) {}
        }
    }

    @Volatile private var hilo: Thread? = null
    @Volatile private var ultimoPintado = 0L

    override fun onBind(i: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        actual = this
        Origenes.ctx = applicationContext
        canales(this)
    }

    /** El último arranque pedido: al acabar, el servicio solo se para si no ha llegado otro después. */
    @Volatile private var ultimoArranque = 0
    private val turno = Any()

    override fun onStartCommand(i: Intent?, flags: Int, startId: Int): Int {
        if (i?.action == CANCELAR) Trabajos.cancelar(i.getIntExtra("id", -1))
        val n = aviso()
        if (Build.VERSION.SDK_INT >= 29) startForeground(AVISO, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC) else startForeground(AVISO, n)
        // a la vez que el hilo decide si ha terminado: antes, un trabajo que llegaba justo en ese momento se quedaba
        // «en espera» para siempre (el hilo aún vivía, así que no se lanzaba otro, y luego paraba el servicio)
        synchronized(turno) {
            ultimoArranque = startId
            if (hilo == null) hilo = Thread { bucle() }.also { it.start() }
        }
        return START_NOT_STICKY
    }

    /** Android 15+ da a este tipo de servicio 6 horas al día como mucho: al llegar, se cancela lo que quede y se para. */
    override fun onTimeout(startId: Int, tipo: Int) {
        Trabajos.lista.filter { it.activo() }.forEach { Trabajos.cancelar(it.id) }
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    @Suppress("DEPRECATION")
    private fun bucle() {
        // los cerrojos son de este hilo (si llega otro hilo después, tiene los suyos)
        var cerrojo: PowerManager.WakeLock? = null
        var wifi: WifiManager.WifiLock? = null
        try {
            cerrojo = (getSystemService(POWER_SERVICE) as PowerManager).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "archivos:trabajos").apply { acquire(6 * 3600_000L) }
            wifi = (applicationContext.getSystemService(WIFI_SERVICE) as WifiManager)
                .createWifiLock(if (Build.VERSION.SDK_INT >= 29) WifiManager.WIFI_MODE_FULL_HIGH_PERF else WifiManager.WIFI_MODE_FULL, "archivos:trabajos")
                .apply { acquire() }
        } catch (_: Exception) {}
        val hechos = mutableListOf<Trabajo>()
        while (true) {
            val t = Trabajos.lista.firstOrNull { it.estado == "espera" }
            if (t != null) { Trabajos.hacer(this, t); hechos.add(t); continue }
            val fin = synchronized(turno) {
                if (Trabajos.lista.any { it.estado == "espera" }) false
                else {
                    hilo = null
                    // si ha llegado otro arranque mientras tanto, no se para: ese lanza su propio hilo
                    stopSelfResult(ultimoArranque)
                    true
                }
            }
            if (fin) break
        }
        try { cerrojo?.release() } catch (_: Exception) {}
        try { wifi?.release() } catch (_: Exception) {}
        if (!appALaVista && hechos.isNotEmpty()) avisoFin(hechos)
    }

    private fun titulo(t: Trabajo): String = when (t.tipo) {
        "sincro" -> getString(R.string.s_sincronizando, t.nombrePrimero ?: "")
        else -> getString(when (t.tipo) {
            "mover" -> R.string.n_moviendo; "borrar" -> R.string.n_papelera; "eliminar", "vaciar" -> R.string.n_borrando
            "recuperar" -> R.string.n_recuperando; "comprimir" -> R.string.n_comprimiendo; "extraer" -> R.string.n_extrayendo
            else -> R.string.n_copiando
        })
    }

    private fun aviso(): Notification {
        val t = Trabajos.lista.firstOrNull { it.estado == "marcha" || it.estado == "pregunta" } ?: Trabajos.lista.firstOrNull { it.estado == "espera" }
            ?: return avisoProgreso(this, getString(R.string.n_preparando), null, -1, null)
        val en = Trabajos.lista.count { it.activo() }
        val texto = if (t.estado == "pregunta") getString(R.string.n_pregunta, t.pregunta) else t.actual
        val pct = when {
            t.total > 0 -> (t.hechos * 100 / t.total).toInt().coerceIn(0, 100)
            t.archivosTotal > 0 -> (t.archivos * 100 / t.archivosTotal).coerceIn(0, 100)
            else -> -1
        }
        val cancelar = PendingIntent.getService(this, t.id, Intent(this, ServicioTrabajos::class.java).setAction(CANCELAR).putExtra("id", t.id),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        return avisoProgreso(this, titulo(t) + if (en > 1) " (+${en - 1})" else "", texto, pct, cancelar)
    }

    fun pintar() {
        val ahora = System.currentTimeMillis()
        if (ahora - ultimoPintado < 700) return
        ultimoPintado = ahora
        try { getSystemService(NotificationManager::class.java).notify(AVISO, aviso()) } catch (_: Exception) {}
    }

    private fun avisoFin(l: List<Trabajo>) {
        val mal = l.count { it.estado == "error" }
        val texto = if (mal > 0) getString(R.string.n_con_errores, mal) else getString(R.string.n_hecho)
        avisoTerminado(this, titulo(l.last()), texto)
    }

    override fun onDestroy() {
        try { stopForeground(STOP_FOREGROUND_REMOVE) } catch (_: Exception) {}
        actual = null
        super.onDestroy()
    }
}
