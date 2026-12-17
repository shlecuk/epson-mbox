package ua.anvilbrain.epsonmbox

import java.io.ByteArrayOutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.SocketTimeoutException
import java.security.MessageDigest
import kotlin.random.Random

/**
 * Протокол Epson поверх SNMP v1.
 * Команда = 2 ASCII-символи + довжина payload (LE16) + payload,
 * дописана байтами до OID 1.3.6.1.4.1.1248.1.2.2.44.1.1.2.1.
 */
object EpsonSnmp {
    private val EPSON_CTRL = intArrayOf(1, 3, 6, 1, 4, 1, 1248, 1, 2, 2, 44, 1, 1, 2, 1)
    private val IEEE1284_ID = intArrayOf(1, 3, 6, 1, 4, 1, 2699, 1, 2, 1, 2, 1, 1, 3, 1)
    private val SYS_DESCR = intArrayOf(1, 3, 6, 1, 2, 1, 1, 1, 0)

    // ---------------------------------------------------------------- BER

    private fun len(n: Int): ByteArray {
        if (n < 0x80) return byteArrayOf(n.toByte())
        val b = ByteArrayOutputStream()
        var v = n
        val tmp = ArrayList<Byte>()
        while (v > 0) { tmp.add(0, (v and 0xFF).toByte()); v = v ushr 8 }
        b.write(0x80 or tmp.size)
        tmp.forEach { b.write(it.toInt()) }
        return b.toByteArray()
    }

    private fun tlv(tag: Int, value: ByteArray): ByteArray =
        byteArrayOf(tag.toByte()) + len(value.size) + value

    private fun int(v: Int): ByteArray {
        val bytes = java.math.BigInteger.valueOf(v.toLong()).toByteArray()
        return tlv(0x02, bytes)
    }

