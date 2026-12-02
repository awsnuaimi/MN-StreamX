package mnstudio.apps.mnstreamx.data.caption.direct

import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayInputStream
import java.net.InetAddress

class DirectLabTransferTest {
    private fun input(text: String) = ByteArrayInputStream(text.toByteArray(Charsets.US_ASCII))

    @Test fun parsesUploadWithoutConsumingBody() {
        val stream = input("POST /token/upload HTTP/1.1\r\nHost: local\r\nContent-Length: 3\r\n\r\nabc")
        val request = DirectLabTransfer.readRequest(stream)
        assertEquals("POST", request.method)
        assertEquals("/token/upload", request.path)
        assertEquals(3L, request.length ?: -1L)
        assertEquals('a'.code, stream.read())
    }

    @Test fun rejectsAmbiguousOrUnboundedRequests() {
        for (header in listOf("Content-Length: 3\r\nContent-Length: 4", "Transfer-Encoding: chunked",
            "Content-Length: 9999999999", "Content-Length: -1", "Expect: 100-continue")) {
            assertTrue(runCatching { DirectLabTransfer.readRequest(input("POST /x HTTP/1.1\r\n$header\r\n\r\n")) }.isFailure)
        }
        assertTrue(runCatching { DirectLabTransfer.readRequest(input("GET /x HTTP/1.1\r\nX: ${"a".repeat(17000)}\r\n\r\n")) }.isFailure)
    }

    @Test fun bodyDoesNotConsumeNextRequestAndFinishesRemainingBytes() {
        val source = input("abcNEXT")
        val body = DirectLabTransfer.Body(source, 3)
        assertEquals('a'.code, body.read())
        body.close()
        body.finish()
        assertEquals(0L, body.remaining)
        assertEquals(-1, body.read())
        assertEquals('N'.code, source.read())
    }

    @Test fun rejectsTruncatedUpload() {
        val body = DirectLabTransfer.Body(input("ab"), 3)
        assertTrue(runCatching { body.finish() }.isFailure)
    }

    @Test fun acceptsOnlyPrivateIpv4() {
        assertTrue(DirectLabTransfer.privateIpv4(InetAddress.getByName("192.168.1.5")))
        assertFalse(DirectLabTransfer.privateIpv4(InetAddress.getByName("127.0.0.1")))
        assertFalse(DirectLabTransfer.privateIpv4(InetAddress.getByName("8.8.8.8")))
        assertFalse(DirectLabTransfer.privateIpv4(InetAddress.getByName("::1")))
    }
}