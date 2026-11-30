package com.eratw.port.android.market

import java.io.BufferedReader
import java.io.ByteArrayOutputStream
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.charset.Charset
import java.util.zip.DeflaterOutputStream

/*
 * app 测试源集专用的两个跨模块夹具：TinyHttpServer 与 FakeZipBuilder。
 *
 * 真源在 :mod-host 的测试源集（MarketFetcherTest.kt / MarketZipTest.kt），但 Gradle 的模块
 * 测试源集彼此不共享，app 侧测试（MarketInstallerTest 的全链用例）看不到它们；本波按「测试
 * 夹具宁可成对同步、不往主源集塞测试专用代码」的口径在此复制一份。
 *
 * 成对同步纪律：改任一侧必须同步另一侧，行为判据（裸 deflate nowrap / 声明尺寸真实 / CRC 0 /
 * 每连接一响应）与真源逐字一致；两边分叉会表现为一侧过、另一侧红。后续若引入
 * java-test-fixtures 插件可通过 testFixtures(project(":mod-host")) 收掉这份副本。
 */

/** CP932 测试夹具：windows-31j 缺席时退 Shift_JIS（与主实现同一对候选）。 */
private object CharsetCp932 {
    val CHARSET: Charset = runCatching { Charset.forName("windows-31j") }
        .getOrElse { Charset.forName("Shift_JIS") }
}

/** 条目可调项（declaredSize = -1 表示用 payload 实际长度；method = 8 裸 deflate）。 */
internal class EntryTweak(
    val method: Int = 8,
    val declaredSize: Long = -1L,
    val flags: Int = 0,
    val rawName: ByteArray? = null,
    val externalAttrs: Long = 0L,
)

/**
 * 测试专用 zip 现打器（只活在测试源集）：中央目录/本地头按 zip 规范手拼，
 * 声明尺寸、标志、压缩法、名节字节、unix 属性都可注入——专测「容器撒谎」的闸面。
 * CRC 一律写 0：解压层不核 CRC（内容正确性由安装层的逐文件 sha256 复核兜住）。
 */
internal object FakeZipBuilder {

    /** 一条待打进容器的条目规格。 */
    internal class Spec(
        val rawName: ByteArray,
        val method: Int,
        val flags: Int,
        val data: ByteArray,
        val declaredSize: Long,
        val externalAttrs: Long,
    )

    internal fun entry(name: String, payload: ByteArray, tweak: EntryTweak = EntryTweak()): Spec {
        val declared = if (tweak.declaredSize < 0) payload.size.toLong() else tweak.declaredSize
        val data = if (tweak.method == 8) deflate(payload) else payload
        return Spec(
            tweak.rawName ?: name.toByteArray(Charsets.UTF_8),
            tweak.method,
            tweak.flags,
            data,
            declared,
            tweak.externalAttrs,
        )
    }

    /** zip64 哨兵：EOCD 条目数写 0xffff（主实现按 ZIP64 拒）。 */
    internal fun build(entries: List<Spec>, zip64Sentinel: Boolean = false): ByteArray {
        val out = ByteArrayOutputStream()
        val central = ByteArrayOutputStream()
        var offset = 0L
        for (spec in entries) {
            writeCentral(central, spec, offset)
            offset += writeLocal(out, spec)
        }
        val centralBytes = central.toByteArray()
        out.write(centralBytes)
        val eocd = ByteArrayOutputStream()
        le32(eocd, EOCD_SIG)
        le16(eocd, 0)
        le16(eocd, 0)
        le16(eocd, if (zip64Sentinel) 0xffff else entries.size)
        le16(eocd, if (zip64Sentinel) 0xffff else entries.size)
        le32(eocd, centralBytes.size.toLong())
        le32(eocd, offset)
        le16(eocd, 0)
        out.write(eocd.toByteArray())
        return out.toByteArray()
    }

    /** 落一个本地头 + 数据，返回本条目总长。 */
    private fun writeLocal(out: ByteArrayOutputStream, spec: Spec): Long {
        val start = out.size()
        le32(out, LOCAL_SIG)
        le16(out, 20)
        le16(out, spec.flags)
        le16(out, spec.method)
        le16(out, 0)
        le16(out, 0)
        le32(out, 0)
        le32(out, spec.data.size.toLong())
        le32(out, spec.declaredSize)
        le16(out, spec.rawName.size)
        le16(out, 0)
        out.write(spec.rawName)
        out.write(spec.data)
        return (out.size() - start).toLong()
    }

    private fun writeCentral(out: ByteArrayOutputStream, spec: Spec, localOffset: Long) {
        le32(out, CENTRAL_SIG)
        le16(out, 20)
        le16(out, 20)
        le16(out, spec.flags)
        le16(out, spec.method)
        le16(out, 0)
        le16(out, 0)
        le32(out, 0)
        le32(out, spec.data.size.toLong())
        le32(out, spec.declaredSize)
        le16(out, spec.rawName.size)
        le16(out, 0)
        le16(out, 0)
        le16(out, 0)
        le16(out, 0)
        le32(out, spec.externalAttrs)
        le32(out, localOffset)
        out.write(spec.rawName)
    }

