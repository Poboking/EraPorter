package com.eratw.port.platform.storage

import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest

/**
 * 产物「代」核对：盘上的 `erbc.v1`（program.erbc / program.meta / program.stmt.idx）是不是
 * **这一版 APK 随包的那一代**，不是就用随包的整对重装。
 *
 * ## 为什么需要这一层（2026-12-15 真机判例：「未定义的变量 スキルID群」）
 *
 * [GameAssetInstaller] 对压缩条目（本仓出包默认 `-PeratwErbcCompress`，实测
 * `program.erbc` 100.9 MB → 16.9 MB、`program.meta` 10.7 MB → 1.07 MB）拿不到字节数，
 * 判「要不要重拷」只能靠 `update/data-version.txt` 的**版本号大小**：
 * 「同版非零即跳过」（见其类头「首启档」段与 `compressedPairStale`）。
 *
 * 这条判据的前提是「版本号唯一标识一代产物」。**这个前提在并发出包时不成立**：
 * 同一款游戏的两份 APK 可以带着**同一个 versionCode**、却装着不同一代的 `program.meta`
 * （本仓 2026-12-14～15 就出现过：另一路 session 与本站都以 `1.0.8+9` 出过 eratk）。
 * 玩家从 A 包升到 B 包时版本号没变 ⇒ 解包器判定「同版、已在位」⇒ **盘上留着 A 包的旧侧车**，
 * 而 `program.erbc` 在两代之间可能逐字节相同（折叠面修复只动侧车：eratk 的九条技能私有
 * `#DIM` 只让 meta 变大，erbc 不变）⇒ 屏上不会立刻坏，直到某条脚本用到缺失的私有变量：
 * `脚本错误中止本回合：未定义的变量 スキルID群（RANDOM_CHARA_SKILL_SETTING 行 759）`。
 *
 * 这一层的判据不看版本号，只看**内容**：随包 meta 的 SHA-256 与盘上 meta 的 SHA-256 不同
 * ⇒ 盘上不是这一代 ⇒ 把产物对整对从随包重装（整对，不做半边，理由同解包器的配对事务）。
 * 「盘上数据版本高于随包」（OTA 数据包 / 差量包带来的更新一代产物）**不进本判据**：
 * 那种盘是刻意更新的，随包不得把它打回旧版 —— 判据由调用方（[needsCheck]）先挡一道。
 *
 * ## 成本
 *
 * 一次核对 = 盘上 meta 读一遍（10.7 MB，真机 ~40 ms）+ 随包 meta 解压一遍（~100 ms）。
 * 结果按「versionCode + 盘上 meta 的字节数与 mtime + 随包 meta sha」缓存在
 * `update/artifact-provenance.txt`，稳态启动**零读盘**（只 stat 两次 + 读一行）。
 * 重装只在判为异代时发生，一次 ~112 MB 解压落盘。
 */
object ArtifactProvenance {

    /** 产物目录（与 `LoadPipeline.ARTIFACT_DIR` / 解包器同值；此处不依赖 app 模块）。 */
    const val ARTIFACT_DIR = "erbc.v1"

    private const val META_FILE = "program.meta"
    private const val PROGRAM_FILE = "program.erbc"
    private const val STMT_IDX_FILE = "program.stmt.idx"
    private const val MANIFEST_FILE = "manifest.txt"

    /** 产物目录下的全部条目，按「先大后小」重装：中途掉电时排在前面的已经是新代。 */
    private val ARTIFACT_FILES = listOf(PROGRAM_FILE, META_FILE, STMT_IDX_FILE, MANIFEST_FILE)

    private const val CACHE_FILE = "artifact-provenance.txt"
    private const val BYTES_PER_MIB = 1024L * 1024L
    private const val BUFFER_BYTES = 1 shl 20

    /** 一份产物的「代」读数：侧车头部声明 + 盘上实测字节数/摘要。 */
    class Generation(
        /** 侧车第 3 行声明的 `program-sha256`（小写十六进制；缺声明时为 null）。 */
        val declaredProgramSha256: String?,
        /** 整个 `program.meta` 的 SHA-256（小写十六进制）。异代判据只用这一条。 */
        val metaSha256: String,
        val metaBytes: Long,
    ) {
        /** 屏上/日志用的短读数。 */
        val shortTag: String get() = metaSha256.take(8)
    }

