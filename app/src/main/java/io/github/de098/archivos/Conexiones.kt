package io.github.de098.archivos

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Un servidor Samba guardado.
 *  - host: dirección de casa (192.168.1.145, servidor.local…); host2: otra para cuando la primera no responde
 *    (por ejemplo la de Tailscale, fuera de casa). Se prueba primero la que funcionó la última vez.
 *  - smb: versiones que se ofrecen al servidor: "auto" (2.0.2 a 3.1.1), "3" (solo 3.x) o una fija ("3.1.1", "2.1"…)
 *  - mac: si se rellena y el servidor no contesta, la app puede despertarlo (Wake on LAN)
 *  - compartida: si se rellena, al abrir el servidor se entra directamente en esa carpeta compartida
 */
data class Conexion(
    val id: String,
    val nombre: String,
    val host: String,
    val host2: String = "",
    val puerto: Int = 445,
    val usuario: String = "",
    val dominio: String = "",
    val claveCifrada: String = "",
    val invitado: Boolean = false,
    val compartida: String = "",
    val smb: String = "auto",
    val cifrar: Boolean = false,
    val mac: String = "",
) {
    fun hosts() = listOf(host, host2).map { it.trim() }.filter { it.isNotEmpty() }.distinct()

    /** Para la página: sin la contraseña (solo si hay una guardada). */
    fun json(): JSONObject = JSONObject().put("id", id).put("nombre", nombre).put("host", host).put("host2", host2)
        .put("puerto", puerto).put("usuario", usuario).put("dominio", dominio).put("hayClave", claveCifrada.isNotEmpty())
        .put("invitado", invitado).put("compartida", compartida).put("smb", smb).put("cifrar", cifrar).put("mac", mac)

    fun guardable(): JSONObject = json().apply { remove("hayClave"); put("clave", claveCifrada) }

    companion object {
        fun de(o: JSONObject) = Conexion(
            id = o.optString("id"), nombre = o.optString("nombre").trim(), host = limpiaHost(o.optString("host")),
            host2 = limpiaHost(o.optString("host2")), puerto = o.optInt("puerto", 445).let { if (it in 1..65535) it else 445 },
            usuario = o.optString("usuario").trim(), dominio = o.optString("dominio").trim(), claveCifrada = o.optString("clave"),
            invitado = o.optBoolean("invitado"), compartida = o.optString("compartida").trim().trim('/', '\\'),
            smb = o.optString("smb", "auto").ifBlank { "auto" }, cifrar = o.optBoolean("cifrar"), mac = o.optString("mac").trim(),
        )

        /** Acepta lo que la gente copia: «smb://192.168.1.145/discos», «\\servidor», con espacios… → solo el nombre o la IP. */
        fun limpiaHost(h: String): String = h.trim().removePrefix("smb://").removePrefix("\\\\").trimStart('/', '\\')
            .substringBefore('/').substringBefore('\\').trim()
    }
}

object Conexiones {
    private fun prefs(c: Context) = c.getSharedPreferences("archivos", Context.MODE_PRIVATE)

    fun lista(c: Context): List<Conexion> {
        val a = try { JSONArray(prefs(c).getString("conexiones", "[]")) } catch (_: Exception) { JSONArray() }
        return (0 until a.length()).mapNotNull { a.optJSONObject(it)?.let(Conexion::de) }
    }

    fun buscar(c: Context, id: String) = lista(c).firstOrNull { it.id == id }

    fun guardar(c: Context, x: Conexion) {
        val l = lista(c).toMutableList()
        val i = l.indexOfFirst { it.id == x.id }
        if (i >= 0) l[i] = x else l.add(x)
        escribir(c, l)
    }

    fun borrar(c: Context, id: String) = escribir(c, lista(c).filter { it.id != id })

    /** Cambia el orden (lista de ids en el orden nuevo). */
    fun ordenar(c: Context, ids: List<String>) {
        val l = lista(c)
        escribir(c, l.sortedBy { ids.indexOf(it.id).let { i -> if (i < 0) Int.MAX_VALUE else i } })
    }

    private fun escribir(c: Context, l: List<Conexion>) {
        val a = JSONArray(); l.forEach { a.put(it.guardable()) }
        prefs(c).edit().putString("conexiones", a.toString()).apply()
    }

    /** La dirección que funcionó la última vez (se prueba primero). */
    fun ultimoHost(c: Context, id: String): String? = prefs(c).getString("host_$id", null)
    fun ponerUltimoHost(c: Context, id: String, h: String) = prefs(c).edit().putString("host_$id", h).apply()
}

/**
 * Las contraseñas de Samba se guardan cifradas con una llave del almacén de llaves de Android (no sale del móvil
 * y no va en las copias de seguridad: la app tiene allowBackup="false").
 */
object Cifra {
    private const val ALIAS = "nata-archivos-claves"

    private fun llave(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getEntry(ALIAS, null) as? KeyStore.SecretKeyEntry)?.let { return it.secretKey }
        val g = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        g.init(KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256).build())
        return g.generateKey()
    }

    fun cifrar(t: String): String {
        if (t.isEmpty()) return ""
        val c = Cipher.getInstance("AES/GCM/NoPadding"); c.init(Cipher.ENCRYPT_MODE, llave())
        val b = c.doFinal(t.toByteArray(Charsets.UTF_8))
        return Base64.encodeToString(c.iv, Base64.NO_WRAP) + ":" + Base64.encodeToString(b, Base64.NO_WRAP)
    }

    fun descifrar(t: String): String {
        if (t.isEmpty()) return ""
        return try {
            val (iv, b) = t.split(":").let { Base64.decode(it[0], Base64.NO_WRAP) to Base64.decode(it[1], Base64.NO_WRAP) }
            val c = Cipher.getInstance("AES/GCM/NoPadding"); c.init(Cipher.DECRYPT_MODE, llave(), GCMParameterSpec(128, iv))
            String(c.doFinal(b), Charsets.UTF_8)
        } catch (_: Exception) { "" }
    }
}
