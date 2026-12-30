package korvai

import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException

/**
 * [size] bytes of [array], from [from] on. Nobody changes the array after this has it, so a part of it can be a value without being copied:
 * to go through a file piece by piece would take quadratic time otherwise.
 */
class BytesV private constructor(private val array: ByteArray, private val from: Int, val size: Int) {
    /** Takes [array] as it is, which must not change any more. */
    constructor(array: ByteArray) : this(array, 0, array.size)

    /** From 0 to 255. */
    operator fun get(i: Int): Int = array[from + i].toInt() and 0xff

    /** From [start] up to [end], which are in range. */
    fun part(start: Int, end: Int) = if (start == 0 && end == size) this else BytesV(array, from + start, end - start)

    fun copy(): ByteArray = array.copyOfRange(from, from + size)

    /** Cannot be written to. */
    fun buffer(): ByteBuffer = ByteBuffer.wrap(array, from, size).asReadOnlyBuffer()

    /** The text that these are in UTF-8, or null if they are none. */
    fun text(): String? = try {
        Charsets.UTF_8.newDecoder().decode(buffer()).toString()
    } catch (_: CharacterCodingException) {
        null
    }

    fun concat(o: BytesV, pos: Pos): BytesV {
        if (o.size == 0) return this
        if (size == 0) return o
        if (size > Int.MAX_VALUE - MAX_HEADER - o.size) throw Panic("Bytes can be no longer than 2 GB", pos)
        val all = ByteArray(size + o.size)
        array.copyInto(all, 0, from, from + size)
        o.array.copyInto(all, size, o.from, o.from + o.size)
        return BytesV(all)
    }

    override fun equals(other: Any?) =
        other is BytesV && java.util.Arrays.equals(array, from, from + size, other.array, other.from, other.from + other.size)

    override fun hashCode(): Int {
        var h = 1
        for (i in from until from + size) h = 31 * h + array[i]
        return h
    }

    /** The first ones in hexadecimal, as in `Bytes(68 69)`. */
    override fun toString(): String {
        val shown = (0 until minOf(size, MAX_SHOWN)).joinToString(" ") { "%02x".format(this[it]) }
        return if (size > MAX_SHOWN) "Bytes($shown ... $size in all)" else "Bytes($shown)"
    }

    companion object {
        private const val MAX_SHOWN = 16

        /** An array of the JVM can be a little shorter than the largest Int. */
        private const val MAX_HEADER = 8

        fun of(items: List<Any?>, pos: Pos) = BytesV(ByteArray(items.size) { i ->
            val n = items[i] as Long
            if (n !in 0..255) throw Panic("a byte is from 0 to 255, but item $i is $n", pos)
            n.toByte()
        })
    }
}