    /** 一代产物判定的结果。 */
    class Verdict(
        val bundled: Generation?,
        val onDisk: Generation?,
        /** 盘上产物与随包**不是同一代**（两者都读到且 meta 摘要不同）。 */
        val foreign: Boolean,
        /** 判定来自缓存（没有真的读 meta）。 */
        val fromCache: Boolean = false,
    ) {
        fun describe(): String = buildString {
            append("随包=").append(bundled?.shortTag ?: "无")
            append(" 盘上=").append(onDisk?.shortTag ?: "无")
            if (fromCache) append("（缓存）")
        }
    }

    /** 重装结果。 */
    class RepairResult(
        val repaired: Boolean,
        /** 重装后复核的读数（repaired = true 时非空）。 */
        val verdict: Verdict? = null,
        val problem: String? = null,
        val copiedFiles: Int = 0,
        val copiedBytes: Long = 0,
    ) {
        fun describe(): String = when {
            repaired -> "产物对已按随包重装（${copiedFiles} 个文件 ${copiedBytes / BYTES_PER_MIB} MiB）"
            else -> "产物对重装失败：${problem ?: "原因不明"}"
        }
    }

    /**
     * 是否该做这一轮核对。**false = 盘上刻意比随包新**（OTA 数据包 / 差量包已应用），
     * 随包不得插手（与解包器「让位档」同一方向）。
     */
    fun needsCheck(diskDataVersion: Long, bundledVersionCode: Long): Boolean =
        diskDataVersion < 0L || bundledVersionCode < 0L || diskDataVersion <= bundledVersionCode

    /**
     * 核对一轮（缓存命中则不读 meta）。
     *
     * @param bundleStamp **随包这一侧**的身份戳（真机传 APK 的安装时间 `lastUpdateTime`）：
     *   缓存只对「同一个 APK + 同一份盘上 meta」有效。它不能省 —— 本层防的正是
     *   「两次安装的 versionCode 相同」，所以缓存键里必须有 versionCode 之外的东西，
     *   否则换了 APK 也命中旧缓存，等于没核。
     */
    fun check(
        tree: GameAssetTree,
        gameRoot: File,
        bundledVersionCode: Long,
        bundleStamp: Long = 0L,
    ): Verdict {
        val metaFile = File(File(gameRoot, ARTIFACT_DIR), META_FILE)
        if (!metaFile.isFile) return Verdict(bundled = null, onDisk = null, foreign = false)
        val cached = readCache(gameRoot)
        if (cached != null &&
            cached.versionCode == bundledVersionCode &&
            cached.bundleStamp == bundleStamp &&
            cached.diskBytes == metaFile.length() &&
            cached.diskMtime == metaFile.lastModified()
        ) {
            val disk = Generation(cached.diskDeclaredProgramSha, cached.diskMetaSha, cached.diskBytes)
            val bundled = Generation(cached.bundledDeclaredProgramSha, cached.bundledMetaSha, -1L)
            return Verdict(bundled, disk, cached.foreign, fromCache = true)
        }
        val bundled = generationOfAsset(tree)
        val onDisk = generationOfFile(metaFile)
        if (bundled == null || onDisk == null) {
            return Verdict(bundled, onDisk, foreign = false)
        }
        val foreign = bundled.metaSha256 != onDisk.metaSha256
        runCatching {
            writeCache(
                gameRoot,
                Cache(
                    versionCode = bundledVersionCode,
                    bundleStamp = bundleStamp,
                    diskBytes = metaFile.length(),
                    diskMtime = metaFile.lastModified(),
                    diskMetaSha = onDisk.metaSha256,
                    diskDeclaredProgramSha = onDisk.declaredProgramSha256,
                    bundledMetaSha = bundled.metaSha256,
                    bundledDeclaredProgramSha = bundled.declaredProgramSha256,
                    foreign = foreign,
                ),
            )
        }
        return Verdict(bundled, onDisk, foreign)
    }

