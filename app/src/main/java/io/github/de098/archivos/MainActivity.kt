package io.github.de098.archivos

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.storage.StorageManager
import android.provider.Settings
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.webkit.JavascriptInterface
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.LinearLayout
import android.window.OnBackInvokedDispatcher
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/**
 * Nata Archivos. La interfaz es una página empaquetada (assets/web/archivos.html) en un WebView, servida desde un host
 * inventado: la página no puede pedir nada a internet. Los archivos (móvil y Samba) los toca Kotlin.
 * La página habla con la app por el puente «Arc»; lo que tarda contesta luego con window.alNativo({tipo: …, p: …}),
 * donde p es el número de petición que puso la página.
 */
class MainActivity : Activity() {

    companion object {
        private const val HOST = "archivos.local"
        private const val PEDIR_SUBIR = 7
        private const val PEDIR_PERMISO = 8
    }

    private lateinit var web: WebView
    /** Búsquedas y mediciones en marcha (por número de petición), para poder pararlas. */
    private val parar = ConcurrentHashMap<Int, AtomicBoolean>()
    private val buscandoRed = AtomicBoolean(false)
    /** Lo que otra app nos ha mandado con «Compartir», esperando a que se elija dónde guardarlo. */
    @Volatile private var recibidos: List<Uri> = emptyList()

    private fun prefs() = getSharedPreferences("archivos", MODE_PRIVATE)

    private val oyente: () -> Unit = { js(JSONObject().put("tipo", "trabajos")) }

    private fun resp(tipo: String, p: Int) = JSONObject().put("tipo", tipo).put("p", p)

    /** Hace f en otro hilo y contesta {tipo, p, ok, …} o {ok: false, error: clave}. */
    private fun enHilo(tipo: String, p: Int, f: (JSONObject) -> Unit) = thread {
        val o = resp(tipo, p)
        try { f(o); o.put("ok", true) } catch (e: Exception) {
            o.put("ok", false).put("error", e.message?.takeIf { m -> m.all { it.isLetter() || it == '_' } } ?: Smb.clave(e, "error"))
        }
        js(o)
    }

    /** El Intent de compartir esas rutas (uno o varios archivos), o null si no hay ninguna. */
    private fun intentCompartir(rutas: String): Intent? {
        val a = try { JSONArray(rutas) } catch (_: Exception) { return null }
        val us = ArrayList<Uri>((0 until a.length()).map { Proveedor.uri(a.getString(it)) })
        if (us.isEmpty()) return null
        val tipos = (0 until a.length()).map { Proveedor.mime(Ruta.nombre(a.getString(it))) }.distinct()
        val tipo = if (tipos.size == 1) tipos[0] else tipos.map { it.substringBefore('/') }.distinct().let { if (it.size == 1) "${it[0]}/*" else "*/*" }
        val i = if (us.size == 1) Intent(Intent.ACTION_SEND).putExtra(Intent.EXTRA_STREAM, us[0])
            else Intent(Intent.ACTION_SEND_MULTIPLE).putParcelableArrayListExtra(Intent.EXTRA_STREAM, us)
        i.setType(tipo).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        i.clipData = ClipData.newUri(contentResolver, "archivos", us[0]).also { c -> us.drop(1).forEach { c.addItem(ClipData.Item(it)) } }
        return i
    }

