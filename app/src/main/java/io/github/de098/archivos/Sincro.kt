package io.github.de098.archivos

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/**
 * Sincronizar una carpeta del móvil con una del servidor: copia al servidor lo nuevo o cambiado, en un solo sentido.
 * Nunca borra nada en el servidor: lo que borras en el móvil allí se queda (sirve de copia de seguridad).
 * Se hace a mano o sola «al llegar a casa»: un trabajo de Android que, con wifi, mira cada 15 minutos si la dirección de
 * casa del servidor responde. Si el servidor está apagado, espera a la vuelta siguiente; nunca lo enciende.
 * Para no despertar los discos del servidor sin motivo, solo le habla si algo cambió en el móvil desde la última vez.
 */
data class ParSincro(
    val id: String,
    val origen: String,          // local:/storage/emulated/0/Download
    val destino: String,         // smb://<id>/<compartida>/…/Download
    val auto: Boolean,
    val ultima: Long = 0,        // última vez que terminó bien
    val copiados: Int = 0,       // cuántos copió esa vez
    val error: String = "",      // el último intento falló por esto
    val intento: Long = 0,       // último intento (bien o mal)
    val huella: String = "",     // cómo estaba la carpeta del móvil la última vez que terminó bien
    val sinFotos: Boolean = false, // saltar fotos y vídeos (ya los guarda Immich u otra app de fotos): así no se duplican
) {
    fun json(): JSONObject = JSONObject().put("id", id).put("origen", origen).put("destino", destino).put("auto", auto)
        .put("ultima", ultima).put("copiados", copiados).put("error", error).put("intento", intento).put("huella", huella).put("sinFotos", sinFotos)

    companion object {
        fun de(o: JSONObject) = ParSincro(o.optString("id").ifBlank { UUID.randomUUID().toString() }, o.getString("origen"),
            o.getString("destino"), o.optBoolean("auto", true), o.optLong("ultima"), o.optInt("copiados"), o.optString("error"),
            o.optLong("intento"), o.optString("huella"), o.optBoolean("sinFotos"))
    }
}

object Sincro {
    private const val TRABAJO = 41
    private const val AVISO = 3
    /** Solo una sincronización a la vez (la de a mano y la sola no se pisan). */
    val ocupado = AtomicBoolean(false)

    private fun prefs(c: Context) = c.getSharedPreferences("archivos", Context.MODE_PRIVATE)

    fun lista(c: Context): List<ParSincro> {
        val a = try { JSONArray(prefs(c).getString("sincros", "[]")) } catch (_: Exception) { JSONArray() }
        return (0 until a.length()).mapNotNull { try { ParSincro.de(a.getJSONObject(it)) } catch (_: Exception) { null } }
    }

    fun buscar(c: Context, id: String) = lista(c).firstOrNull { it.id == id }

    @Synchronized
    fun guardar(c: Context, x: ParSincro) {
        val l = lista(c).toMutableList()
        val i = l.indexOfFirst { it.id == x.id }
        if (i >= 0) l[i] = x else l.add(x)
        escribir(c, l)
    }

    @Synchronized
    fun borrar(c: Context, id: String) = escribir(c, lista(c).filter { it.id != id })

    fun olvidarServidor(c: Context, id: String) = escribir(c, lista(c).filterNot { it.destino.startsWith("smb://$id/") })

    private fun escribir(c: Context, l: List<ParSincro>) {
        val a = JSONArray(); l.forEach { a.put(it.json()) }
        prefs(c).edit().putString("sincros", a.toString()).apply()
        programar(c)
    }

    /** Pone (o quita) la vuelta de cada 15 minutos con wifi, según haya alguna sincronización automática. */
    fun programar(c: Context) {
        val js = c.getSystemService(JobScheduler::class.java)
        if (lista(c).none { it.auto }) { js.cancel(TRABAJO); return }
        if (js.getPendingJob(TRABAJO) != null) return
        js.schedule(JobInfo.Builder(TRABAJO, ComponentName(c, ServicioSincro::class.java))
            .setRequiredNetworkType(JobInfo.NETWORK_TYPE_UNMETERED)
            .setPeriodic(15 * 60_000L)
            .setPersisted(true)
            .build())
    }

    /** ¿Es foto o vídeo? (los que se saltan con «sin fotos»). */
    fun esFoto(n: String) = Miniaturas.ext(n).let { it in Miniaturas.IMAGEN || it in Miniaturas.VIDEO }