    private fun deflate(raw: ByteArray): ByteArray {
        // nowrap = true：zip 条目里存的是裸 deflate 流（无 zlib 头），与解压侧 Inflater(true) 对齐
        val deflater = java.util.zip.Deflater(java.util.zip.Deflater.DEFAULT_COMPRESSION, true)
        val bos = ByteArrayOutputStream()
        DeflaterOutputStream(bos, deflater).use { it.write(raw) }
        return bos.toByteArray()
    }

    private fun le16(out: ByteArrayOutputStream, value: Int) {
        out.write(value and 0xFF)
        out.write((value shr 8) and 0xFF)
    }

    private fun le32(out: ByteArrayOutputStream, value: Long) {
        out.write((value and 0xFF).toInt())
        out.write(((value shr 8) and 0xFF).toInt())
        out.write(((value shr 16) and 0xFF).toInt())
        out.write(((value shr 24) and 0xFF).toInt())
    }

    private const val EOCD_SIG = 0x06054b50L
    private const val LOCAL_SIG = 0x04034b50L
    private const val CENTRAL_SIG = 0x02014b50L
}

/**
 * 测试专用 HTTP 假栈（裸 ServerSocket，只回 HTTP/1.1 最小子集）。
 * 每连接一响应 + `Connection: close`：无 Content-Length 的响应体以连接关闭为界
 * （HttpURLConnection 原生支持，等价 chunked 的「长度未知」形态）。
 * 只活在测试源集；请求只处理 GET（本波取数层只发 GET）。
 */
internal class TinyHttpServer(private val router: (String) -> Response) {

    /** 一条响应：状态码 + 附加头 + 体。 */
    class Response(val status: Int, val headers: Map<String, String> = emptyMap(), val body: ByteArray = ByteArray(0)) {
        /** true = 不带 Content-Length（体以连接关闭为界）。 */
        val chunked: Boolean = headers.containsKey(CHUNKED_MARK)
    }

    private var serverSocket: ServerSocket? = null
    private var worker: Thread? = null

    @Volatile
    private var running = true

    val port: Int
        get() = serverSocket?.localPort ?: error("server not started")

    fun start() {
        val socket = ServerSocket(0, 64, InetAddress.getByName("127.0.0.1"))
        serverSocket = socket
        worker = Thread { serve(socket) }.apply {
            isDaemon = true
            name = "tiny-http-${socket.localPort}"
            start()
        }
    }

    fun stop() {
        running = false
        runCatching { serverSocket?.close() }
        worker = null
    }

    private fun serve(socket: ServerSocket) {
        while (running) {
            val client = acceptQuietly(socket) ?: return
            handle(client)
        }
    }

    /** 最近一次被吞掉的连接级异常（取证位：单连接失败不杀服务器，测试断言自己会看见）。 */
    @Volatile
    private var lastFailure: Throwable? = null

    /** accept 失败（stop() 关闸属正常退出）记进取证位并收工。 */
    private fun acceptQuietly(socket: ServerSocket): Socket? = try {
        socket.accept()
    } catch (e: Exception) {
        lastFailure = e
        null
    }

    private fun handle(client: Socket) {
        val failure = runCatching { respondOn(client) }.exceptionOrNull()
        if (failure != null) lastFailure = failure
    }

    /** 单连接：读请求 → 路由 → 写响应（一响应即断，`Connection: close`）。 */
    private fun respondOn(client: Socket) {
        client.use { sock ->
            val reader = BufferedReader(InputStreamReader(sock.getInputStream(), Charsets.ISO_8859_1))
            val requestLine = reader.readLine() ?: return
            skipHeaders(reader)
            val path = requestLine.split(" ").getOrNull(1) ?: return
            val response = router(path)
            val out = sock.getOutputStream()
            out.write(headOf(response).toByteArray(Charsets.ISO_8859_1))
            if (response.body.isNotEmpty()) out.write(response.body)
            out.flush()
        }
    }

    /** 读完请求头（到空行/流尾为止）。 */
    private fun skipHeaders(reader: BufferedReader) {
        var line = reader.readLine()
        while (!line.isNullOrEmpty()) line = reader.readLine()
    }

    /** 响应头串（无 Content-Length 的形态以连接关闭为界）。 */
    private fun headOf(response: Response): String = buildString {
        append("HTTP/1.1 ${response.status} ${reasonOf(response.status)}\r\n")
        response.headers.forEach { (name, value) -> append("$name: $value\r\n") }
        if (!response.chunked && response.body.isNotEmpty()) {
            append("Content-Length: ${response.body.size}\r\n")
        }
        append("Connection: close\r\n\r\n")
    }

    private fun reasonOf(status: Int): String = when (status) {
        200 -> "OK"
        302 -> "Found"
        404 -> "Not Found"
        else -> "Status"
    }

    companion object {
        /** 响应头里「长度未知」的标记键（不会真发出去）。 */
        private const val CHUNKED_MARK = "x-tiny-chunked"

        fun body(status: Int, body: ByteArray, chunked: Boolean = false): Response =
            Response(status, if (chunked) mapOf(CHUNKED_MARK to "1") else emptyMap(), body)

        fun redirect(location: String): Response = Response(302, mapOf("Location" to location))
    }
}
