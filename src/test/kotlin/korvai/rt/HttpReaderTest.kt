package korvai.rt

import java.nio.ByteBuffer
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class HttpReaderTest {
    /** All that [bytes] say when they come in pieces that end at [cuts], up to the first thing that is refused. */
    private fun read(bytes: ByteArray, cuts: List<Int>): List<String> {
        val reader = HttpReader(2000, 500, "here:1")
        val all = ArrayList<String>()
        var from = 0
        try {
            for (to in cuts + bytes.size) {
                val piece = ByteBuffer.wrap(bytes, from, to - from)
                from = to
                while (true) {
                    val r = reader.next(piece) ?: break
                    all += "${r.method} ${r.url} ${r.headers} ${r.body.decodeToString()} ${r.keeps}"
                }
                assertTrue(!piece.hasRemaining())
            }
        } catch (e: HttpReader.Bad) {
            all += "${e.status} ${e.message}"
        }
        return all
    }

    private fun Random.request(): String {
        val body = String(CharArray(nextInt(60)) { "abc\r\n0 :"[nextInt(8)] })
        val extra = (0 until nextInt(3)).joinToString("") { "H$it: ${"v ,".repeat(nextInt(4))}\r\n" }
        val head = "${listOf("GET", "POST", "X-Y").random(this)} /${"a%20/?&=".take(nextInt(9))} HTTP/1.1\r\n${extra}Host: h${nextInt(9)}\r\n"
        return when (nextInt(3)) {
            0 -> "$head\r\n"
            1 -> "${head}Content-Length: ${body.length}\r\n\r\n$body"
            else -> "${head}transfer-encoding: Chunked\r\n\r\n" + body.chunked(1 + nextInt(20)).joinToString("") { "${it.length.toString(16)}\r\n$it\r\n" } + "0\r\n\r\n"
        }
    }

    @Test
    fun `it does not matter in which pieces requests come`() = repeat(3000) { seed ->
        val random = Random(seed)
        val n = 1 + random.nextInt(4)
        var text = List(n) { random.request() }.joinToString("")
        val isWhole = random.nextBoolean()
        // Half of them have a mistake somewhere, which has to be the same one however it comes.
        if (!isWhole) repeat(1 + random.nextInt(3)) { val i = random.nextInt(text.length); text = text.replaceRange(i, i + 1, listOf("", "\r", "\n", " ", ":", "0", "\u0000", "é").random(random)) }
        val bytes = text.toByteArray()
        val whole = read(bytes, emptyList())
        if (isWhole) assertEquals(n, whole.size, "seed $seed: $whole")
        repeat(3) { assertEquals(whole, read(bytes, List(random.nextInt(12)) { random.nextInt(bytes.size + 1) }.sorted()), "seed $seed") }
        assertEquals(whole, read(bytes, bytes.indices.toList()), "seed $seed")
    }
}
