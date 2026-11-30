package com.eratw.port.android

import com.eratw.port.modapi.ModApi
import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

private const val BIND_PACKAGE_ID: String = "eratw.dextrust"
private const val BIND_ENGINE_API_VERSION: Int = ModApi.VERSION
private val BIND_FIRST_BYTES: ByteArray = "first-dex-payload".toByteArray(Charsets.UTF_8)
private val BIND_SECOND_BYTES: ByteArray = "second-dex-payload-v2".toByteArray(Charsets.UTF_8)

/**
 * ADR-013 D6 信任单源的回归面：.trusted 不再是「存在即授权」的空标记，而是**产物摘要绑定**
 * （每行 sha256=<64 位小写 hex>）。三条判据：
 *
 * 1. 旧版空标记 / 无 sha256= 行 ⇒ fail-closed，装载回到 NeedsTrust（不是静默放行）；
 * 2. 重导同名不同字节 ⇒ 旧绑定失效、装载回到 NeedsTrust，再 trust 一次才放行；
 * 3. 符号链接伪造的标记 ⇒ 路径闸直接判不可信（与 ModTrustStore 共用同一条路径判据）。
 *
 * 真机边界：DexClassLoader 真构造 JVM 测不了，这里只驱动闸序（假工厂返回系统类加载器）。
 */
class ModDexTrustBindingRegressionTest {

    @Test
    fun `重导同名不同字节的产物后旧信任失效 再信任才放行`() {
        val rt2 = tempDir()
        val store = ModCodeStore(rt2)
        val old = store.install(BIND_PACKAGE_ID, BIND_FIRST_BYTES)
        assertTrue("首装后必须能写摘要绑定标记", ModTrustStore.trust(rt2, BIND_PACKAGE_ID))
        assertTrue(
            "标记必须绑定首装产物摘要",
            ModDexGate.isTrustedForArtifact(rt2, BIND_PACKAGE_ID, old.sha256Hex),
        )
        assertTrue(
            "首次信任后应装载成功",
            loaderOf(rt2).load(BIND_PACKAGE_ID, metaOf(), BIND_ENGINE_API_VERSION) is LoadOutcome.Loaded,
        )

        // 重导：旧产物按台账清掉（生产 = prune），同包同目录落成新的内容寻址文件。
        assertTrue("旧产物必须可删", old.file.delete())
        val fresh = store.install(BIND_PACKAGE_ID, BIND_SECOND_BYTES)
        assertFalse("旧摘要绑定不得对新产物放行", ModDexGate.isTrustedForArtifact(rt2, BIND_PACKAGE_ID, fresh.sha256Hex))
        val stale = loaderOf(rt2).load(BIND_PACKAGE_ID, metaOf(), BIND_ENGINE_API_VERSION)
        assertTrue("产物换字节而标记还是旧的 ⇒ 必须回到 NeedsTrust，实际：$stale", stale is LoadOutcome.NeedsTrust)

        assertTrue("重新信任必须成功（覆盖重写原子标记）", ModTrustStore.trust(rt2, BIND_PACKAGE_ID))
        assertTrue(
            "标记内容必须换成新产物摘要",
            ModDexGate.isTrustedForArtifact(rt2, BIND_PACKAGE_ID, fresh.sha256Hex),
        )
        assertTrue(
            "再信任后应放行",
            loaderOf(rt2).load(BIND_PACKAGE_ID, metaOf(), BIND_ENGINE_API_VERSION) is LoadOutcome.Loaded,
        )
    }

    @Test
    fun `旧版空标记不再授权 无摘要绑定行一律回炉信任`() {
        val rt2 = tempDir()
        val artifact = ModCodeStore(rt2).install(BIND_PACKAGE_ID, BIND_FIRST_BYTES)
        File(rt2, ModDexGate.trustMarkerName(BIND_PACKAGE_ID)).writeText("")

        assertTrue("路径闸仍认它是标记（形态自检）", ModDexGate.isTrusted(rt2, BIND_PACKAGE_ID))
        assertFalse("没有 sha256= 绑定行 ⇒ 不得授权", ModDexGate.hasBoundDigest(rt2, BIND_PACKAGE_ID))
        assertFalse(
            "无绑定行必须 fail-closed",
            ModDexGate.isTrustedForArtifact(rt2, BIND_PACKAGE_ID, artifact.sha256Hex),
        )
        val outcome = loaderOf(rt2).load(BIND_PACKAGE_ID, metaOf(), BIND_ENGINE_API_VERSION)
        assertTrue("装载必须回到 NeedsTrust，实际：$outcome", outcome is LoadOutcome.NeedsTrust)
    }

    @Test
    fun `符号链接伪造的信任标记一律判不可信`() {
        val rt2 = tempDir()
        ModCodeStore(rt2).install(BIND_PACKAGE_ID, BIND_FIRST_BYTES)
        val forgedTarget = File(tempDir(), "forged.trusted")
        forgedTarget.writeText(ModDexGate.DIGEST_LINE_PREFIX + "a".repeat(64) + "\n")
        val marker = File(rt2, ModDexGate.trustMarkerName(BIND_PACKAGE_ID))
        val linked = runCatching {
            Files.createSymbolicLink(marker.toPath(), forgedTarget.toPath())
        }.isSuccess
        assumeTrue("本机无符号链接权限，跳过（不算通过）", linked)

        assertFalse("符号链接伪造的标记必须判不可信", ModDexGate.isTrusted(rt2, BIND_PACKAGE_ID))
        assertFalse("不得解析出绑定摘要", ModDexGate.hasBoundDigest(rt2, BIND_PACKAGE_ID))
        assertFalse(
            "摘要闸也必须 fail-closed",
            ModDexGate.isTrustedForArtifact(rt2, BIND_PACKAGE_ID, "a".repeat(64)),
        )
        val outcome = loaderOf(rt2).load(BIND_PACKAGE_ID, metaOf(), BIND_ENGINE_API_VERSION)
        assertTrue("装载必须回到 NeedsTrust，实际：$outcome", outcome is LoadOutcome.NeedsTrust)
    }

    // ------------------------------------------------------------------
    // 夹具
    // ------------------------------------------------------------------

    private fun tempDir(): File = Files.createTempDirectory("mod-dex-trust-bind").toFile()

    private fun metaOf(): PackMeta = PackMeta(
        packageId = BIND_PACKAGE_ID,
        declaredVersion = "2.0",
        version = "2.0",
        ignored = null,
        evidence = PackMetaEvidence(compiledSurface = null),
    )

    private fun loaderOf(rt2: File): ModDexLoader = ModDexLoader(
        codeStore = ModCodeStore(rt2),
        gate = ModDexGate::verdict,
        factory = SystemClassLoaderFactory(),
        logSink = {},
        dexLoaderEnabled = true,
    )

    private class SystemClassLoaderFactory : DexLoaderFactory {
        override fun create(packageId: String, artifactFile: File): ClassLoader =
            ClassLoader.getSystemClassLoader()
    }
}
