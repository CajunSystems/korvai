package korvai

import java.io.IOException
import java.io.UncheckedIOException
import java.net.ConnectException
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpConnectTimeoutException
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.net.http.HttpResponse.BodyHandlers
import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import kotlinx.collections.immutable.toPersistentList

/** What the prelude's effect `Http` does without a handler, with the client of the JDK. */
open class Web(private val library: Library) {
    /** One for all, which keeps connections open. Its threads do not keep the program from ending. */
    private val client: HttpClient by lazy {
        HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build()
    }

    /** Sends [request] once. A test can have it fail. */
    internal open fun begin(request: HttpRequest): CompletableFuture<HttpResponse<ByteArray>> = client.sendAsync(request, BodyHandlers.limiting(BodyHandlers.ofByteArray(), MAX_BODY))

    /** Gives an `HttpResult` for an `HttpRequest`. It may block, and stops if its thread is interrupted. */
    fun send(request: DataV): Any {
        val limit = (request[4] as DurationV).nanos
        val start = System.nanoTime()
        var step = Step(
            request[0] as String,
            try { URI.create(request[1] as String) } catch (e: IllegalArgumentException) { return badRequest(e) },
            (request[2] as List<*>).map { h -> (h as TupleV).items.let { (name, value) -> name as String to value as String } },
            (request[3] as BytesV).copy(),
        )
        var made = try { make(step) } catch (e: IllegalArgumentException) { return badRequest(e) }
        // The client could follow redirects itself, but would not say whether a connection that failed was the first one.
        for (redirects in 0..MAX_REDIRECTS) {
            val answer = try {
                answer(made) { limit - (System.nanoTime() - start) }
            } catch (e: IllegalArgumentException) {
                return failed(e)
            } catch (_: TimeoutException) {
                return library.data("HttpFailed", library.data("TookTooLong"))
            } catch (e: ExecutionException) {
                val failed = failed(e.cause ?: e)
                // A server has the request already, so nobody may take it for one that was never sent.
                val lost = redirects > 0 && (failed[0] as DataV).ctor.name == "NoConnection"
                return if (lost) failed("Interrupted", "it was sent on to ${step.uri.host}, and there is no connection to that") else failed
            }
            try {
                step = (if (redirects < MAX_REDIRECTS) step.next(answer) else null) ?: return library.data("HttpOk", response(answer))
                made = make(step)
            } catch (e: IllegalArgumentException) {
                return failed("OtherHttpProblem", "$NONSENSE: ${e.message}")
            }
        }
        error("the last redirect is a response")
    }

    /**
     * Sends [request] and waits for all of the answer. A connection can be given to the next request before the one that had it knows that it is
     * over. If that one is cancelled right then, the client closes the connection, although it is this one's by now. Whether the server
     * has this request cannot be known, so only what changes nothing there is sent again.
     */
    private fun answer(request: HttpRequest, left: () -> Long): HttpResponse<ByteArray> {
        var again = if (request.method() == "GET" || request.method() == "HEAD") 3 else 0
        while (true) {
            val sent = begin(request)
            try {
                // The limit that a request of the JDK can have ends where the body begins.
                return sent.get(left(), TimeUnit.NANOSECONDS)
            } catch (e: ExecutionException) {
                // This one is not cancelled before it is over, so it was another one.
                if (again-- == 0 || generateSequence<Throwable>(e) { it.cause }.take(10).none { it.message == CANCELLED }) throw e
            } finally {
                // Closes the connection if there is something to come yet.
                sent.cancel(true)
            }
        }
    }