    private fun oid(o: IntArray): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(40 * o[0] + o[1])
        for (i in 2 until o.size) {
            var sub = o[i]
            val chunk = ArrayList<Int>()
            chunk.add(sub and 0x7F)
            sub = sub ushr 7
            while (sub != 0) { chunk.add(0x80 or (sub and 0x7F)); sub = sub ushr 7 }
            chunk.reversed().forEach { out.write(it) }
        }
        return tlv(0x06, out.toByteArray())
    }

    fun getRequest(o: IntArray, reqId: Int): ByteArray {
        val varbind = tlv(0x30, oid(o) + byteArrayOf(0x05, 0x00))
        val pdu = tlv(0xA0, int(reqId) + int(0) + int(0) + tlv(0x30, varbind))
        return tlv(0x30, int(0) + tlv(0x04, "public".toByteArray()) + pdu)
    }

    private class Tlv(val tag: Int, val value: ByteArray, val next: Int)

    private fun readTlv(buf: ByteArray, start: Int): Tlv {
        var p = start
        val tag = buf[p++].toInt() and 0xFF
        var n = buf[p++].toInt() and 0xFF
        if (n and 0x80 != 0) {
            val k = n and 0x7F
            n = 0
            repeat(k) { n = (n shl 8) or (buf[p++].toInt() and 0xFF) }
        }
        return Tlv(tag, buf.copyOfRange(p, p + n), p + n)
    }

    private fun toInt(b: ByteArray) = java.math.BigInteger(b).toInt()

    /** -> (reqId, errorStatus, value) */
    fun parseResponse(data: ByteArray): Triple<Int, Int, ByteArray> {
        val msg = readTlv(data, 0).value
        var t = readTlv(msg, 0)              // version
        t = readTlv(msg, t.next)              // community
        val pduT = readTlv(msg, t.next)
        require(pduT.tag == 0xA2) { "не GetResponse" }
        val pdu = pduT.value
        val rid = readTlv(pdu, 0)
        val err = readTlv(pdu, rid.next)
        val idx = readTlv(pdu, err.next)
        val vbl = readTlv(pdu, idx.next).value
        val vb = readTlv(vbl, 0).value
        val o = readTlv(vb, 0)
        val v = readTlv(vb, o.next)
        return Triple(toInt(rid.value), toInt(err.value), v.value)
    }

    // ---------------------------------------------------------------- transport

    fun get(ip: String, o: IntArray, timeoutMs: Int = 3000, retries: Int = 2): ByteArray {
        val rid = Random.nextInt(1, 0x7FFFFF)
        val req = getRequest(o, rid)
        DatagramSocket().use { s ->
            s.soTimeout = timeoutMs
            val addr = InetAddress.getByName(ip)
            repeat(retries + 1) {
                s.send(DatagramPacket(req, req.size, addr, 161))
                try {
                    while (true) {
                        val buf = ByteArray(65535)
                        val pkt = DatagramPacket(buf, buf.size)
                        s.receive(pkt)
                        val (r, err, value) = parseResponse(buf.copyOf(pkt.length))
                        if (r == rid) {
                            if (err != 0) throw IllegalStateException("SNMP помилка $err")
                            return value
                        }
                    }
                } catch (_: SocketTimeoutException) { }
            }
        }
        throw IllegalStateException("Принтер $ip не відповідає (SNMP)")
    }

    fun command(ip: String, cmd: String, payload: ByteArray): ByteArray {
        val raw = cmd.toByteArray(Charsets.US_ASCII) +
            byteArrayOf((payload.size and 0xFF).toByte(), (payload.size ushr 8).toByte()) + payload
        return get(ip, EPSON_CTRL + raw.map { it.toInt() and 0xFF }.toIntArray())
    }

    /** SNMP-broadcast у локальній мережі. -> список (ip, опис) */
    fun discover(timeoutMs: Long = 2500): List<Pair<String, String>> {
        val found = LinkedHashMap<String, String>()
        val req = getRequest(SYS_DESCR, 4242)
        DatagramSocket().use { s ->
            s.broadcast = true
            s.soTimeout = 300
            s.send(DatagramPacket(req, req.size, InetAddress.getByName("255.255.255.255"), 161))
            val end = System.currentTimeMillis() + timeoutMs
            while (System.currentTimeMillis() < end) {
                try {
                    val buf = ByteArray(65535)
                    val pkt = DatagramPacket(buf, buf.size)
                    s.receive(pkt)
                    val (_, _, v) = parseResponse(buf.copyOf(pkt.length))
                    found[pkt.address.hostAddress ?: continue] = String(v, Charsets.ISO_8859_1)
                } catch (_: SocketTimeoutException) {
                } catch (_: Exception) {
                }
            }
        }
        return found.map { it.key to it.value }
    }

    // ---------------------------------------------------------------- Epson

    data class Box(val code: Int, val status: String, val bypassCount: Int?)
    data class Status(
        val model: String, val serial: String, val state: String,
        val error: String?, val boxes: List<Box>,
    )

    private val ERRORS = mapOf(
        0x00 to "Фатальна помилка", 0x02 to "Відкрита кришка", 0x04 to "Зам'ятий папір",
        0x05 to "Закінчилось чорнило", 0x06 to "Немає паперу", 0x10 to "Переповнений памперс",
        0x22 to "Немає боксу обслуговування", 0x36 to "Відкрита кришка боксу",
        0x41 to "Потрібне обслуговування", 0x47 to "Друк заблоковано",
        0x4A to "Бокс майже повний",
    )
    private val STATES = mapOf(
        0x00 to "помилка", 0x01 to "самодрук", 0x02 to "зайнятий", 0x03 to "очікує",
        0x04 to "готовий", 0x05 to "пауза", 0x07 to "чистка", 0x0F to "тест дюз",
    )
    private val BOX = mapOf(0 to "не повний", 1 to "майже повний", 2 to "ПОВНИЙ")

    private fun indexOf(data: ByteArray, pat: ByteArray): Int {
        outer@ for (i in 0..data.size - pat.size) {
            for (j in pat.indices) if (data[i + j] != pat[j]) continue@outer
            return i
        }
        return -1
    }

    fun parseSt2(data: ByteArray, model: String = "?", fallbackSerial: String = ""): Status {
        val hdr = "BDC ST2\r\n".toByteArray(Charsets.US_ASCII)
        val i = indexOf(data, hdr)
        require(i >= 0) { "Принтер повернув не статус ST2" }
        var p = i + hdr.size
        val ln = (data[p].toInt() and 0xFF) or ((data[p + 1].toInt() and 0xFF) shl 8)
        p += 2
        val end = minOf(data.size, p + ln)
        var state = "?"; var error: String? = null; var serial = ""
        val boxes = ArrayList<Box>()
        while (p + 2 <= end) {
            val t = data[p].toInt() and 0xFF
            val n = data[p + 1].toInt() and 0xFF
            val item = data.copyOfRange(p + 2, minOf(end, p + 2 + n))
            p += 2 + n
            if (item.isEmpty()) continue
            val b0 = item[0].toInt() and 0xFF
            when (t) {
                0x01 -> state = STATES[b0] ?: "0x%02X".format(b0)
                0x02 -> error = ERRORS[b0] ?: "код 0x%02X".format(b0)
                0x37 -> if (b0 == 1 || b0 == 2) {
                    var k = 1
                    while (k < item.size) {
                        val c = item[k].toInt() and 0xFF
                        val cnt = if (b0 == 2 && k + 1 < item.size) item[k + 1].toInt() and 0xFF else null
                        boxes.add(Box(c, BOX[c] ?: "? ($c)", cnt))
                        k += b0
                    }
                }
                0x40 -> serial = String(item, Charsets.US_ASCII).trim('\u0000', ' ')
            }
        }
        return Status(model, serial.ifEmpty { fallbackSerial }, state, error, boxes)
    }

    private fun parse1284(s: String): Map<String, String> =
        s.split(";").mapNotNull { part ->
            val k = part.indexOf(':')
            if (k > 0) part.substring(0, k).trim() to part.substring(k + 1).trim() else null
        }.toMap()

    fun status(ip: String): Status {
        val ident = try {
            parse1284(String(get(ip, IEEE1284_ID), Charsets.US_ASCII))
        } catch (_: Exception) { emptyMap() }
        val model = ident["MDL"] ?: ident["MODEL"] ?: "?"
        return parseSt2(command(ip, "st", byteArrayOf(0x01)), model, ident["SN"] ?: "")
    }

    /** Команда rw: знімає блок «бокс повний» до вимкнення принтера. */
    fun bypass(ip: String, serial: String): Pair<Boolean, String> {
        require(serial.isNotEmpty()) { "Невідомий серійний номер" }
        val sha = MessageDigest.getInstance("SHA-1").digest(serial.toByteArray(Charsets.US_ASCII))
        val reply = String(command(ip, "rw", byteArrayOf(0x01, 0x00) + sha), Charsets.US_ASCII)
        return (reply.contains("rw:") && reply.contains(":OK;")) to reply.trim('\u0000')
    }
}
