package io.github.de098.archivos

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.text.format.DateUtils
import android.view.View
import android.widget.RemoteViews
import org.json.JSONArray
import org.json.JSONObject
import kotlin.concurrent.thread

/**
 * Espacio libre de los discos de cada servidor, guardando lo último que se vio: así el inicio y el widget lo enseñan
 * aunque el servidor esté apagado («visto hace 3 h»).
 * Un mismo disco se reconoce por su tamaño total: Samba da el espacio del disco donde está cada carpeta, así que una
 * compartida con varios discos montados dentro (por ejemplo «discos/almacen», «discos/fotos») sale como varios discos.
 * Se anota al abrir carpetas del servidor y al «Actualizar» (cada compartida y sus carpetas de primer nivel).
 */
object Discos {
    data class Disco(val nombre: String, val nivel: Int, val libre: Long, val total: Long, val cuando: Long) {
        fun json(): JSONObject = JSONObject().put("n", nombre).put("nivel", nivel).put("libre", libre).put("total", total).put("cuando", cuando)
    }

    private fun prefs(c: Context) = c.getSharedPreferences("archivos", Context.MODE_PRIVATE)

    fun de(c: Context, id: String): List<Disco> {
        val a = try { JSONArray(prefs(c).getString("discos_$id", "[]")) } catch (_: Exception) { JSONArray() }
        return (0 until a.length()).mapNotNull { a.optJSONObject(it) }.map {
            Disco(it.optString("n"), it.optInt("nivel"), it.optLong("libre"), it.optLong("total"), it.optLong("cuando"))
        }.sortedBy { it.nombre.lowercase() }
    }

    /** {id: [discos]} de todos los servidores, para la página. */
    fun json(c: Context): String {
        val o = JSONObject()
        for (con in Conexiones.lista(c)) { val a = JSONArray(); de(c, con.id).forEach { a.put(it.json()) }; o.put(con.id, a) }
        return o.toString()
    }

    /** Apunta el espacio visto en la carpeta r de un servidor. */
    @Synchronized
    fun anotar(c: Context, r: String, libre: Long, total: Long, pintar: Boolean = true, etiqueta: String = "") {
        if (total <= 0 || !Ruta.esSmb(r)) return
        val p = Smb.partes(r)
        if (p.compartida.isEmpty()) return
        val nivel = if (p.camino.isEmpty()) 0 else p.camino.count { it == '/' } + 1
        // en la raíz de la compartida manda el nombre del volumen si el servidor lo da (p. ej. «Maxtor»)
        val nombre = if (p.camino.isEmpty()) etiqueta.ifEmpty { p.compartida } else p.camino.substringAfterLast('/')
        val l = de(c, p.id).toMutableList()
        val i = l.indexOfFirst { it.total == total }
        val ahora = System.currentTimeMillis()
        if (i < 0) l.add(Disco(nombre, nivel, libre, total, ahora))
        else {
            val v = l[i]
            // el nombre es el de la carpeta menos honda donde se ha visto ese disco
            l[i] = if (nivel < v.nivel || (nivel == 0 && etiqueta.isNotEmpty())) Disco(nombre, nivel, libre, total, ahora)
                else v.copy(libre = libre, cuando = ahora)
        }
        val a = JSONArray(); l.forEach { a.put(it.json()) }
        prefs(c).edit().putString("discos_${p.id}", a.toString()).putLong("discos_vistos_${p.id}", ahora).apply()
        if (pintar) Widget.pintarTodos(c)
    }

    fun olvidar(c: Context, id: String) { prefs(c).edit().remove("discos_$id").remove("discos_vistos_$id").apply(); Widget.pintarTodos(c) }

    /**
     * Pregunta al servidor el espacio de cada compartida y de sus carpetas de primer nivel.
     * Los discos que ya no aparecen (quitados, o cuyo tamaño ha cambiado) se olvidan.
     */
    fun actualizar(c: Context, id: String) {
        val raices = Smb.listar("smb://$id/").filter { !it.oculto }
        val vistos = mutableSetOf<Long>()
        var completo = true
        for (comp in raices) {
            Smb.espacio(comp.ruta)?.let { anotar(c, comp.ruta, it[0], it[1], false, Smb.etiqueta(comp.ruta)); vistos += it[1] } ?: run { completo = false }
            val subs = try { Smb.listar(comp.ruta).filter { it.carpeta && !it.oculto && it.nombre != Papelera.CARPETA } } catch (_: Exception) { completo = false; emptyList() }
            for (s in subs.take(30)) Smb.espacio(s.ruta)?.let { anotar(c, s.ruta, it[0], it[1], false); vistos += it[1] } ?: run { completo = false }
        }
        // solo se limpia si se ha podido mirar todo, para no perder discos por un fallo de red
        if (completo && vistos.isNotEmpty()) quitarNoVistos(c, id, vistos)
        Widget.pintarTodos(c)
    }

    @Synchronized
    private fun quitarNoVistos(c: Context, id: String, vistos: Set<Long>) {
        val a = JSONArray(); de(c, id).filter { it.total in vistos }.forEach { a.put(it.json()) }
        prefs(c).edit().putString("discos_$id", a.toString()).apply()
    }