    /** 随包侧的一代读数（解压 meta 一遍）。 */
    fun generationOfAsset(tree: GameAssetTree): Generation? = tree.openFile("$ARTIFACT_DIR/$META_FILE")?.use { input ->
        val digest = MessageDigest.getInstance("SHA-256")
        val head = ByteArray(4096)
        var headLen = 0
        val buffer = ByteArray(BUFFER_BYTES)
        var total = 0L
        while (true) {
            val n = input.read(buffer)
            if (n <= 0) break
            if (headLen < head.size) {
                val copy = minOf(n, head.size - headLen)
                System.arraycopy(buffer, 0, head, headLen, copy)
                headLen += copy
            }
            digest.update(buffer, 0, n)
            total += n
        }
        Generation(declaredProgramSha256(head, headLen), digest.digest().toHex(), total)
    }

    /** 盘上侧的一代读数（读 meta 一遍）。 */
    fun generationOfFile(metaFile: File): Generation? {
        if (!metaFile.isFile) return null
        return runCatching {
            val digest = MessageDigest.getInstance("SHA-256")
            val head = ByteArray(4096)
            var headLen = 0
            val buffer = ByteArray(BUFFER_BYTES)
            var total = 0L
            metaFile.inputStream().use { input ->
                while (true) {
                    val n = input.read(buffer)
                    if (n <= 0) break
                    if (headLen < head.size) {
                        val copy = minOf(n, head.size - headLen)
                        System.arraycopy(buffer, 0, head, headLen, copy)
                        headLen += copy
                    }
                    digest.update(buffer, 0, n)
                    total += n
                }
            }
            Generation(declaredProgramSha256(head, headLen), digest.digest().toHex(), total)
        }.getOrNull()
    }

    /**
     * 把 `erbc.v1` 的四个条目**整对**从随包重装到 [gameRoot]。
     *
     * 事务口径与解包器一致：先写 `*.repair`，全部写完并核对 `program.erbc` 的 SHA-256 与
     * 随包侧车声明的 `program-sha256` 相符之后，才逐个 rename 就位；任何一步失败删掉中间
     * 文件、盘上保持原样（宁可维持旧代，也不留「新 program + 旧侧车」的半套）。
     */
    fun repair(
        tree: GameAssetTree,
        gameRoot: File,
        onProgress: (label: String, done: Int, total: Int) -> Unit = { _, _, _ -> },
    ): RepairResult {
        val dir = File(gameRoot, ARTIFACT_DIR)
        if (!dir.isDirectory && !dir.mkdirs()) {
            return RepairResult(repaired = false, problem = "产物目录建不出来：${dir.absolutePath}")
        }
        val staging = ARTIFACT_FILES.mapNotNull { name -> tree.openFile("$ARTIFACT_DIR/$name")?.let { name to it } }
        // 随包里缺件 ⇒ 不动盘（与解包器「整对让位、缺一条也不拿旧版去补」同口径）。
        if (staging.size != ARTIFACT_FILES.size) {
            staging.forEach { (_, input) -> runCatching { input.close() } }
            return RepairResult(repaired = false, problem = "随包产物缺件（${staging.size}/${ARTIFACT_FILES.size}）")
        }
        val temps = ArrayList<File>()
        var copiedBytes = 0L
        var programSha: String? = null
        try {
            staging.forEachIndexed { index, (name, input) ->
                onProgress(name, index, staging.size)
                val tmp = File(dir, "$name.repair")
                temps.add(tmp)
                val digest = MessageDigest.getInstance("SHA-256")
                tmp.outputStream().use { output ->
                    val buffer = ByteArray(BUFFER_BYTES)
                    input.use { src ->
                        while (true) {
                            val n = src.read(buffer)
                            if (n <= 0) break
                            output.write(buffer, 0, n)
                            digest.update(buffer, 0, n)
                            copiedBytes += n
                        }
                    }
                }
                // 盘上残留的旧字节一律截断（outputStream 已截断），长度以随包为准。
                if (name == PROGRAM_FILE) programSha = digest.digest().toHex()
            }
            val declared = generationOfFile(File(dir, "$META_FILE.repair"))?.declaredProgramSha256
            if (declared != null && programSha != null && declared != programSha) {
                throw IOException("随包产物不成对：侧车声明 $declared，实读 $programSha")
            }
            temps.forEachIndexed { index, tmp ->
                val target = File(dir, ARTIFACT_FILES[index])
                Files.move(
                    tmp.toPath(),
                    target.toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE,
                )
                onProgress(ARTIFACT_FILES[index], index + 1, staging.size)
            }
        } catch (t: Throwable) {
            temps.forEach { runCatching { it.delete() } }
            return RepairResult(
                repaired = false,
                problem = t.message ?: t.javaClass.simpleName,
                copiedBytes = copiedBytes,
            )
        }
        // 重装后作废缓存里那一行：下一轮按新盘重算（此处只删，不预写，避免自我确认）。
        runCatching { File(File(gameRoot, "update"), CACHE_FILE).delete() }
        val recheck = generationOfFile(File(dir, META_FILE))
        return RepairResult(
            repaired = true,
            verdict = Verdict(bundled = null, onDisk = recheck, foreign = false),
            copiedFiles = ARTIFACT_FILES.size,
            copiedBytes = copiedBytes,
        )
    }

