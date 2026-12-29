package top.colter.dynamic.agent.listener

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.*
import top.colter.dynamic.agent.ds.ApiCallException
import top.colter.dynamic.agent.util.AgentTrace
import top.colter.dynamic.core.data.IncomingMessageSegment
import java.net.InetSocketAddress
import java.net.URI
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.*

class QqImagesTest {
    private val image = IncomingMessageSegment.Image(url = "https://multimedia.nt.qq.com.cn/a?sig=secret")

    @Test fun `file signatures determine MIME and diagnostics omit signed URLs and data`() = runBlocking {
        val log = mutableListOf<String>()
        withContext(AgentTrace("images", sink = log::add)) {
            for ((header, mime) in listOf(
                "\u00ff\u00d8\u00ff" to "jpeg", "\u0089PNG\r\n\u001a\n" to "png",
                "GIF87a" to "gif", "GIF89a" to "gif", "RIFF1234WEBP" to "webp",
            )) {
                withQqImages(listOf(image), { header.toByteArray(Charsets.ISO_8859_1) }) {
                    assertTrue(it.single().startsWith("data:image/$mime;base64,"))
                }
            }
        }
        assertTrue(log.any { "image_count=1" in it })
        assertTrue(log.none { "secret" in it || "qq.com.cn" in it || "base64" in it })
    }

    @Test fun `busy image chats bound retained payloads without blocking text and release on cancellation`() = runBlocking {
        val download: suspend (URI) -> ByteArray = { "GIF89a".toByteArray() }
        val active = List(3) {
            launch(start = CoroutineStart.UNDISPATCHED) {
                withQqImages(listOf(image), download) { awaitCancellation() }
            }
        }
        try {
            val error = assertFailsWith<ApiCallException> {
                withQqImages(listOf(image), { fail("Unexpected download") }) { fail("Unexpected model call") }
            }
            assertContains(error.message.orEmpty(), "稍后")
            withQqImages(emptyList(), download) { assertTrue(it.isEmpty()) }
        } finally {
            active.forEach { it.cancelAndJoin() }
        }
        withQqImages(listOf(image), download) { assertEquals(1, it.size) }
    }

    @Test fun `cancellation releases a stalled image body after headers`() = runBlocking {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val started = CompletableDeferred<Unit>()
        val finish = CountDownLatch(1)
        server.createContext("/") { exchange ->
            exchange.sendResponseHeaders(200, 0)
            exchange.responseBody.use {
                it.write(1)
                it.flush()
                started.complete(Unit)
                finish.await(6, TimeUnit.SECONDS)
            }
        }
        server.start()
        try {
            val job = launch {
                withQqImages(listOf(image), { downloadQqImage(URI("http://127.0.0.1:${server.address.port}/")) }) {
                    fail("Cancelled image was submitted to the model")
                }
            }
            withTimeout(5000) { started.await() }
            delay(150)
            withTimeout(2000) { job.cancelAndJoin() }
            assertTrue(job.isCancelled)
        } finally {
            finish.countDown()
            server.stop(0)
        }
    }
}
