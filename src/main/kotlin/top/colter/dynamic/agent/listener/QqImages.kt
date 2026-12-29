package top.colter.dynamic.agent.listener

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import top.colter.dynamic.agent.ds.ApiCallException
import top.colter.dynamic.agent.util.AgentDiagnostics
import top.colter.dynamic.core.data.IncomingMessageSegment
import java.io.IOException
import java.net.URI
import java.net.URISyntaxException
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.util.Base64

private const val MAX_BYTES = 4 * 1024 * 1024
private val imageChatSlots = Semaphore(3)
private val imageClient by lazy {
    HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5))
        .followRedirects(HttpClient.Redirect.NEVER).build()
}

private fun imageError(message: String): Nothing = throw ApiCallException("qq_image", message = message)

private fun imageUri(url: String?): URI {
    if (url.isNullOrBlank()) imageError("图片缺少下载地址，请重新发送。")
    val uri = try {
        URI(if (url.startsWith("//")) "https:$url" else url)
    } catch (_: URISyntaxException) {
        imageError("图片地址格式无效，请重新发送。")
    }
    if (!uri.scheme.equals("https", true) || !uri.host.equals("multimedia.nt.qq.com.cn", true) ||
        uri.rawUserInfo != null || uri.port !in listOf(-1, 443) || uri.rawFragment != null
    ) imageError("图片地址不在可信 QQ 图床范围内，请直接发送 QQ 图片。")
    return uri
}

internal suspend fun downloadQqImage(uri: URI): ByteArray = withContext(Dispatchers.IO) {
    val request = HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(10)).build()
    val response = runInterruptible { imageClient.send(request, HttpResponse.BodyHandlers.ofInputStream()) }
    response.body().use { stream ->
        if (response.statusCode() != 200) imageError("图片下载失败，地址可能已失效，请重新发送。")
        if (response.headers().firstValueAsLong("Content-Length").orElse(0) > MAX_BYTES) {
            imageError("每张图片不能超过 4 MiB，请压缩后重发。")
        }
        // On JDK 17 interrupting the reader alone does not unblock a stalled HTTP body.
        val bytes = suspendCancellableCoroutine<ByteArray> { continuation ->
            continuation.invokeOnCancellation { stream.close() }
            continuation.resumeWith(runCatching { stream.readNBytes(MAX_BYTES + 1) })
        }
        if (bytes.size > MAX_BYTES) imageError("每张图片不能超过 4 MiB，请压缩后重发。")
        bytes
    }
}

private fun imageDataUrl(bytes: ByteArray): String {
    val header = String(bytes, 0, minOf(bytes.size, 12), Charsets.ISO_8859_1)
    val type = when {
        header.startsWith("\u00ff\u00d8\u00ff") -> "jpeg"
        header.startsWith("\u0089PNG\r\n\u001a\n") -> "png"
        header.startsWith("GIF87a") || header.startsWith("GIF89a") -> "gif"
        header.startsWith("RIFF") && header.startsWith("WEBP", 8) -> "webp"
        else -> imageError("图片格式无效，仅支持 JPEG、PNG、GIF 和 WebP。")
    }
    return "data:image/$type;base64," + Base64.getEncoder().encodeToString(bytes)
}

internal suspend fun <T> withQqImages(
    images: List<IncomingMessageSegment.Image>,
    download: suspend (URI) -> ByteArray,
    chat: suspend (List<String>) -> T,
): T {
    if (images.isEmpty()) return chat(emptyList())
    if (images.size > 3) imageError("一次最多发送 3 张图片。")
    val urls = images.map { imageUri(it.url) }
    // Keep the slot until the last model call releases the Base64 payload.
    if (!imageChatSlots.tryAcquire()) imageError("当前识图任务较多，请稍后重发。")
    try {
        val data = AgentDiagnostics.stage("qq_images", mapOf("image_count" to images.size)) {
            withTimeoutOrNull(15_000L) {
                try {
                    urls.map { imageDataUrl(download(it)) }
                } catch (_: IOException) {
                    currentCoroutineContext().ensureActive()
                    imageError("图片下载失败，请稍后重新发送。")
                }
            } ?: imageError("图片下载超时，请稍后重发。")
        }
        return chat(data)
    } finally {
        imageChatSlots.release()
    }
}
