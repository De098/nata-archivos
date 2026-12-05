package io.github.de098.archivos

import android.content.Context
import android.net.ConnectivityManager
import org.json.JSONArray
import org.json.JSONObject
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** Buscar servidores Samba en la red de casa y despertar uno dormido (Wake on LAN). */
object Red {

    /** IP del móvil en la red local (wifi o cable) y largo del prefijo, o null si no hay red local. */
    private fun miRed(c: Context): Pair<Inet4Address, Int>? {
        val cm = c.getSystemService(ConnectivityManager::class.java) ?: return null
        val redes = listOfNotNull(cm.activeNetwork) + cm.allNetworks.toList()
        for (n in redes) {
            val lp = cm.getLinkProperties(n) ?: continue
            for (la in lp.linkAddresses) {
                val a = la.address
                if (a is Inet4Address && a.isSiteLocalAddress) return a to la.prefixLength
            }
        }
        return null
    }

    /**
     * Mira las 254 direcciones de alrededor del móvil (la misma /24) con el puerto 445 abierto y les pregunta el nombre
     * (NetBIOS, que Samba contesta). avance(hechas, total) va informando.
     */
    fun buscar(c: Context, avance: (Int, Int) -> Unit): JSONObject {
        val (yo, _) = miRed(c) ?: return JSONObject().put("ok", false).put("error", "sin_wifi")
        val b = yo.address
        val base = "${b[0].toInt() and 255}.${b[1].toInt() and 255}.${b[2].toInt() and 255}."
        val mio = b[3].toInt() and 255
        val total = 254
        val hechas = AtomicInteger(0)
        val halladas = java.util.Collections.synchronizedList(mutableListOf<String>())
        val pool = Executors.newFixedThreadPool(48)
        for (i in 1..254) pool.execute {
            if (i != mio) try {
                Socket().use { s -> s.connect(InetSocketAddress(base + i, 445), 400); halladas.add(base + i) }
            } catch (_: Exception) {}
            val h = hechas.incrementAndGet()
            if (h % 16 == 0) avance(h, total)
        }
        pool.shutdown(); pool.awaitTermination(30, TimeUnit.SECONDS)
        val a = JSONArray()
        halladas.sortedBy { it.substringAfterLast('.').toInt() }.forEach { ip ->
            a.put(JSONObject().put("ip", ip).put("nombre", nombreNetbios(ip) ?: ""))
        }
        return JSONObject().put("ok", true).put("lista", a).put("red", base + "0/24")
    }

    /** Pregunta «¿cómo te llamas?» (NetBIOS NBSTAT, puerto 137). null si no contesta. */
    fun nombreNetbios(ip: String): String? = try {
        DatagramSocket().use { s ->
            s.soTimeout = 700
            val q = ByteArray(50)
            q[0] = 0x4e; q[1] = 0x41          // número de pregunta cualquiera
            q[5] = 1                          // una pregunta
            q[12] = 0x20                      // nombre «*» codificado: 32 letras
            q[13] = 'C'.code.toByte(); q[14] = 'K'.code.toByte()
            for (i in 15 until 45) q[i] = 'A'.code.toByte()
            q[45] = 0; q[46] = 0; q[47] = 0x21; q[48] = 0; q[49] = 1   // tipo NBSTAT, clase IN
            s.send(DatagramPacket(q, q.size, InetAddress.getByName(ip), 137))
            val r = ByteArray(1024); val p = DatagramPacket(r, r.size); s.receive(p)
            // cabecera 12 + nombre 34 + tipo/clase 4 + ttl 4 + largo 2 = 56; luego cuántos nombres y 18 bytes por nombre
            val n = r[56].toInt() and 255
            var nombre: String? = null
            for (k in 0 until n) {
                val o = 57 + k * 18
                if (o + 18 > p.length) break
                val sufijo = r[o + 15].toInt() and 255
                val grupo = (r[o + 16].toInt() and 0x80) != 0
                if (sufijo == 0x20 || (sufijo == 0 && !grupo)) {
                    nombre = String(r, o, 15, Charsets.US_ASCII).trim()
                    if (sufijo == 0x20) break
                }
            }
            nombre?.takeIf { it.isNotBlank() }
        }
    } catch (_: Exception) { null }

    fun macBytes(mac: String): ByteArray? {
        val h = mac.filter { it.isLetterOrDigit() }
        if (h.length != 12 || !h.all { it in "0123456789abcdefABCDEF" }) return null
        return ByteArray(6) { h.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
    }

    /** Paquete mágico a toda la red (y a la dirección de difusión de la red del móvil), puertos 9 y 7. */
    fun despertar(c: Context, mac: String, hosts: List<String>): Boolean {
        val m = macBytes(mac) ?: return false
        val p = ByteArray(102)
        for (i in 0 until 6) p[i] = 0xff.toByte()
        for (i in 1..16) System.arraycopy(m, 0, p, i * 6, 6)
        val destinos = mutableListOf("255.255.255.255")
        miRed(c)?.let { (a, pre) ->
            val n = a.address.fold(0L) { s, x -> (s shl 8) or (x.toLong() and 255) }
            val mascara = if (pre <= 0) 0L else (0xffffffffL shl (32 - pre)) and 0xffffffffL
            val bc = (n and mascara) or (mascara.inv() and 0xffffffffL)
            destinos.add("${bc shr 24 and 255}.${bc shr 16 and 255}.${bc shr 8 and 255}.${bc and 255}")
        }
        destinos.addAll(hosts.filter { it.isNotBlank() })   // también directo (vale si el router lo deja pasar)
        var algo = false
        try {
            DatagramSocket().use { s ->
                s.broadcast = true
                repeat(3) {
                    for (d in destinos.distinct()) for (puerto in intArrayOf(9, 7)) try {
                        s.send(DatagramPacket(p, p.size, InetAddress.getByName(d), puerto)); algo = true
                    } catch (_: Exception) {}
                    Thread.sleep(150)
                }
            }
        } catch (_: Exception) {}
        return algo
    }
}
