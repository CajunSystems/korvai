package korvai

import java.io.ByteArrayOutputStream
import korvai.rt.Host.HttpAnswer
import korvai.rt.HttpHeaders
import kotlinx.collections.immutable.PersistentMap
import kotlinx.collections.immutable.persistentMapOf

/** What the addresses and bodies of requests say, and what of a response can be sent. */
internal object HttpForms {
    /** The parts of the path of [url], without empty ones. Each is decoded by itself, so a slash that is written as %2F stays in its part. */
    fun path(url: String): List<String> {
        val scheme = url.indexOf("://")
        val from = if (scheme < 0 || scheme > url.indexOfFirst { it in "/?#" }) 0 else url.indexOfAny(charArrayOf('/', '?', '#'), scheme + 3).let { if (it < 0) url.length else it }
        return url.substring(from).substringBefore('#').substringBefore('?').split('/').filter { it.isNotEmpty() }.map { decode(it, false) }
    }

    fun query(url: String) = url.substringBefore('#').substringAfter('?', "")

    /** Of fields that come several times the first one counts, as with headers. */
    fun fields(text: String): PersistentMap<Any?, Any?> = persistentMapOf<Any?, Any?>().builder().also { all ->
        for (f in text.split('&')) if (f.isNotEmpty()) {
            val name = decode(f.substringBefore('='), true)
            if (name !in all) all[name] = decode(f.substringAfter('=', ""), true)
        }
    }.build()

    /** What is no text that was encoded stays as it is: people type a % too. */
    private fun decode(s: String, isForm: Boolean): String {
        val spaced = if (isForm) s.replace('+', ' ') else s
        if ('%' !in s) return spaced
        val bytes = ByteArrayOutputStream(s.length)
        var i = 0
        while (i < spaced.length) {
            val code = if (spaced[i] == '%' && i + 2 < spaced.length) spaced.substring(i + 1, i + 3).takeIf { h -> h.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' } }?.toInt(16) else null
            if (code != null) {
                bytes.write(code)
                i += 3
            } else {
                val n = Character.charCount(spaced.codePointAt(i))
                bytes.writeBytes(spaced.substring(i, i + n).toByteArray())
                i += n
            }
        }
        return BytesV(bytes.toByteArray()).text() ?: spaced
    }

    fun answer(response: DataV): HttpAnswer {
        val status = response[0] as Long
        if (status !in 200..599) throw Panic("the status of a response is from 200 to 599, but this is $status", null)
        val headers = (response[1] as List<*>).flatMap { h -> (h as TupleV).items.map { it as String } }
        // Otherwise a text from outside in a header could begin another response.
        for (i in headers.indices step 2) if (!HttpHeaders.isToken(headers[i]) || !HttpHeaders.isValue(headers[i + 1]))
            throw Panic("this header cannot be sent: ${brief(headers[i], true)}: ${brief(headers[i + 1], true)}", null)
        return HttpAnswer(status.toInt(), headers, (response[2] as BytesV).buffer())
    }
}
