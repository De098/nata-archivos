package io.github.de098.archivos

import android.content.Context
import android.os.Build
import android.os.Environment
import android.os.storage.StorageManager
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException

/**
 * Papelera: lo borrado va a una carpeta oculta «.papelera» en la raíz de su disco del móvil o de su carpeta compartida
 * del servidor (así se mueve al momento, sin copiar), y a los 30 días se borra del todo.
 * Dentro, cada cosa se guarda con un nombre propio (su número) y «indice.json» apunta su nombre, de dónde vino y cuándo
 * se borró. En el móvil lleva un «.nomedia» para que la galería no enseñe las fotos borradas.
 */
object Papelera {
    const val CARPETA = ".papelera"
    private const val DIAS = 30
    private const val INDICE = "indice.json"

    data class Item(val id: String, val nombre: String, val origen: String, val fecha: Long, val carpeta: Boolean, val tam: Long) {
        fun json(raiz: String): JSONObject = JSONObject().put("id", id).put("n", nombre).put("o", origen).put("f", fecha)
            .put("d", carpeta).put("s", tam).put("r", Ruta.hijo(carpeta(raiz), id)).put("raiz", raiz)
            .put("quedan", maxOf(0L, (fecha + DIAS * 86_400_000L - System.currentTimeMillis()) / 86_400_000L))
    }

    private val cerrojo = Any()

    /** Dónde va la papelera de r: la raíz de su disco del móvil o de su carpeta compartida. null = no tiene.
     *  Si r ya está dentro de una papelera, la raíz es donde está esa papelera. */
    fun raiz(r: String): String? {
        val t = r.trimEnd('/').split('/')
        val k = t.indexOf(CARPETA)
        if (k > 0) return t.subList(0, k).joinToString("/")
        return candidatas(r).firstOrNull()
    }

    /** Sitios donde puede ir la papelera de r, por orden. En Samba, primero la raíz de la compartida; si ahí no se
     *  puede (no hay permiso, o lo de dentro es otro disco montado y no se puede mover de uno a otro sin copiar),
     *  la carpeta de primer nivel donde está r (p. ej. «discos/almacen» en un servidor que comparte varios discos). */
    fun candidatas(r: String): List<String> = when {
        Ruta.esSmb(r) -> Smb.partes(r).let { x ->
            if (x.compartida.isEmpty()) emptyList() else {
                val base = "smb://${x.id}/${x.compartida}"
                val primera = r.removePrefix("$base/").trim('/').split('/')
                if (primera.size >= 2 && primera[0].isNotEmpty()) listOf(base, Ruta.hijo(base, primera[0])) else listOf(base)
            }
        }
        Ruta.esLocal(r) -> listOfNotNull(volumen(Ruta.archivo(r))?.let { Ruta.local(it) })
        else -> emptyList()
    }

    private fun volumen(f: File): File? {
        if (Build.VERSION.SDK_INT >= 30) try {
            Origenes.ctx.getSystemService(StorageManager::class.java).getStorageVolume(f)?.directory?.let { return it }
        } catch (_: Exception) {}
        val p = f.absolutePath
        val ext = Environment.getExternalStorageDirectory()
        if (p == ext.absolutePath || p.startsWith(ext.absolutePath + "/")) return ext
        val t = p.split('/')            // /storage/XXXX-XXXX/… (tarjeta o USB)
        return if (t.size >= 3 && t[1] == "storage" && t[2].isNotEmpty()) File("/storage/${t[2]}") else null
    }

    fun carpeta(raiz: String) = Ruta.hijo(raiz, CARPETA)

    /** ¿Está r dentro de una papelera (o es la propia papelera)? Entonces borrar es del todo. */
    fun esDePapelera(r: String) = r.trimEnd('/').split('/').contains(CARPETA)

    /** Las papeleras usadas alguna vez (para la pantalla «Papelera»). */
    fun conocidas(c: Context): List<String> = c.getSharedPreferences("archivos", Context.MODE_PRIVATE)
        .getStringSet("papeleras", emptySet())!!.sorted()

    private fun apuntar(raiz: String) {
        val p = Origenes.ctx.getSharedPreferences("archivos", Context.MODE_PRIVATE)
        val s = p.getStringSet("papeleras", emptySet())!!
        if (raiz !in s) p.edit().putStringSet("papeleras", s + raiz).apply()
    }

    /** Se olvida de las papeleras de un servidor que se ha quitado de la app. */
    fun olvidarServidor(c: Context, id: String) {
        val p = c.getSharedPreferences("archivos", Context.MODE_PRIVATE)
        val s = p.getStringSet("papeleras", emptySet())!!
        p.edit().putStringSet("papeleras", s.filterNot { it.startsWith("smb://$id/") }.toSet()).apply()
    }

    private fun leerIndice(raiz: String): MutableList<Item> {
        val r = Ruta.hijo(carpeta(raiz), INDICE)
        val o = Origenes.de(r)
        if (!o.existe(r)) return mutableListOf()
        // si no se puede leer (se cortó la red) se para aquí: con una lista vacía se perdería lo apuntado al escribirla
        val t = o.leer(r).use { it.readBytes() }.toString(Charsets.UTF_8)
        val a = try { JSONArray(t) } catch (_: Exception) { JSONArray() }
        return (0 until a.length()).mapNotNull { a.optJSONObject(it) }.mapNotNull { j ->
            try { Item(j.getString("id"), j.getString("n"), j.getString("o"), j.getLong("f"), j.optBoolean("d"), j.optLong("s")) } catch (_: Exception) { null }
        }.toMutableList()
    }