    /** What is sent to one server, which may send it on to another. */
    private class Step(val method: String, val uri: URI, val headers: List<Pair<String, String>>, val body: ByteArray) {
        /** What to send after [answer], or null if that is the end. */
        fun next(answer: HttpResponse<*>): Step? {
            val status = answer.statusCode()
            if (status !in REDIRECTS) return null
            val to = uri.resolve(URI.create(answer.headers().firstValue("Location").orElseThrow { IllegalArgumentException("a redirect to nowhere") }))
            if (!to.scheme.equals(uri.scheme, ignoreCase = true) && !to.scheme.equals("https", ignoreCase = true)) return null
            // Only 307 and 308 say that a POST stays one. The others are answers to it, to be read elsewhere.
            val reads = status == 303 && method != "HEAD" || status < 303 && method == "POST"
            val secret = if (server(to) == server(uri)) emptySet() else setOf("authorization", "cookie")
            val kept = headers.filter { (name, _) -> name.lowercase().let { it !in secret && !(reads && it.startsWith("content-")) } }
            return if (reads) Step("GET", to, kept, ByteArray(0)) else Step(method, to, kept, body)
        }

        private fun server(u: URI) = Triple(u.scheme.lowercase(), u.host?.lowercase(), if (u.port >= 0) u.port else if (u.scheme.equals("https", ignoreCase = true)) 443 else 80)
    }

    private fun badRequest(e: IllegalArgumentException) = failed("BadRequest", e.message ?: e.toString())

    private fun failed(e: Throwable): DataV {
        val all = generateSequence(e) { it.cause }.take(10).toList()
        return when {
            all.any { it is ConnectException || it is HttpConnectTimeoutException } -> library.data("HttpFailed", library.data("NoConnection"))
            all.any { it is javax.net.ssl.SSLException } -> failed("OtherHttpProblem", all.last().let { it.message ?: it.toString() })
            all.any { it.message == TOO_LONG } -> failed("OtherHttpProblem", "the body is longer than ${MAX_BODY / 1_000_000} MB")
            // What the program asked for is checked by now, so this is from the server.
            all.any { it is RuntimeException && it !is UncheckedIOException } -> failed("OtherHttpProblem", "$NONSENSE: ${all.last().message}")
            all.any { it is IOException } -> failed("Interrupted", all.firstNotNullOfOrNull { it.message } ?: e.toString())
            else -> throw e
        }
    }

    private fun failed(problem: String, message: String) = library.data("HttpFailed", library.data(problem, message))

    private fun make(step: Step): HttpRequest {
        val uri = step.uri
        require(uri.port <= 65535) { "there is no port ${uri.port}" }
        val b = HttpRequest.newBuilder(uri)
        val method = step.method
        // With `method`, those would say that they have a body of length 0, which some servers refuse.
        if (step.body.isNotEmpty()) b.method(method, HttpRequest.BodyPublishers.ofByteArray(step.body)) else when (method) {
            "GET" -> b.GET()
            "HEAD" -> b.HEAD()
            "DELETE" -> b.DELETE()
            else -> b.method(method, HttpRequest.BodyPublishers.noBody())
        }
        // Without encryption there would be an offer to go on with HTTP/2 in each request, which some servers cannot make sense of.
        if (uri.scheme.equals("http", ignoreCase = true)) b.version(HttpClient.Version.HTTP_1_1)
        for ((name, value) in step.headers) b.header(name, value)
        return b.build()
    }

    private fun response(r: HttpResponse<ByteArray>): DataV {
        // Those that begin with a colon are how HTTP/2 has the status.
        val headers = r.headers().map().entries.filter { !it.key.startsWith(":") }.flatMap { (name, all) -> all.map { TupleV(arrayOf<Any?>(name, it)) } }
        return library.data("HttpResponse", r.statusCode().toLong(), headers.toPersistentList(), BytesV(r.body()), "")
    }

    private companion object {
        /**
         * How long the body of a response can be: 100 MB, or a quarter of the memory if that is less. The client needs its size twice, and
         * where there is no room for that, a thread of the client dies and nobody hears of the response any more.
         */
        val MAX_BODY = minOf(100_000_000L, Runtime.getRuntime().maxMemory() / 4)
        private val TOO_LONG = "body exceeds capacity: $MAX_BODY"
        /** What the client says of a request that [java.util.concurrent.Future.cancel] ended. */
        const val CANCELLED = "Request cancelled"
        const val MAX_REDIRECTS = 5
        val REDIRECTS = setOf(301, 302, 303, 307, 308)
        const val NONSENSE = "the server's answer makes no sense"
    }
}