    /** 侧车头部：`program-sha256 "…"` 的声明值（解析失败按 null，调用方不据此拦）。 */
    fun declaredProgramSha256(head: ByteArray, length: Int = head.size): String? {
        val text = String(head, 0, length.coerceAtMost(head.size), Charsets.UTF_8)
        for (line in text.lineSequence()) {
            val trimmed = line.trim()
            if (!trimmed.startsWith("program-sha256")) continue
            val quoted = trimmed.substringAfter('"', "").substringBefore('"', "")
            return quoted.lowercase().ifBlank { null }
        }
        return null
    }

    // ------------------------------------------------------------------ 缓存

    private class Cache(
        val versionCode: Long,
        val bundleStamp: Long,
        val diskBytes: Long,
        val diskMtime: Long,
        val diskMetaSha: String,
        val diskDeclaredProgramSha: String?,
        val bundledMetaSha: String,
        val bundledDeclaredProgramSha: String?,
        val foreign: Boolean,
    )

    private fun cacheFile(gameRoot: File) = File(File(gameRoot, "update"), CACHE_FILE)

    private fun readCache(gameRoot: File): Cache? = runCatching {
        val file = cacheFile(gameRoot)
        if (!file.isFile) return null
        val parts = file.readText(Charsets.UTF_8).trim().split(' ')
        if (parts.size < 9) return null
        Cache(
            versionCode = parts[0].toLong(),
            bundleStamp = parts[1].toLong(),
            diskBytes = parts[2].toLong(),
            diskMtime = parts[3].toLong(),
            diskMetaSha = parts[4],
            diskDeclaredProgramSha = parts[5].takeIf { it != "-" },
            bundledMetaSha = parts[6],
            bundledDeclaredProgramSha = parts[7].takeIf { it != "-" },
            foreign = parts[8] == "1",
        )
    }.getOrNull()

    private fun writeCache(gameRoot: File, cache: Cache) {
        val file = cacheFile(gameRoot)
        file.parentFile?.mkdirs()
        val line = listOf(
            cache.versionCode,
            cache.bundleStamp,
            cache.diskBytes,
            cache.diskMtime,
            cache.diskMetaSha,
            cache.diskDeclaredProgramSha ?: "-",
            cache.bundledMetaSha,
            cache.bundledDeclaredProgramSha ?: "-",
            if (cache.foreign) "1" else "0",
        ).joinToString(" ")
        val tmp = File(file.parentFile, "$CACHE_FILE.tmp")
        tmp.writeText("$line\n", Charsets.UTF_8)
        Files.move(
            tmp.toPath(),
            file.toPath(),
            StandardCopyOption.REPLACE_EXISTING,
            StandardCopyOption.ATOMIC_MOVE,
        )
    }

    private fun ByteArray.toHex(): String {
        val digits = "0123456789abcdef"
        val out = StringBuilder(size * 2)
        for (b in this) {
            val v = b.toInt() and 0xFF
            out.append(digits[v ushr 4]).append(digits[v and 0x0F])
        }
        return out.toString()
    }
}