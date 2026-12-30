package com.kilombino.kilowallet

import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.net.ServerSocket
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The node's answers as the page is told them (Kilowallet 1.8.6): no answer is said as such, never guessed. */
class RpcStatusTest {
    private fun node(reply: String, code: Int = 200): HttpServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        createContext("/") { ex -> ex.requestBody.readBytes(); val b = reply.toByteArray(); ex.sendResponseHeaders(code, b.size.toLong()); ex.responseBody.use { it.write(b) } }
        start()
    }

    private fun closedPort(): Int = ServerSocket(0).use { it.localPort }

    @Test fun aNodeThatDoesNotAnswerIsSaidSoAndAnAnswerClearsIt() {
        val port = closedPort()
        val down = Rpc("http://127.0.0.1:$port/", "u", "p", null)
        assertEquals(0L, down.answeredAt)
        assertFailsWith<java.io.IOException> { down.height() }
        assertNotNull(down.unreachable)
        assertEquals(0L, down.answeredAt)
        assertTrue(down.statusJson().has("unreachable"))

        val srv = node("""{"result":961700,"error":null,"id":"kilowallet"}""")
        try {
            val up = Rpc("http://127.0.0.1:${srv.address.port}/", "u", "p", null)
            assertEquals(961700, up.height())
            assertNull(up.unreachable)
            assertTrue(up.answeredAt > 0)
        } finally { srv.stop(0) }
    }

    @Test fun anRpcErrorIsStillAnAnswer() {
        val srv = node("""{"result":null,"error":{"code":-28,"message":"Loading block index…"},"id":"kilowallet"}""", 500)
        try {
            val r = Rpc("http://127.0.0.1:${srv.address.port}/", "u", "p", null)
            val e = assertFailsWith<Rpc.RpcError> { r.height() }
            assertEquals(-28, e.code)
            assertNull(r.unreachable)
            assertTrue(r.answeredAt > 0)
        } finally { srv.stop(0) }
    }
}
