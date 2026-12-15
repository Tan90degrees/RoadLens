package io.github.tan90degrees.roadlens

import java.io.*
import java.net.HttpURLConnection
import java.net.URL
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest

internal object TrafficRules {
    const val SHA = "a730d7ef1db25a32ca10841e5ef9cf748ba6d4559af8d58f016d1ef4988fd5a5"
    const val SIZE = 10546908L
    const val SOURCE = "https://github.com/LIU42/TrafficRules/releases/download/v2.0.0/detection-fp32.onnx"
    fun model(dir: File) = File(dir, "traffic-v2.onnx")
}

internal object Supercombo {
    const val SHA="d7f95f6bfa1c76567e186c806e75fc0ab900e3bd99f9514bdece99364ffaf8a8"
    const val SIZE=47501059L
    const val SOURCE="https://media.githubusercontent.com/media/commaai/openpilot/v0.9.4/selfdrive/modeld/models/supercombo.onnx"
    const val NAME="supercombo-094"
    fun model(dir:File)=File(dir,"$NAME.onnx")
}

internal class TransferError(message: String) : IOException(message)
internal class InterruptedTransfer : IOException()

internal interface ModelSource {
    fun open(offset: Long): ModelResponse
    fun interrupt() {}
}

internal class ModelResponse(
    val code: Int,
    val range: String?,
    val length: Long,
    val input: InputStream,
    private val release: () -> Unit = {}
) : Closeable {
    override fun close() {
        try { input.close() } finally { release() }
    }
}

internal class GithubSource(private val address:String=TrafficRules.SOURCE) : ModelSource {
    @Volatile private var connection: HttpURLConnection? = null
    @Volatile private var stopped = false

    override fun interrupt() {
        stopped = true
        connection?.disconnect()
    }

    private fun allowed(url: URL): Boolean =
        url.protocol == "https" && url.userInfo == null && url.port in listOf(-1,443) &&
            url.host in setOf("media.githubusercontent.com", "github.com", "release-assets.githubusercontent.com", "objects.githubusercontent.com")

    override fun open(offset: Long): ModelResponse {
        var url = URL(address)
        repeat(5) {
            if (!allowed(url)) throw TransferError("下载地址异常，已停止连接")
            val c = url.openConnection() as HttpURLConnection
            connection = c
            try {
                if (stopped) throw InterruptedTransfer()
                c.instanceFollowRedirects = false
                c.useCaches = false
                c.connectTimeout = 12000
                c.readTimeout = 15000
                c.setRequestProperty("Accept-Encoding", "identity")
                c.setRequestProperty("User-Agent", "RoadLens-Android/0.6")
                if (offset > 0) c.setRequestProperty("Range", "bytes=$offset-")
                when (val status = c.responseCode) {
                    301,302,303,307,308 -> {
                        val location = c.getHeaderField("Location") ?: throw TransferError("缺少下载地址")
                        url = URL(url, location)
                        c.disconnect()
                    }
                    200,206 -> return ModelResponse(status, c.getHeaderField("Content-Range"),
                        c.contentLengthLong, c.inputStream) { c.disconnect() }
                    416 -> {
                        c.disconnect()
                        return ModelResponse(status, null, 0, ByteArrayInputStream(byteArrayOf()))
                    }
                    else -> throw TransferError("下载服务返回 HTTP $status，可重试或从本地导入")
                }
            } catch (e: Exception) {
                c.disconnect()
                throw e
            }
        }
        throw TransferError("下载重定向次数过多")
    }
}

/** The .part length is the durable checkpoint. Only a verified file can replace the installed model. */
internal class ModelFiles(
    dir: File,
    val size: Long = TrafficRules.SIZE,
    private val sha: String = TrafficRules.SHA,
    name:String="traffic-v2"
) {
    val installed = File(dir,"$name.onnx")
    val partial = File(dir, "$name.part")
    val importing = File(dir, "$name.import")

    fun remove(file: File) {
        if (file.exists() && !file.delete()) throw TransferError("文件删除失败，请稍后重试")
    }

    private fun copy(
        input: InputStream, dest: File, offset: Long,
        stopped: () -> Boolean, progress: (Long) -> Unit
    ) {
        if (stopped()) throw InterruptedTransfer()
        var count = offset
        FileOutputStream(dest, offset > 0).use { output ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                if (stopped()) throw InterruptedTransfer()
                val n = input.read(buffer)
                if (n < 0) break
                if (count + n > size) throw TransferError("模型文件超出预期大小")
                output.write(buffer, 0, n)
                count += n
                progress(count)
            }
            if (count != size) throw EOFException()
            output.fd.sync()
        }
    }

    private fun publish(file: File) {
        val hash = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buf = ByteArray(65536)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                hash.update(buf, 0, n)
            }
        }
        if (file.length() != size || hash.digest().joinToString("") { "%02x".format(it) } != sha) {
            remove(file)
            throw TransferError("SHA-256 校验失败，已丢弃异常文件")
        }
        Files.move(file.toPath(), installed.toPath(), StandardCopyOption.ATOMIC_MOVE,
            StandardCopyOption.REPLACE_EXISTING)
    }

    fun download(
        source: ModelSource, stopped: () -> Boolean, progress: (Long) -> Unit,
        verifying: () -> Unit
    ) {
        if (partial.length() > size) remove(partial)
        var offset = partial.length()
        if (offset < size) {
            var response = source.open(offset)
            if (response.code == 416 && offset > 0) {
                response.close()
                offset = 0
                response = source.open(0)
            }
            response.use { r ->
                when (r.code) {
                    200 -> offset = 0 // Full response from a host that ignored Range.
                    206 -> if (r.range != "bytes $offset-${size-1}/$size")
                        throw TransferError("服务器返回的续传位置不匹配")
                    else -> throw TransferError("下载服务返回 HTTP ${r.code}")
                }
                if (r.length >= 0 && r.length != size-offset)
                    throw TransferError("文件长度异常，请检查模型版本")
                copy(r.input, partial, offset, stopped, progress)
            }
        }
        if (stopped()) throw InterruptedTransfer()
        verifying()
        publish(partial)
    }

    fun install(input: InputStream) {
        try {
            copy(input, importing, 0, { false }, {})
            publish(importing)
            remove(partial)
        } finally { remove(importing) }
    }
}