    private inner class Puente {
        // ---------- inicio ----------

        /** ¿Tiene la app permiso para ver todos los archivos del móvil? */
        @JavascriptInterface
        fun permiso(): Boolean = tienePermiso()

        @JavascriptInterface
        fun pedirPermiso() = runOnUiThread { pedirPermisoArchivos() }

        /** Discos del móvil (interno, tarjeta, USB) con su espacio, y las carpetas de siempre que existan. */
        @JavascriptInterface
        fun inicio(): String {
            val o = JSONObject()
            val vols = JSONArray()
            for ((nombre, dir, quitable) in volumenes()) {
                val s = try { android.os.StatFs(dir.absolutePath) } catch (_: Exception) { null }
                vols.put(JSONObject().put("nombre", nombre).put("r", Ruta.local(dir)).put("quitable", quitable)
                    .put("libre", s?.availableBytes ?: -1).put("total", s?.totalBytes ?: -1))
            }
            o.put("volumenes", vols)
            val raiz = Environment.getExternalStorageDirectory()
            val atajos = JSONArray()
            for ((clave, sub) in listOf("descargas" to Environment.DIRECTORY_DOWNLOADS, "camara" to "DCIM/Camera",
                "capturas" to "Pictures/Screenshots", "imagenes" to Environment.DIRECTORY_PICTURES, "documentos" to Environment.DIRECTORY_DOCUMENTS,
                "musica" to Environment.DIRECTORY_MUSIC, "peliculas" to Environment.DIRECTORY_MOVIES)) {
                val f = File(raiz, sub)
                if (f.isDirectory) atajos.put(JSONObject().put("clave", clave).put("r", Ruta.local(f)))
            }
            o.put("atajos", atajos)
            return o.toString()
        }

        // ---------- servidores Samba ----------

        @JavascriptInterface
        fun conexiones(): String {
            val a = JSONArray()
            Conexiones.lista(this@MainActivity).forEach { a.put(it.json().put("conectado", Smb.conectado(it.id))) }
            return a.toString()
        }

        /**
         * Guarda un servidor (nuevo o cambiado). clave: la contraseña escrita; si cambiarClave es false se deja la que
         * había. Devuelve {ok, id} o {ok: false, error}.
         */
        @JavascriptInterface
        fun guardarConexion(t: String, clave: String, cambiarClave: Boolean): String {
            val o = try { JSONObject(t) } catch (_: Exception) { return JSONObject().put("ok", false).put("error", "error").toString() }
            if (o.optString("id").isBlank()) o.put("id", UUID.randomUUID().toString())
            val vieja = Conexiones.buscar(this@MainActivity, o.optString("id"))
            o.put("clave", if (cambiarClave) Cifra.cifrar(clave) else vieja?.claveCifrada ?: "")
            val c = Conexion.de(o)
            val error = when {
                c.host.isBlank() -> "falta_host"
                c.mac.isNotBlank() && Red.macBytes(c.mac) == null -> "mac_mal"
                else -> ""
            }
            if (error.isNotEmpty()) return JSONObject().put("ok", false).put("error", error).toString()
            Conexiones.guardar(this@MainActivity, c.copy(nombre = c.nombre.ifBlank { c.host }))
            Smb.cerrar(c.id)     // la siguiente vez conecta con lo nuevo
            return JSONObject().put("ok", true).put("id", c.id).toString()
        }

        @JavascriptInterface
        fun borrarConexion(id: String) {
            Smb.cerrar(id); Conexiones.borrar(this@MainActivity, id)
            Papelera.olvidarServidor(this@MainActivity, id); Sincro.olvidarServidor(this@MainActivity, id); Discos.olvidar(this@MainActivity, id)
        }

        @JavascriptInterface
        fun ordenarConexiones(ids: String) {
            val a = try { JSONArray(ids) } catch (_: Exception) { return }
            Conexiones.ordenar(this@MainActivity, (0 until a.length()).map { a.optString(it) })
        }

        @JavascriptInterface
        fun desconectar(id: String) = thread { Smb.cerrar(id) }

        /** Versión de SMB, cifrado… de la conexión abierta ("" si no está conectado). */
        @JavascriptInterface
        fun estadoSmb(id: String): String = Smb.estado(id)?.toString() ?: ""

        /** «Probar» del formulario con lo escrito. Si cambiarClave es false y ya existía, usa la guardada. */
        @JavascriptInterface
        fun probarConexion(p: Int, t: String, clave: String, cambiarClave: Boolean) = enHilo("probar", p) { o ->
            val j = JSONObject(t)
            if (j.optString("id").isBlank()) j.put("id", "")
            val vieja = Conexiones.buscar(this@MainActivity, j.optString("id"))
            val c = Conexion.de(j.put("clave", vieja?.claveCifrada ?: ""))
            val r = Smb.probar(c, if (cambiarClave || vieja == null) clave else null)
            for (k in r.keys()) o.put(k, r.get(k))
        }

        @JavascriptInterface
        fun buscarRed(p: Int) {
            if (!buscandoRed.compareAndSet(false, true)) return
            thread {
                try {
                    val r = Red.buscar(this@MainActivity) { h, t -> js(resp("red", p).put("fase", "avance").put("hechas", h).put("total", t)) }
                    js(r.put("tipo", "red").put("p", p).put("fase", "fin"))
                } catch (_: Exception) {
                    js(resp("red", p).put("fase", "fin").put("ok", false).put("error", "error"))
                } finally { buscandoRed.set(false) }
            }
        }

        /** Despierta el servidor (Wake on LAN) y espera hasta 2 minutos a que conteste Samba. */
        @JavascriptInterface
        fun despertar(p: Int, id: String) = enHilo("despertar", p) { o ->
            val c = Conexiones.buscar(this@MainActivity, id) ?: throw java.io.IOException("sin_conexion")
            if (!Red.despertar(this@MainActivity, c.mac, c.hosts())) throw java.io.IOException("mac_mal")
            val fin = System.currentTimeMillis() + 120_000
            var ultimo = 0L
            while (System.currentTimeMillis() < fin) {
                if (c.hosts().any { Smb.responde(it, c.puerto, 1500) }) { o.put("despierto", true); return@enHilo }
                val ahora = System.currentTimeMillis()
                if (ahora - ultimo > 15_000) { Red.despertar(this@MainActivity, c.mac, c.hosts()); ultimo = ahora }
                js(resp("despertar", p).put("fase", "espera").put("quedan", (fin - ahora) / 1000))
                Thread.sleep(2000)
            }
            throw java.io.IOException("no_despierta")
        }

        // ---------- archivos ----------

        @JavascriptInterface
        fun listar(p: Int, r: String) = enHilo("lista", p) { o ->
            val a = JSONArray()
            Origenes.de(r).listar(r).forEach { a.put(it.json()) }
            o.put("r", r).put("lista", a)
            if (!Ruta.esSmb(r) || Smb.partes(r).compartida.isNotEmpty()) Origenes.de(r).espacio(r)?.let {
                o.put("libre", it[0]).put("total", it[1])
                if (Ruta.esSmb(r)) Discos.anotar(this@MainActivity, r, it[0], it[1])
            }
        }

        @JavascriptInterface
        fun info(p: Int, r: String) = enHilo("info", p) { o -> o.put("e", Origenes.de(r).info(r).json()) }

        /** Tamaño de carpetas (y cuántos archivos), sumando todo lo de dentro; va dando avances. */
        @JavascriptInterface
        fun medir(p: Int, rutas: String) {
            val stop = AtomicBoolean(false); parar[p] = stop
            enHilo("medir", p) { o ->
                val a = JSONArray(rutas)
                var bytes = 0L; var archivos = 0; var carpetas = 0; var ultimo = 0L
                fun ir(e: Entrada) {
                    if (stop.get()) throw java.io.IOException("parado")
                    if (e.carpeta) {
                        carpetas++
                        for (h in Origenes.de(e.ruta).listar(e.ruta)) ir(h)
                    } else { archivos++; bytes += maxOf(0L, e.tam) }
                    val ahora = System.currentTimeMillis()
                    if (ahora - ultimo > 400) { ultimo = ahora; js(resp("medir", p).put("fase", "avance").put("bytes", bytes).put("archivos", archivos).put("carpetas", carpetas)) }
                }
                try {
                    for (i in 0 until a.length()) { val r = a.getString(i); ir(Origenes.de(r).info(r)) }
                } finally { parar.remove(p) }
                o.put("fase", "fin").put("bytes", bytes).put("archivos", archivos).put("carpetas", carpetas)
            }
        }

        @JavascriptInterface
        fun parar(p: Int) { parar[p]?.set(true) }

        @JavascriptInterface
        fun crearCarpeta(p: Int, carpeta: String, nombre: String) = enHilo("crear", p) { o ->
            if (!Ruta.nombreValido(nombre)) throw java.io.IOException("nombre_mal")
            val r = Ruta.hijo(carpeta, nombre.trim())
            val org = Origenes.de(r)
            if (org.existe(r)) throw java.io.IOException("ya_existe")
            org.crearCarpeta(r)
            o.put("r", r)
        }

        @JavascriptInterface
        fun crearArchivo(p: Int, carpeta: String, nombre: String) = enHilo("crear", p) { o ->
            if (!Ruta.nombreValido(nombre)) throw java.io.IOException("nombre_mal")
            val r = Ruta.hijo(carpeta, nombre.trim())
            val org = Origenes.de(r)
            if (org.existe(r)) throw java.io.IOException("ya_existe")
            org.escribir(r).close()
            o.put("r", r)
        }

        @JavascriptInterface
        fun renombrar(p: Int, r: String, nombre: String) = enHilo("renombrar", p) { o ->
            if (!Ruta.nombreValido(nombre)) throw java.io.IOException("nombre_mal")
            o.put("r", Origenes.de(r).renombrar(r, nombre.trim()))
        }

        /**
         * Busca por nombre (y/o por tipo: exts = extensiones que valen, vacío = todas) en esas carpetas y todas las de
         * dentro; manda los resultados a tandas. Las papeleras no se miran.
         */
        @JavascriptInterface
        fun buscar(p: Int, rutas: String, texto: String, ocultos: Boolean, exts: String) {
            val stop = AtomicBoolean(false); parar[p] = stop
            val raices = try { JSONArray(rutas).let { a -> (0 until a.length()).map { a.getString(it) } } } catch (_: Exception) { emptyList() }
            val tipos = try { JSONArray(exts).let { a -> (0 until a.length()).map { a.getString(it) }.toSet() } } catch (_: Exception) { emptySet() }
            thread {
                val q = Texto.plano(texto.trim())
                fun vale(e: Entrada) = (q.isEmpty() || Texto.plano(e.nombre).contains(q)) &&
                    (tipos.isEmpty() || !e.carpeta && e.nombre.substringAfterLast('.', "").lowercase() in tipos)
                val tanda = JSONArray(); var ultimo = System.currentTimeMillis(); var vistas = 0
                fun soltar(fin: Boolean) {
                    js(resp("busca", p).put("fase", if (fin) "fin" else "res").put("lista", JSONArray(tanda.toString())).put("vistas", vistas))
                    while (tanda.length() > 0) tanda.remove(0)
                    ultimo = System.currentTimeMillis()
                }
                fun ir(c: String, nivel: Int) {
                    if (stop.get() || nivel > 40) return
                    val l = try { Origenes.de(c).listar(c) } catch (_: Exception) { return }
                    for (e in l) {
                        if (stop.get()) return
                        if (e.oculto && !ocultos || e.nombre == Papelera.CARPETA) continue
                        vistas++
                        if (vale(e)) tanda.put(e.json())
                        if (System.currentTimeMillis() - ultimo > 300 && tanda.length() > 0) soltar(false)
                    }
                    for (e in l) if (e.carpeta && (!e.oculto || ocultos) && e.nombre != Papelera.CARPETA) ir(e.ruta, nivel + 1)
                }
                try { for (r in raices) { if (stop.get()) break; ir(r, 0) } } finally { parar.remove(p); soltar(true) }
            }
        }

        /** Primeros 512 KB de un archivo de texto, para el visor. */
        @JavascriptInterface
        fun texto(p: Int, r: String) = enHilo("texto", p) { o ->
            val b = Origenes.de(r).leer(r).use { i ->
                val buf = ByteArray(512 * 1024); var n = 0
                while (n < buf.size) { val k = i.read(buf, n, buf.size - n); if (k < 0) break; n += k }
                buf.copyOf(n)
            }
            o.put("texto", Texto.decodificar(b)).put("cortado", b.size >= 512 * 1024)
        }

        /** Guarda el texto editado en el visor (como UTF-8). */
        @JavascriptInterface
        fun guardarTexto(p: Int, r: String, texto: String) = enHilo("guardarTexto", p) { _ ->
            // entero en un archivo provisional y luego a su sitio: si se corta la red, el de antes sigue bien
            val o = Origenes.de(r); val tmp = Ruta.provisional(r)
            try {
                o.escribir(tmp).use { it.write(texto.toByteArray(Charsets.UTF_8)) }
                if (!o.sustituir(tmp, r)) throw java.io.IOException("no_se_pudo")
            } catch (x: Exception) { try { o.borrar(tmp) } catch (_: Exception) {}; throw x }
        }

        // ---------- copiar, mover, borrar… ----------

        /** tipo: copiar, mover, borrar, comprimir o extraer. origenes: JSON con las rutas. Devuelve el número. */
        @JavascriptInterface
        fun trabajo(tipo: String, origenes: String, destino: String): Int {
            val a = try { JSONArray(origenes) } catch (_: Exception) { return -1 }
            val l = (0 until a.length()).map { a.getString(it) }
            if (l.isEmpty()) return -1
            pedirAvisosUnaVez()
            return Trabajos.nuevo(this@MainActivity, tipo, l, destino).id
        }

        /** Como trabajo(), con el nombre que se enseña (lo de la papelera tiene por nombre un número). */
        @JavascriptInterface
        fun trabajoNombrado(tipo: String, origenes: String, destino: String, nombre: String): Int {
            val a = try { JSONArray(origenes) } catch (_: Exception) { return -1 }
            val l = (0 until a.length()).map { a.getString(it) }
            if (l.isEmpty()) return -1
            pedirAvisosUnaVez()
            return Trabajos.nuevo(this@MainActivity, tipo, l, destino, nombre).id
        }

        @JavascriptInterface
        fun trabajos(): String = Trabajos.json()

        // ---------- papelera ----------

        /** Las papeleras que conoce la app: las usadas alguna vez y las de los discos del móvil. */
        @JavascriptInterface
        fun papeleras(): String {
            val s = linkedSetOf<String>()
            for ((_, dir, _) in volumenes()) s.add(Ruta.local(dir))
            s.addAll(Papelera.conocidas(this@MainActivity))
            val a = JSONArray(); s.forEach { a.put(it) }
            return a.toString()
        }

        /** Lo de cada papelera; contesta una vez por papelera (fase «res») y al final «fin». */
        @JavascriptInterface
        fun papelera(p: Int, raices: String) = thread {
            val a = try { JSONArray(raices) } catch (_: Exception) { JSONArray() }
            for (i in 0 until a.length()) {
                val raiz = a.getString(i)
                val o = resp("papelera", p).put("fase", "res").put("raiz", raiz)
                try {
                    val l = JSONArray(); Papelera.listar(raiz).forEach { l.put(it.json(raiz)) }
                    o.put("ok", true).put("lista", l)
                } catch (e: Exception) {
                    o.put("ok", false).put("error", e.message?.takeIf { m -> m.all { it.isLetter() || it == '_' } } ?: Smb.clave(e, "error"))
                }
                js(o)
            }
            js(resp("papelera", p).put("fase", "fin").put("ok", true))
        }

        // ---------- sincronizar ----------

        @JavascriptInterface
        fun sincros(): String { val a = JSONArray(); Sincro.lista(this@MainActivity).forEach { a.put(it.json()) }; return a.toString() }

        /** Nueva o cambiada: {id?, origen, destino, auto, sinFotos}. Devuelve {ok, id}. */
        @JavascriptInterface
        fun guardarSincro(t: String): String = try {
            val j = JSONObject(t)
            val vieja = Sincro.buscar(this@MainActivity, j.optString("id"))
            // cambiar «sin fotos» borra la huella: la próxima vuelta vuelve a comparar todo
            val x = vieja?.let { v -> val sf = j.optBoolean("sinFotos", v.sinFotos)
                v.copy(auto = j.optBoolean("auto", v.auto), sinFotos = sf, huella = if (sf != v.sinFotos) "" else v.huella) } ?: ParSincro.de(j)
            if (!Ruta.esLocal(x.origen) || !Ruta.esSmb(x.destino)) throw java.io.IOException("error")
            Sincro.guardar(this@MainActivity, x)
            JSONObject().put("ok", true).put("id", x.id).toString()
        } catch (_: Exception) { JSONObject().put("ok", false).put("error", "error").toString() }

        @JavascriptInterface
        fun borrarSincro(id: String) = Sincro.borrar(this@MainActivity, id)

        /** «Sincronizar ahora»: va a la cola de trabajos, con su barra. */
        @JavascriptInterface
        fun sincronizar(id: String): Int {
            val x = Sincro.buscar(this@MainActivity, id) ?: return -1
            // pulsar dos veces no la pone otra vez en cola: si ya está en marcha o esperando, se queda esa
            if (Trabajos.lista.any { it.tipo == "sincro" && it.activo() && it.origenes == listOf(x.id) }) return -2
            pedirAvisosUnaVez()
            return Trabajos.nuevo(this@MainActivity, "sincro", listOf(x.id), x.destino, Ruta.nombre(x.origen)).id
        }

        // ---------- discos de los servidores ----------

        @JavascriptInterface
        fun discos(): String = Discos.json(this@MainActivity)

        /** Pregunta ya el espacio de los discos de ese servidor. */
        @JavascriptInterface
        fun actualizarDiscos(p: Int, id: String) = enHilo("discos", p) { _ -> Discos.actualizar(this@MainActivity, id) }

        @JavascriptInterface
        fun cancelarTrabajo(id: Int) = Trabajos.cancelar(id)

        /** Respuesta a «ya existe»: reemplazar, saltar o ambos; todos = lo mismo con los siguientes. */
        @JavascriptInterface
        fun responder(id: Int, que: String, todos: Boolean) = Trabajos.responder(id, que, todos)

        @JavascriptInterface
        fun quitarTerminados() = Trabajos.quitarTerminados()

        /** Nombre libre para un archivo nuevo («Fotos.zip» → «Fotos (1).zip» si ya está). */
        @JavascriptInterface
        fun nombreLibre(carpeta: String, nombre: String): String = try {
            val r = Ruta.hijo(carpeta, nombre)
            if (Origenes.de(r).existe(r)) Trabajos.nombreLibre(carpeta, nombre) else r
        } catch (_: Exception) { "" }

        // ---------- con otras apps ----------

        /** Abre con la app que toque. elegir = enseñar siempre la lista de apps. */
        @JavascriptInterface
        fun abrir(r: String, elegir: Boolean) = runOnUiThread {
            val u = Proveedor.uri(r)
            val tipo = Proveedor.mime(Ruta.nombre(r))
            val i = Intent(Intent.ACTION_VIEW).setDataAndType(u, tipo)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
            try {
                if (elegir) startActivity(Intent.createChooser(i, null)) else startActivity(i)
            } catch (_: Exception) {
                try { startActivity(Intent.createChooser(Intent(Intent.ACTION_VIEW).setDataAndType(u, "*/*")
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION), null)) } catch (_: Exception) {
                    js(JSONObject().put("tipo", "sinApp"))
                }
            }
        }

