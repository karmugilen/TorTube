package kar.tortube.mesh

import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets

/** Minimal BEP-3 Bencode encoder/decoder for BitTorrent DHT KRPC packets. */
sealed class BVal {
    data class Bytes(val value: ByteArray) : BVal() {
        fun asString(): String = String(value, StandardCharsets.UTF_8)
        override fun equals(other: Any?): Boolean = other is Bytes && value.contentEquals(other.value)
        override fun hashCode(): Int = value.contentHashCode()
    }

    data class IntVal(val value: Long) : BVal()
    data class ListVal(val items: List<BVal>) : BVal()
    data class DictVal(val entries: Map<String, BVal>) : BVal() {
        operator fun get(key: String): BVal? = entries[key]
        fun bytes(key: String): ByteArray? = (entries[key] as? Bytes)?.value
        fun str(key: String): String? = (entries[key] as? Bytes)?.asString()
        fun int(key: String): Long? = (entries[key] as? IntVal)?.value
        fun dict(key: String): DictVal? = entries[key] as? DictVal
        fun list(key: String): List<BVal>? = (entries[key] as? ListVal)?.items
    }
}

object Bencode {
    fun encode(v: BVal): ByteArray {
        val out = ByteArrayOutputStream(128)
        write(v, out)
        return out.toByteArray()
    }

    fun dict(vararg pairs: Pair<String, BVal>): BVal.DictVal =
        BVal.DictVal(linkedMapOf(*pairs))

    fun str(s: String): BVal.Bytes = BVal.Bytes(s.toByteArray(StandardCharsets.UTF_8))
    fun bytes(b: ByteArray): BVal.Bytes = BVal.Bytes(b)
    fun int(v: Long): BVal.IntVal = BVal.IntVal(v)
    fun list(items: List<BVal>): BVal.ListVal = BVal.ListVal(items)

    private fun write(v: BVal, out: ByteArrayOutputStream) {
        when (v) {
            is BVal.Bytes -> {
                out.write(v.value.size.toString().toByteArray(StandardCharsets.US_ASCII))
                out.write(':'.code)
                out.write(v.value)
            }
            is BVal.IntVal -> {
                out.write('i'.code)
                out.write(v.value.toString().toByteArray(StandardCharsets.US_ASCII))
                out.write('e'.code)
            }
            is BVal.ListVal -> {
                out.write('l'.code)
                for (item in v.items) write(item, out)
                out.write('e'.code)
            }
            is BVal.DictVal -> {
                out.write('d'.code)
                for (k in v.entries.keys.sorted()) {
                    write(str(k), out)
                    write(v.entries.getValue(k), out)
                }
                out.write('e'.code)
            }
        }
    }

    fun decode(data: ByteArray, length: Int = data.size): BVal? {
        val pos = IntArray(1)
        return runCatching { parse(data, length, pos) }.getOrNull()
    }

    private fun parse(data: ByteArray, len: Int, pos: IntArray): BVal {
        if (pos[0] >= len) error("EOF")
        return when (val ch = data[pos[0]].toInt().toChar()) {
            'i' -> {
                pos[0]++
                val end = indexOf(data, len, pos[0], 'e'.code.toByte())
                if (end < 0) error("Unterminated int")
                val num = String(data, pos[0], end - pos[0], StandardCharsets.US_ASCII).toLong()
                pos[0] = end + 1
                BVal.IntVal(num)
            }
            'l' -> {
                pos[0]++
                val list = ArrayList<BVal>()
                while (pos[0] < len && data[pos[0]].toInt().toChar() != 'e') {
                    list.add(parse(data, len, pos))
                }
                if (pos[0] >= len) error("Unterminated list")
                pos[0]++
                BVal.ListVal(list)
            }
            'd' -> {
                pos[0]++
                val map = LinkedHashMap<String, BVal>()
                while (pos[0] < len && data[pos[0]].toInt().toChar() != 'e') {
                    val key = (parse(data, len, pos) as? BVal.Bytes)?.asString() ?: error("Non-bytes dict key")
                    val value = parse(data, len, pos)
                    map[key] = value
                }
                if (pos[0] >= len) error("Unterminated dict")
                pos[0]++
                BVal.DictVal(map)
            }
            in '0'..'9' -> {
                val colon = indexOf(data, len, pos[0], ':'.code.toByte())
                if (colon < 0) error("Missing colon")
                val size = String(data, pos[0], colon - pos[0], StandardCharsets.US_ASCII).toInt()
                val start = colon + 1
                if (size < 0 || start + size > len) error("Byte length overflow")
                val slice = data.copyOfRange(start, start + size)
                pos[0] = start + size
                BVal.Bytes(slice)
            }
            else -> error("Unexpected token: $ch")
        }
    }

    private fun indexOf(data: ByteArray, len: Int, from: Int, target: Byte): Int {
        for (i in from until len) {
            if (data[i] == target) return i
        }
        return -1
    }
}
