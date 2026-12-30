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
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import kotlinx.collections.immutable.toPersistentList

/** What the prelude's effect `Http` does without a handler, with the client of the JDK. */
class Web(private val library: Library) {
    /** One for all, which keeps connections open. Its threads do not keep the program from ending. */
    private val client: HttpClient by lazy {
        HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).followRedirects(HttpClient.Redirect.NORMAL).build()
    }

    /** Gives an `HttpResult` for an `HttpRequest`. It may block, and stops if its thread is interrupted. */
    fun send(request: DataV): Any {
        val made = try {
            make(request)
        } catch (e: IllegalArgumentException) {
            return failed("BadRequest", e.message ?: e.toString())
        }
        val sent = try {
            client.sendAsync(made, BodyHandlers.limiting(BodyHandlers.ofByteArray(), MAX_BODY))
        } catch (e: IllegalArgumentException) {
            return failed(e)
        }
        return try {
            // The limit that a request of the JDK can have ends where the body begins.
            library.data("HttpOk", response(sent.get((request[4] as DurationV).nanos, TimeUnit.NANOSECONDS)))
        } catch (_: TimeoutException) {
            library.data("HttpFailed", library.data("TookTooLong"))
        } catch (e: ExecutionException) {
            failed(e.cause ?: e)
        } finally {
            // Closes the connection if there is something to come yet.
            sent.cancel(true)
        }
    }

    private fun failed(e: Throwable): DataV {
        val all = generateSequence(e) { it.cause }.take(10).toList()
        return when {
            all.any { it is ConnectException || it is HttpConnectTimeoutException } -> library.data("HttpFailed", library.data("NoConnection"))
            all.any { it is javax.net.ssl.SSLException } -> failed("OtherHttpProblem", all.last().let { it.message ?: it.toString() })
            all.any { it.message == TOO_LONG } -> failed("OtherHttpProblem", "the body is longer than 100 MB")
            // What the program asked for is checked by now, so this is from the server.
            all.any { it is RuntimeException && it !is UncheckedIOException || it.message == NO_ADDRESS } -> failed("OtherHttpProblem", "$NONSENSE: ${all.last().message}")
            all.any { it is IOException } -> failed("Interrupted", all.firstNotNullOfOrNull { it.message } ?: e.toString())
            else -> throw e
        }
    }

    private fun failed(problem: String, message: String) = library.data("HttpFailed", library.data(problem, message))

    private fun make(request: DataV): HttpRequest {
        val uri = URI.create(request[1] as String)
        require(uri.port <= 65535) { "there is no port ${uri.port}" }
        val body = request[3] as BytesV
        val b = HttpRequest.newBuilder(uri)
        val method = request[0] as String
        // With `method`, those would say that they have a body of length 0, which some servers refuse.
        if (body.size > 0) b.method(method, HttpRequest.BodyPublishers.ofByteArray(body.copy())) else when (method) {
            "GET" -> b.GET()
            "HEAD" -> b.HEAD()
            "DELETE" -> b.DELETE()
            else -> b.method(method, HttpRequest.BodyPublishers.noBody())
        }
        // Without encryption there would be an offer to go on with HTTP/2 in each request, which some servers cannot make sense of.
        if (uri.scheme.equals("http", ignoreCase = true)) b.version(HttpClient.Version.HTTP_1_1)
        for (h in request[2] as List<*>) (h as TupleV).items.let { (name, value) -> b.header(name as String, value as String) }
        return b.build()
    }

    private fun response(r: HttpResponse<ByteArray>): DataV {
        // Those that begin with a colon are how HTTP/2 has the status.
        val headers = r.headers().map().entries.filter { !it.key.startsWith(":") }.flatMap { (name, all) -> all.map { TupleV(arrayOf<Any?>(name, it)) } }
        return library.data("HttpResponse", r.statusCode().toLong(), headers.toPersistentList(), BytesV(r.body()), "")
    }

    private companion object {
        const val MAX_BODY = 100_000_000L
        const val TOO_LONG = "body exceeds capacity: $MAX_BODY"
        const val NO_ADDRESS = "Invalid redirection"
        const val NONSENSE = "the server's answer makes no sense"
    }
}