        @JavascriptInterface
        fun compartir(rutas: String) = runOnUiThread {
            val i = intentCompartir(rutas) ?: return@runOnUiThread
            try { startActivity(Intent.createChooser(i, null)) } catch (_: Exception) {}
        }

        /** Las apps a las que se puede compartir esto, para la hoja propia (con el tema de la app, no la del sistema).
         *  Contesta {lista: [{p, a, n, i}]}: paquete, actividad, nombre e icono (PNG en base64). Las usadas hace poco, primero. */
        @JavascriptInterface
        fun appsCompartir(p: Int, rutas: String) = enHilo("apps", p) { o ->
            val i = intentCompartir(rutas) ?: throw java.io.IOException("error")
            val pm = packageManager
            val usadas = getSharedPreferences("archivos", MODE_PRIVATE).getString("compartir_usadas", "")!!.split('|').filter { it.isNotEmpty() }
            val apps = pm.queryIntentActivities(i, 0).filter { it.activityInfo.packageName != packageName }
                .map { Triple(it, it.activityInfo.packageName + "/" + it.activityInfo.name, it.loadLabel(pm).toString()) }
                .distinctBy { it.second }
                .sortedWith(compareBy({ usadas.indexOf(it.second).let { x -> if (x < 0) Int.MAX_VALUE else x } }, { it.third.lowercase() }))
            val l = JSONArray()
            for ((ri, clave, nombre) in apps) {
                val png = try {
                    val d = ri.loadIcon(pm); val t = 96
                    val b = android.graphics.Bitmap.createBitmap(t, t, android.graphics.Bitmap.Config.ARGB_8888)
                    d.setBounds(0, 0, t, t); d.draw(android.graphics.Canvas(b))
                    val sal = java.io.ByteArrayOutputStream(); b.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, sal)
                    android.util.Base64.encodeToString(sal.toByteArray(), android.util.Base64.NO_WRAP)
                } catch (_: Exception) { "" }
                l.put(JSONObject().put("p", ri.activityInfo.packageName).put("a", ri.activityInfo.name).put("n", nombre).put("i", png).put("k", clave))
            }
            o.put("lista", l)
        }

        /** Comparte con la app elegida en la hoja propia y la apunta como usada. */
        @JavascriptInterface
        fun compartirCon(rutas: String, paquete: String, actividad: String) = runOnUiThread {
            val i = intentCompartir(rutas) ?: return@runOnUiThread
            i.setClassName(paquete, actividad)
            try { startActivity(i) } catch (_: Exception) { try { startActivity(Intent.createChooser(intentCompartir(rutas)!!, null)) } catch (_: Exception) {} }
            val pr = getSharedPreferences("archivos", MODE_PRIVATE)
            val clave = "$paquete/$actividad"
            val l = listOf(clave) + pr.getString("compartir_usadas", "")!!.split('|').filter { it.isNotEmpty() && it != clave }
            pr.edit().putString("compartir_usadas", l.take(8).joinToString("|")).apply()
        }

        /** «Subir aquí»: el selector de archivos de Android; lo elegido vuelve con {tipo: "subir", rutas}. */
        @JavascriptInterface
        fun elegirParaSubir() = runOnUiThread {
            val i = Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*")
                .putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
            try { startActivityForResult(i, PEDIR_SUBIR) } catch (_: Exception) {}
        }

        /** Lo que otra app compartió con nosotros (se pide una vez y se borra). */
        @JavascriptInterface
        fun recibidos(): String {
            val a = JSONArray()
            for (u in recibidos) {
                val e = Compartido.info("uri:$u")
                a.put(e.json())
            }
            return a.toString()
        }

        @JavascriptInterface
        fun olvidarRecibidos() { recibidos = emptyList() }

        /** Al terminar de guardar lo compartido, la app vuelve a la que lo mandó. */
        @JavascriptInterface
        fun terminarRecibir() = runOnUiThread { recibidos = emptyList(); moveTaskToBack(true) }

        // ---------- ajustes ----------

        @JavascriptInterface
        fun ponerMiniSamba(si: Boolean) = prefs().edit().putBoolean("mini_samba", si).apply()

        @JavascriptInterface
        fun tamCache(): Double = Miniaturas.tamCache(this@MainActivity).toDouble()

        @JavascriptInterface
        fun borrarCache() = thread { Miniaturas.borrarCache(this@MainActivity) }

        @JavascriptInterface
        fun github() = runOnUiThread {
            try { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://github.com/De098"))) } catch (_: Exception) {}
        }

        @JavascriptInterface
        fun codigo() = runOnUiThread {
            try { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://github.com/De098/nata-archivos"))) } catch (_: Exception) {}
        }

        @JavascriptInterface
        fun version(): String = try { packageManager.getPackageInfo(packageName, 0).versionName ?: "" } catch (_: Exception) { "" }

        @JavascriptInterface
        fun copiar(t: String) = runOnUiThread {
            (getSystemService(CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(ClipData.newPlainText("Archivos", t))
        }

        @JavascriptInterface
        fun escala(): Float = resources.configuration.fontScale

        @Suppress("DEPRECATION")
        @JavascriptInterface
        fun tema(oscuro: Boolean, fondo: String) {
            val c = try { Color.parseColor(fondo) } catch (_: Exception) { return }
            runOnUiThread {
                web.setBackgroundColor(c)
                (web.parent as? View)?.setBackgroundColor(c)
                window.decorView.setBackgroundColor(c)
                if (Build.VERSION.SDK_INT >= 30) {
                    val claras = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
                    window.insetsController?.setSystemBarsAppearance(if (oscuro) 0 else claras, claras)
                } else {
                    val claras = View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR or View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR
                    val f = window.decorView.systemUiVisibility and claras.inv()
                    window.decorView.systemUiVisibility = if (oscuro) f else f or claras
                }
            }
        }
    }

    // ---------- permisos ----------

    private fun tienePermiso(): Boolean =
        if (Build.VERSION.SDK_INT >= 30) Environment.isExternalStorageManager()
        else checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED

    private fun pedirPermisoArchivos() {
        if (Build.VERSION.SDK_INT >= 30) {
            try {
                startActivity(Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:$packageName")))
            } catch (_: Exception) {
                try { startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION)) } catch (_: Exception) {}
            }
        } else requestPermissions(arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE, Manifest.permission.WRITE_EXTERNAL_STORAGE), PEDIR_PERMISO)
    }

    /** La primera vez que se copia algo (Android 13+), se pide el permiso de avisos para ver la barra de progreso. */
    private fun pedirAvisosUnaVez() {
        if (Build.VERSION.SDK_INT < 33 || prefs().getBoolean("avisos_pedidos", false)) return
        if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED) return
        prefs().edit().putBoolean("avisos_pedidos", true).apply()
        runOnUiThread { requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 9) }
    }

    override fun onRequestPermissionsResult(code: Int, permisos: Array<out String>, res: IntArray) {
        super.onRequestPermissionsResult(code, permisos, res)
        if (code == PEDIR_PERMISO) js(JSONObject().put("tipo", "vuelta"))
    }

    /** Discos: [nombre, carpeta, se puede quitar]. */
    private fun volumenes(): List<Triple<String, File, Boolean>> {
        val sm = getSystemService(StorageManager::class.java)
        val l = mutableListOf<Triple<String, File, Boolean>>()
        if (Build.VERSION.SDK_INT >= 30) {
            for (v in sm.storageVolumes) {
                val d = v.directory ?: continue
                if (v.state != Environment.MEDIA_MOUNTED && v.state != Environment.MEDIA_MOUNTED_READ_ONLY) continue
                l.add(Triple(if (v.isPrimary) "" else v.getDescription(this), d, v.isRemovable))
            }
        } else {
            l.add(Triple("", Environment.getExternalStorageDirectory(), false))
            for (f in getExternalFilesDirs(null).drop(1)) {
                val raiz = f?.absolutePath?.substringBefore("/Android/data/")?.let(::File) ?: continue
                val v = sm.getStorageVolume(raiz)
                l.add(Triple(v?.getDescription(this) ?: raiz.name, raiz, true))
            }
        }
        return l
    }

    // ---------- ciclo de vida ----------

    override fun onResume() {
        super.onResume()
        ServicioTrabajos.appALaVista = true
        js(JSONObject().put("tipo", "vuelta"))
    }

    override fun onPause() { ServicioTrabajos.appALaVista = false; super.onPause() }

    override fun onDestroy() {
        // solo si sigue siendo el de esta ventana (no el de una nueva que ya se haya abierto)
        if (Trabajos.oyente === oyente) Trabajos.oyente = null
        // si no queda nada copiándose, se cierran las conexiones a Samba
        if (Trabajos.lista.none { it.activo() }) thread { Smb.cerrarTodo() }
        super.onDestroy()
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(estado: Bundle?) {
        super.onCreate(estado)
        Origenes.ctx = applicationContext
        val raiz = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(getColor(R.color.fondo))
        }
        web = WebView(this).apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.setSupportZoom(false)
            settings.textZoom = minOf(100, Math.round(resources.configuration.fontScale * 100))
            settings.allowFileAccess = false
            settings.allowContentAccess = false
            setBackgroundColor(getColor(R.color.fondo))
            webViewClient = Cliente()
            addJavascriptInterface(Puente(), "Arc")
        }
        raiz.addView(web, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        if (Build.VERSION.SDK_INT >= 30) {
            window.setDecorFitsSystemWindows(false)
            raiz.setOnApplyWindowInsetsListener { v, ins ->
                val s = ins.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.ime())
                v.setPadding(s.left, s.top, s.right, s.bottom)
                WindowInsets.CONSUMED
            }
        } else raiz.fitsSystemWindows = true
        setContentView(raiz)
        if (Build.VERSION.SDK_INT >= 33)
            onBackInvokedDispatcher.registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT) { atras() }
        Trabajos.oyente = oyente
        Sincro.programar(this)
        // lo que lleve más de 30 días en las papeleras del móvil se borra ya (las de los servidores, al usarlas)
        thread { for ((_, dir, _) in volumenes()) try { Papelera.listar(Ruta.local(dir)) } catch (_: Exception) {} }
        val deHistorial = ((intent?.flags ?: 0) and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY) != 0
        if (estado == null && !deHistorial) leerCompartido(intent)
        web.loadUrl("https://$HOST/")
    }

    override fun onNewIntent(i: Intent) {
        super.onNewIntent(i)
        setIntent(i)
        if (leerCompartido(i)) js(JSONObject().put("tipo", "recibidos"))
    }

    /** «Compartir» desde otra app → «Guardar en…». true si traía archivos. */
    @Suppress("DEPRECATION")
    private fun leerCompartido(i: Intent?): Boolean {
        val l = when (i?.action) {
            Intent.ACTION_SEND -> listOfNotNull(
                if (Build.VERSION.SDK_INT >= 33) i.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java) else i.getParcelableExtra(Intent.EXTRA_STREAM))
            Intent.ACTION_SEND_MULTIPLE ->
                (if (Build.VERSION.SDK_INT >= 33) i.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri::class.java) else i.getParcelableArrayListExtra(Intent.EXTRA_STREAM)) ?: emptyList()
            else -> emptyList()
        }
        // nunca archivos de la propia app (content://…archivos.ver) ni rutas sueltas
        val buenos = l.filter { it.scheme == "content" && it.authority != Proveedor.AUTORIDAD }
        if (buenos.isEmpty()) return false
        recibidos = buenos
        return true
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(code: Int, res: Int, datos: Intent?) {
        super.onActivityResult(code, res, datos)
        if (code != PEDIR_SUBIR || res != RESULT_OK || datos == null) return
        val us = mutableListOf<Uri>()
        datos.clipData?.let { c -> for (k in 0 until c.itemCount) us.add(c.getItemAt(k).uri) }
        if (us.isEmpty()) datos.data?.let { us.add(it) }
        val a = JSONArray(); us.forEach { a.put("uri:$it") }
        js(JSONObject().put("tipo", "subir").put("rutas", a))
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() = atras()

    private fun atras() {
        web.evaluateJavascript("window.atras ? atras() : false") { r -> if (r != "true") moveTaskToBack(true) }
    }

    private fun js(o: JSONObject) {
        val t = o.toString().replace("\u2028", "\\u2028").replace("\u2029", "\\u2029")
        runOnUiThread { if (!isDestroyed) web.evaluateJavascript("window.alNativo && window.alNativo($t)", null) }
    }

    private fun mimeWeb(p: String) = when (p.substringAfterLast('.', "")) {
        "html" -> "text/html"; "js" -> "text/javascript"; "css" -> "text/css"; "svg" -> "image/svg+xml"
        "png" -> "image/png"; "woff2" -> "font/woff2"; else -> "application/octet-stream"
    }

    private fun vacio(codigo: Int) = WebResourceResponse("text/plain", "utf-8", codigo, "No", emptyMap(), ByteArrayInputStream(ByteArray(0)))

    private inner class Cliente : WebViewClient() {
        override fun shouldInterceptRequest(v: WebView, r: WebResourceRequest): WebResourceResponse? {
            if (r.url.host != HOST) return vacio(404)
            val path = r.url.path ?: "/"
            // miniaturas y fotos para el visor: los archivos se leen aquí (este método va en un hilo aparte)
            if (path == "/mini") {
                val ruta = r.url.getQueryParameter("r") ?: return vacio(404)
                val b = Miniaturas.obtener(this@MainActivity, ruta, prefs().getBoolean("mini_samba", true)) ?: return vacio(404)
                return WebResourceResponse("image/jpeg", null, 200, "OK", mapOf("Cache-Control" to "max-age=86400"), ByteArrayInputStream(b))
            }
            if (path == "/ver") {
                val ruta = r.url.getQueryParameter("r") ?: return vacio(404)
                if (!Ruta.esLocal(ruta) && !Ruta.esSmb(ruta)) return vacio(404)
                return try {
                    WebResourceResponse(Proveedor.mime(Ruta.nombre(ruta)), null, 200, "OK", emptyMap(), Origenes.de(ruta).leer(ruta).buffered(1 shl 16))
                } catch (_: Exception) { vacio(404) }
            }
            var p = path
            if (p == "/") p = "/archivos.html"
            if (p.contains("..")) return vacio(404)
            return try { WebResourceResponse(mimeWeb(p), "utf-8", assets.open("web$p")) } catch (_: Exception) { vacio(404) }
        }

        override fun shouldOverrideUrlLoading(v: WebView, r: WebResourceRequest): Boolean = r.url.host != HOST
    }
}