    private fun escribirIndice(raiz: String, l: List<Item>) {
        val a = JSONArray()
        l.forEach { a.put(JSONObject().put("id", it.id).put("n", it.nombre).put("o", it.origen).put("f", it.fecha).put("d", it.carpeta).put("s", it.tam)) }
        val r = Ruta.hijo(carpeta(raiz), INDICE)
        val o = Origenes.de(r); val tmp = Ruta.provisional(r)
        o.escribir(tmp).use { it.write(a.toString().toByteArray(Charsets.UTF_8)) }
        if (!o.sustituir(tmp, r)) throw IOException("no_se_pudo")
    }

    /** Manda r a la papelera (moviéndolo, al momento) y devuelve la raíz de la papelera usada.
     *  Si no se puede en ninguna, IOException("papelera_mal"). */
    fun mandar(r: String): String {
        val o = Origenes.de(r)
        val e = o.info(r)
        synchronized(cerrojo) {
            for (raiz in candidatas(r)) {
                val dir = carpeta(raiz)
                val nueva = !o.existe(dir)
                if (nueva) {
                    try { o.crearCarpeta(dir) } catch (_: Exception) { continue }
                    if (Ruta.esLocal(dir)) try { File(Ruta.archivo(dir), ".nomedia").createNewFile() } catch (_: Exception) {}
                }
                val l = leerIndice(raiz)      // antes de mover: si falla, no se ha tocado nada
                val id = "${System.currentTimeMillis()}-${(1000..9999).random()}"
                if (!o.moverRapido(r, Ruta.hijo(dir, id))) {
                    // no se pudo mover ahí: si la carpeta la acabamos de crear, fuera, para no dejar papeleras vacías
                    if (nueva) try { if (o.listar(dir).isEmpty()) o.borrar(dir) } catch (_: Exception) {}
                    continue
                }
                l.add(Item(id, e.nombre, r, System.currentTimeMillis(), e.carpeta, e.tam))
                try { escribirIndice(raiz, l) } catch (x: Exception) {
                    o.moverRapido(Ruta.hijo(dir, id), r)      // sin apuntar no se podría recuperar: vuelve a su sitio
                    throw x
                }
                apuntar(raiz)
                return raiz
            }
        }
        throw IOException("papelera_mal")
    }

    /** Lo que hay en esa papelera, más nuevo primero. Antes borra del todo lo que lleve más de 30 días. */
    fun listar(raiz: String): List<Item> = synchronized(cerrojo) {
        val dir = carpeta(raiz)
        val o = Origenes.de(dir)
        if (!o.existe(dir)) return emptyList()
        val l = leerIndice(raiz)
        val limite = System.currentTimeMillis() - DIAS * 86_400_000L
        for (v in l.filter { it.fecha < limite }) try { o.borrar(Ruta.hijo(dir, v.id)) } catch (_: Exception) {}
        // lo que ya no está (alguien lo quitó a mano) también sale del índice
        val hay = o.listar(dir).map { it.nombre }.toSet()
        val quedan = l.filter { it.fecha >= limite && it.id in hay }
        if (quedan.size != l.size) escribirIndice(raiz, quedan)
        quedan.sortedByDescending { it.fecha }
    }

    /** Vuelve a dejarlo donde estaba (si ya hay algo con ese nombre, «nombre (1)»). Devuelve dónde quedó. */
    fun recuperar(item: String): String = synchronized(cerrojo) {
        val raiz = raiz(item) ?: throw IOException("no_existe")
        val id = Ruta.nombre(item)
        val l = leerIndice(raiz)
        val x = l.firstOrNull { it.id == id } ?: throw IOException("no_existe")
        val o = Origenes.de(item)
        val padre = Ruta.padre(x.origen) ?: raiz
        crearCamino(padre)
        val dst = if (o.existe(x.origen)) Trabajos.nombreLibre(padre, x.nombre) else x.origen
        if (!o.moverRapido(item, dst)) throw IOException("no_se_pudo")
        l.remove(x)
        escribirIndice(raiz, l)
        dst
    }

    private fun crearCamino(r: String) {
        val o = Origenes.de(r)
        if (o.existe(r)) return
        Ruta.padre(r)?.let { crearCamino(it) }
        o.crearCarpeta(r)
    }

    /** Borra del todo una cosa de la papelera. */
    fun borrarDelTodo(item: String) = synchronized(cerrojo) {
        val raiz = raiz(item) ?: throw IOException("no_existe")
        val id = Ruta.nombre(item)
        Origenes.de(item).borrar(item)
        val l = leerIndice(raiz)
        if (l.removeAll { it.id == id }) escribirIndice(raiz, l)
    }

    /** Vacía la papelera entera; va dando el nombre de lo que borra. */
    fun vaciar(raiz: String, cada: (String) -> Unit) = synchronized(cerrojo) {
        val dir = carpeta(raiz)
        val o = Origenes.de(dir)
        if (!o.existe(dir)) return
        val nombres = leerIndice(raiz).associate { it.id to it.nombre }
        for (e in o.listar(dir)) {
            if (e.nombre == INDICE || e.nombre == ".nomedia") continue
            cada(nombres[e.nombre] ?: e.nombre)
            o.borrar(e.ruta)
        }
        escribirIndice(raiz, emptyList())
    }
}