    /** Cómo está la carpeta del móvil: cuántos archivos, cuánto ocupan y el cambio más nuevo. Solo mira el móvil. */
    fun huella(origen: String, sinFotos: Boolean = false): String {
        var n = 0; var bytes = 0L; var ultimo = 0L
        fun ir(r: String, nivel: Int) {
            if (nivel > 40) return
            for (e in try { Local.listar(r) } catch (_: Exception) { return }) {
                if (e.oculto) continue
                if (e.carpeta) ir(e.ruta, nivel + 1) else if (sinFotos && esFoto(e.nombre)) continue else { n++; bytes += e.tam; ultimo = maxOf(ultimo, e.fecha) }
            }
        }
        ir(origen, 0)
        return "$n/$bytes/$ultimo"
    }

    class Pendiente(val e: Entrada, val dst: String)

    /**
     * Compara y copia. avance(actual, hechos, total, archivos, archivosTotal); parar() true = dejarlo (lo copiado se queda
     * y la próxima vez sigue). Devuelve cuántos archivos copió.
     */
    fun hacer(par: ParSincro, avance: (String, Long, Long, Int, Int) -> Unit, parar: () -> Boolean): Int {
        if (!Local.existe(par.origen)) throw IOException("no_existe")
        val od = Smb
        crearCamino(par.destino)
        // 1) qué falta en el servidor (archivos que no están, o con otro tamaño, o más nuevos en el móvil)
        val falta = mutableListOf<Pendiente>()
        fun comparar(loc: String, rem: String, nivel: Int) {
            if (parar() || nivel > 40) return
            avance(Ruta.nombre(loc), 0, 0, 0, 0)
            // Android/data y Android/obb (y cualquier carpeta que Android no deje leer) se saltan en vez de parar todo
            val lista = try { Local.listar(loc) } catch (_: IOException) { if (nivel == 0) throw IOException("sin_permiso") else return }
            val locales = lista.filter { !it.oculto && !(par.sinFotos && !it.carpeta && esFoto(it.nombre)) }
            if (locales.isEmpty()) return
            if (!od.existe(rem)) od.crearCarpeta(rem)
            val remotos = od.listar(rem).associateBy { it.nombre.lowercase() }
            for (e in locales) {
                val dst = Ruta.hijo(rem, e.nombre)
                val x = remotos[e.nombre.lowercase()]
                if (e.carpeta) { if (x == null || x.carpeta) comparar(e.ruta, dst, nivel + 1); continue }
                if (x != null && (x.carpeta || x.tam == e.tam && x.fecha >= e.fecha - 2000)) continue
                falta.add(Pendiente(e, dst))
            }
        }
        comparar(par.origen, par.destino, 0)
        // 2) copiar, con la barra de verdad
        val total = falta.sumOf { maxOf(0L, it.e.tam) }
        var hechos = 0L; var copiados = 0
        val b = ByteArray(1 shl 20)
        for (p in falta) {
            if (parar()) break
            avance(p.e.nombre, hechos, total, copiados, falta.size)
            val antes = hechos
            try {
                Local.leer(p.e.ruta).use { i -> od.escribir(p.dst).use { o ->
                    var ultimo = 0L
                    while (true) {
                        if (parar()) throw Cancelado()
                        val n = i.read(b); if (n < 0) break
                        o.write(b, 0, n); hechos += n
                        val ahora = System.currentTimeMillis()
                        if (ahora - ultimo > 400) { ultimo = ahora; avance(p.e.nombre, hechos, total, copiados, falta.size) }
                    }
                } }
            } catch (x: Exception) {
                try { od.borrar(p.dst) } catch (_: Exception) {}       // nada de archivos a medias
                if (x is Cancelado) break
                throw x
            }
            hechos = antes + maxOf(0L, p.e.tam)
            if (p.e.fecha > 0) od.ponerFecha(p.dst, p.e.fecha)
            copiados++
        }
        avance("", hechos, total, copiados, falta.size)
        return copiados
    }

    private fun crearCamino(r: String) {
        if (Smb.existe(r)) return
        Ruta.padre(r)?.let { crearCamino(it) }
        Smb.crearCarpeta(r)
    }