    /** Los servidores que respondan y no se hayan mirado en las últimas horas. */
    fun actualizarTodos(c: Context, cadaMs: Long = 3 * 3600_000L) {
        for (con in Conexiones.lista(c)) {
            val visto = prefs(c).getLong("discos_vistos_${con.id}", 0)
            if (System.currentTimeMillis() - visto < cadaMs) continue
            if (con.hosts().none { Smb.responde(it, con.puerto, 1500) }) continue
            try { actualizar(c, con.id) } catch (_: Exception) {}
        }
    }
}

/** Widget de la pantalla de inicio: el espacio libre de los discos de los servidores (lo último visto). */
class Widget : AppWidgetProvider() {
    companion object {
        private const val ACTUALIZAR = "io.github.de098.archivos.ACTUALIZAR_DISCOS"
        private const val MAX = 8

        fun pintarTodos(c: Context) {
            val am = AppWidgetManager.getInstance(c)
            val ids = try { am.getAppWidgetIds(ComponentName(c, Widget::class.java)) } catch (_: Exception) { return }
            if (ids.isNotEmpty()) am.updateAppWidget(ids, vista(c, false))
        }

        /** HyperOS no respeta tintes en los widgets: la barra va dibujada (colores lisos). */
        private fun barra(c: Context, usado: Float): Bitmap {
            val d = c.resources.displayMetrics.density
            val w = (220 * d).toInt(); val h = (8 * d).toInt()
            val bm = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            val cv = Canvas(bm); val p = Paint(Paint.ANTI_ALIAS_FLAG)
            val r = h / 2f
            p.color = c.getColor(R.color.w_pista); cv.drawRoundRect(RectF(0f, 0f, w.toFloat(), h.toFloat()), r, r, p)
            p.color = c.getColor(if (usado >= .9f) R.color.w_lleno else R.color.acento)
            if (usado > 0) cv.drawRoundRect(RectF(0f, 0f, maxOf(h.toFloat(), w * usado.coerceIn(0f, 1f)), h.toFloat()), r, r, p)
            return bm
        }

        private fun tam(b: Long): String = android.text.format.Formatter.formatShortFileSize(Origenes.ctx, b)

        fun vista(c: Context, actualizando: Boolean): RemoteViews {
            Origenes.ctx = c.applicationContext
            val v = RemoteViews(c.packageName, R.layout.widget_discos)
            v.removeAllViews(R.id.w_lista)
            var n = 0
            val cons = Conexiones.lista(c)
            for (con in cons) {
                val ds = Discos.de(c, con.id)
                if (ds.isEmpty()) continue
                if (cons.size > 1) {
                    val t = RemoteViews(c.packageName, R.layout.widget_servidor)
                    t.setTextViewText(R.id.w_srv, con.nombre)
                    v.addView(R.id.w_lista, t)
                }
                for (d in ds) {
                    if (n++ >= MAX) break
                    val f = RemoteViews(c.packageName, R.layout.widget_disco)
                    f.setTextViewText(R.id.w_nombre, d.nombre)
                    f.setTextViewText(R.id.w_libre, c.getString(R.string.w_libre, tam(d.libre), tam(d.total)))
                    f.setImageViewBitmap(R.id.w_barra, barra(c, 1f - d.libre.toFloat() / d.total))
                    v.addView(R.id.w_lista, f)
                }
            }
            v.setViewVisibility(R.id.w_vacio, if (n == 0) View.VISIBLE else View.GONE)
            val ultimo = cons.maxOfOrNull { Discos.de(c, it.id).maxOfOrNull { d -> d.cuando } ?: 0L } ?: 0L
            v.setTextViewText(R.id.w_visto, when {
                actualizando -> c.getString(R.string.w_actualizando)
                ultimo == 0L -> ""
                System.currentTimeMillis() - ultimo < 60_000 -> c.getString(R.string.w_visto_ahora)
                else -> c.getString(R.string.w_visto, DateUtils.getRelativeTimeSpanString(ultimo, System.currentTimeMillis(), DateUtils.MINUTE_IN_MILLIS))
            })
            // tocar el widget lo pone al día (si el servidor responde); si no, se queda lo último visto
            val pi = PendingIntent.getBroadcast(c, 0, Intent(c, Widget::class.java).setAction(ACTUALIZAR), PendingIntent.FLAG_IMMUTABLE)
            v.setOnClickPendingIntent(R.id.w_raiz, pi)
            return v
        }
    }

    override fun onUpdate(c: Context, am: AppWidgetManager, ids: IntArray) { am.updateAppWidget(ids, vista(c, false)) }

    override fun onReceive(c: Context, i: Intent) {
        super.onReceive(c, i)
        if (i.action != ACTUALIZAR) return
        Origenes.ctx = c.applicationContext
        val am = AppWidgetManager.getInstance(c)
        val ids = am.getAppWidgetIds(ComponentName(c, Widget::class.java))
        am.updateAppWidget(ids, vista(c, true))
        val r = goAsync()
        thread {
            try { Discos.actualizarTodos(c, 0) } catch (_: Exception) {}
            finally { try { am.updateAppWidget(ids, vista(c, false)) } catch (_: Exception) {}; r.finish() }
        }
    }
}
