package mnstudio.apps.mnstreamx.data.caption.direct

import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.SocketTimeoutException
import java.security.SecureRandom

/** One-shot, explicitly started LAN receiver. No filesystem browsing or remote commands. */
internal object DirectLabTransfer {
    const val WINDOW_MS = 600_000L
    private const val MAX_HEADER = 16_384
    private const val MAX_REQUESTS = 32
    private const val MAX_WIRE_BYTES = DirectLabPolicy.MAX_ARCHIVE_BYTES + 2 * DirectLabPolicy.MIB

    fun privateIpv4(address: InetAddress): Boolean = address.address.size == 4 && address.isSiteLocalAddress

    data class Request(val method: String, val path: String, val length: Long?)

    fun readRequest(input: InputStream): Request {
        val bytes = ByteArrayOutputStream()
        var tail = 0
        while (bytes.size() < MAX_HEADER) {
            val next = input.read()
            if (next < 0) throw EOFException("Incomplete HTTP header")
            bytes.write(next)
            tail = (tail shl 8) or next
            if (tail == 0x0d0a0d0a) break
        }
        require(tail == 0x0d0a0d0a) { "HTTP header too large" }
        val lines = bytes.toString("US-ASCII").split("\r\n")
        val first = lines.first().split(' ')
        require(first.size == 3 && first[2] in listOf("HTTP/1.0", "HTTP/1.1")) { "Invalid HTTP request" }
        val headers = linkedMapOf<String, String>()
        for (line in lines.drop(1).takeWhile { it.isNotEmpty() }) {
            val colon = line.indexOf(':')
            require(colon > 0) { "Invalid HTTP header" }
            val key = line.substring(0, colon).lowercase(java.util.Locale.ROOT)
            val value = line.substring(colon + 1).trim()
            if (key in setOf("content-length", "transfer-encoding", "expect")) {
                require(headers.put(key, value) == null) { "Duplicate HTTP header" }
            }
        }
        require("transfer-encoding" !in headers && "expect" !in headers) { "Unsupported HTTP framing" }
        val length = headers["content-length"]?.let { value ->
            require(value.matches(Regex("[0-9]{1,10}"))) { "Invalid upload size" }
            value.toLong().also { require(it in 1..MAX_WIRE_BYTES) { "Upload too large" } }
        }
        return Request(first[0], first[1], length)
    }

    /** The ZIP parser may stop before the central directory. Finish the HTTP body before commit. */
    class Body(private val source: InputStream, length: Long) : InputStream() {
        var remaining = length
            private set
        init { require(length in 1..MAX_WIRE_BYTES) }
        override fun read(): Int {
            if (remaining == 0L) return -1
            val value = source.read()
            if (value < 0) throw EOFException("Upload incomplete")
            remaining--
            return value
        }
        override fun read(buffer: ByteArray, offset: Int, count: Int): Int {
            if (count == 0) return 0
            if (remaining == 0L) return -1
            val n = source.read(buffer, offset, minOf(count.toLong(), remaining).toInt())
            if (n < 0) throw EOFException("Upload incomplete")
            remaining -= n.toLong()
            return n
        }
        override fun close() { /* Socket belongs to the receiver. */ }
        fun finish() {
            val buffer = ByteArray(65536)
            while (read(buffer) != -1) { /* consume remaining ZIP directory */ }
        }
    }

    private fun respond(output: OutputStream, status: String, content: String, html: Boolean = false) {
        val payload = content.toByteArray(Charsets.UTF_8)
        val type = if (html) "text/html" else "text/plain"
        output.write(("HTTP/1.1 $status\r\nContent-Type: $type; charset=utf-8\r\n" +
            "Content-Length: ${payload.size}\r\nConnection: close\r\nCache-Control: no-store\r\n" +
            "X-Content-Type-Options: nosniff\r\nReferrer-Policy: no-referrer\r\n" +
            "Content-Security-Policy: default-src 'none'; script-src 'unsafe-inline'; style-src 'unsafe-inline'; connect-src 'self'\r\n\r\n").toByteArray(Charsets.US_ASCII))
        output.write(payload)
        output.flush()
    }