    /** Hace la sincronización y apunta cómo fue. */
    fun ejecutar(c: Context, id: String, avance: (String, Long, Long, Int, Int) -> Unit, parar: () -> Boolean): Int {
        val par = buscar(c, id) ?: throw IOException("no_existe")
        if (!ocupado.compareAndSet(false, true)) throw IOException("sincro_ocupada")
        try {
            val huella = huella(par.origen, par.sinFotos)
            val n = try { hacer(par, avance, parar) } catch (x: Exception) {
                val clave = x.message?.takeIf { m -> m.all { it.isLetter() || it == '_' } } ?: Smb.clave(x, "error")
                buscar(c, id)?.let { guardar(c, it.copy(error = clave, intento = System.currentTimeMillis())) }
                throw IOException(clave, x)
            }
            if (!parar()) buscar(c, id)?.let {
                guardar(c, it.copy(ultima = System.currentTimeMillis(), copiados = n, error = "", intento = System.currentTimeMillis(), huella = huella))
            }
            return n
        } finally { ocupado.set(false) }
    }

    // ---------- la vuelta automática ----------

    /** ¿Toca intentarlo? Solo si cambió algo en el móvil o la última vez falló, y la dirección de casa responde. */
    fun toca(c: Context, par: ParSincro): Boolean {
        if (!par.auto) return false
        val con = Conexiones.buscar(c, Smb.partes(par.destino).id) ?: return false
        if (par.error.isEmpty() && par.huella.isNotEmpty() && huella(par.origen, par.sinFotos) == par.huella) return false
        return Smb.responde(con.host.trim(), con.puerto, 1500)
    }

    fun aviso(c: Context, titulo: String, texto: String, progreso: Int, total: Int): Notification {
        val nm = c.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(ServicioTrabajos.CANAL, c.getString(R.string.ch_trabajos), NotificationManager.IMPORTANCE_LOW))
        val abrir = PendingIntent.getActivity(c, 0, Intent(c, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP), PendingIntent.FLAG_IMMUTABLE)
        val b = Notification.Builder(c, ServicioTrabajos.CANAL).setSmallIcon(R.drawable.ic_aviso).setOngoing(true).setOnlyAlertOnce(true)
            .setContentIntent(abrir).setCategory(Notification.CATEGORY_PROGRESS).setContentTitle(titulo).setContentText(texto)
        if (total > 0) b.setProgress(total, progreso, false) else b.setProgress(0, 0, true)
        return b.build()
    }

    fun avisoHecho(c: Context, texto: String) {
        val nm = c.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(ServicioTrabajos.CANAL_FIN, c.getString(R.string.ch_terminados), NotificationManager.IMPORTANCE_DEFAULT))
        val abrir = PendingIntent.getActivity(c, 0, Intent(c, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP), PendingIntent.FLAG_IMMUTABLE)
        try {
            nm.notify(AVISO + 1, Notification.Builder(c, ServicioTrabajos.CANAL_FIN).setSmallIcon(R.drawable.ic_aviso).setAutoCancel(true)
                .setContentTitle(c.getString(R.string.s_titulo)).setContentText(texto).setContentIntent(abrir).build())
        } catch (_: Exception) {}
    }

    fun quitarAviso(c: Context) = try { c.getSystemService(NotificationManager::class.java).cancel(AVISO) } catch (_: Exception) {}
    fun ponerAviso(c: Context, n: Notification) = try { c.getSystemService(NotificationManager::class.java).notify(AVISO, n) } catch (_: Exception) {}
}

/** La vuelta de cada 15 minutos con wifi (Android la para si tarda mucho: lo copiado se queda y la siguiente sigue). */
class ServicioSincro : JobService() {
    private val parar = AtomicBoolean(false)

    override fun onStartJob(params: JobParameters): Boolean {
        Origenes.ctx = applicationContext
        parar.set(false)
        thread {
            try {
                for (par in Sincro.lista(this)) {
                    if (parar.get()) break
                    if (!try { Sincro.toca(this, par) } catch (_: Exception) { false }) continue
                    val nombre = Ruta.nombre(par.origen)
                    var ultimo = 0L
                    try {
                        val n = Sincro.ejecutar(this, par.id, { actual, hechos, total, _, _ ->
                            val ahora = System.currentTimeMillis()
                            if (ahora - ultimo > 1000) {
                                ultimo = ahora
                                val pct = if (total > 0) (hechos * 100 / total).toInt() else 0
                                Sincro.ponerAviso(this, Sincro.aviso(this, getString(R.string.s_sincronizando, nombre), actual, pct, if (total > 0) 100 else 0))
                            }
                        }, { parar.get() })
                        if (n > 0) Sincro.avisoHecho(this, resources.getQuantityString(R.plurals.s_hecho, n, nombre, n))
                    } catch (_: Exception) {
                    } finally { Sincro.quitarAviso(this) }
                }
                Discos.actualizarTodos(this)
            } finally { jobFinished(params, false) }
        }
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean { parar.set(true); return false }
}