/** Ayudas de texto: comparar sin tildes ni mayúsculas, y leer texto que no sea UTF-8. */
object Texto {
    fun plano(s: String): String = java.text.Normalizer.normalize(s.lowercase(), java.text.Normalizer.Form.NFD).replace(Regex("\\p{Mn}+"), "")

    fun decodificar(b: ByteArray): String {
        if (b.size >= 3 && b[0] == 0xEF.toByte() && b[1] == 0xBB.toByte() && b[2] == 0xBF.toByte()) return String(b, 3, b.size - 3, Charsets.UTF_8)
        if (b.size >= 2 && b[0] == 0xFF.toByte() && b[1] == 0xFE.toByte()) return String(b, 2, b.size - 2, Charsets.UTF_16LE)
        if (b.size >= 2 && b[0] == 0xFE.toByte() && b[1] == 0xFF.toByte()) return String(b, 2, b.size - 2, Charsets.UTF_16BE)
        val dec = Charsets.UTF_8.newDecoder()
        try { return dec.decode(java.nio.ByteBuffer.wrap(b)).toString() } catch (_: Exception) {}
        // un trozo cortado a mitad de una letra al final no cuenta como «no es UTF-8» (una letra son hasta 4 bytes:
        // se prueba quitando 1, 2 y 3; antes se quitaban 3 de golpe y a veces quedaba media letra → salía como Latin-1)
        for (k in 1..3) if (b.size > k) try { return dec.decode(java.nio.ByteBuffer.wrap(b, 0, b.size - k)).toString() } catch (_: Exception) {}
        return String(b, Charsets.ISO_8859_1)
    }
}