    private fun page(): String = """<!doctype html><html lang="de"><meta charset="utf-8">
        <meta name="viewport" content="width=device-width,initial-scale=1">
        <title>MN StreamX – Modell senden</title>
        <style>body{font:18px system-ui;margin:24px;max-width:640px}button,input{font:inherit;margin:12px 0}progress{width:100%}</style>
        <h1>MN StreamX – Modell senden</h1><p>Die Originaldatei MN-StreamX-Direct-PL-AR-Model.zip auswählen.</p>
        <input id="file" type="file" accept=".zip,application/zip"><br><button id="send">An TV senden</button>
        <progress id="progress" max="100" value="0"></progress><p id="status" role="status"></p>
        <script>
        const f=document.getElementById('file'), b=document.getElementById('send'), p=document.getElementById('progress'), s=document.getElementById('status');
        b.onclick=()=>{const file=f.files[0];if(!file){s.textContent='Bitte ZIP auswählen.';return;}
          b.disabled=true;f.disabled=true;const x=new XMLHttpRequest();x.open('POST',location.pathname+'/upload');
          x.upload.onprogress=e=>{if(e.lengthComputable){p.value=100*e.loaded/e.total;s.textContent='Senden: '+Math.round(p.value)+' %';}};
          x.upload.onload=()=>s.textContent='TV prüft das Modell …';
          x.onload=()=>{s.textContent=x.responseText;if(x.status!==200){b.disabled=false;f.disabled=false;}};
          x.onerror=()=>{s.textContent='Verbindung beendet. Status am TV prüfen.';b.disabled=false;f.disabled=false;};
          x.setRequestHeader('Content-Type','application/octet-stream');x.send(file);};
        </script></html>""".trimIndent()

    fun receive(address: InetAddress, ready: (String) -> Unit, install: (Body) -> Unit) {
        require(privateIpv4(address)) { "Keine private IPv4-Adresse" }
        val token = ByteArray(16).also { SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it.toInt() and 255) }
        val route = "/$token"
        val deadline = System.nanoTime() + WINDOW_MS * 1_000_000L
        ServerSocket().use { server ->
            server.bind(InetSocketAddress(address, 0), 2)
            server.soTimeout = 1000
            ready("http://${address.hostAddress}:${server.localPort}$route")
            var requests = 0
            while (System.nanoTime() < deadline && !Thread.currentThread().isInterrupted && requests < MAX_REQUESTS) {
                val socket = try { server.accept() } catch (_: SocketTimeoutException) { continue }
                socket.use clientUse@ { client ->
                    requests++
                    if (!privateIpv4(client.inetAddress)) return@clientUse
                    client.soTimeout = 20_000
                    val input = BufferedInputStream(client.getInputStream(), 65536)
                    val output = client.getOutputStream()
                    val request = try { readRequest(input) } catch (_: Exception) {
                        runCatching { respond(output, "400 Bad Request", "Ungültige Anfrage.") }
                        return@clientUse
                    }
                    when {
                        request.method == "GET" && request.path == route && request.length == null ->
                            runCatching { respond(output, "200 OK", page(), true) }
                        request.method == "POST" && request.path == "$route/upload" && request.length != null -> {
                            val body = Body(input, request.length)
                            try { install(body) } catch (e: Exception) {
                                runCatching { respond(output, "400 Bad Request", "Import fehlgeschlagen. Details am TV.") }
                                throw e
                            }
                            runCatching { respond(output, "200 OK", "Modell verifiziert und importiert. Test am TV starten.") }
                            return
                        }
                        else -> runCatching { respond(output, "404 Not Found", "Nicht gefunden.") }
                    }
                }
            }
        }
        error("Empfang beendet. Bitte erneut starten.")
    }
}