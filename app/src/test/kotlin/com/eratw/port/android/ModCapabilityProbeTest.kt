package com.eratw.port.android

import com.eratw.port.core.fn.NativeMethodRegistry
import com.eratw.port.core.mod.ModDeclarationAdapter
import com.eratw.port.core.mod.ModRuntimeHost
import com.eratw.port.core.patch.ManifestCodec
import com.eratw.port.core.vars.VariableStore
import com.eratw.port.modapi.EntityId
import com.eratw.port.modapi.EraMod
import com.eratw.port.modapi.HeirSelectionBridge
import com.eratw.port.modapi.HeirSelectionCapable
import com.eratw.port.modapi.ModContext
import com.eratw.port.modapi.ModManifest
import com.eratw.port.modapi.OuterRoundDomainProvider
import com.eratw.port.modfamily.FamilyDeclarations
import com.eratw.port.modfamily.FamilyMod
import java.nio.file.Files
import java.nio.file.Path
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 宿主侧能力探测的兑现面（Wave 2D 任务 4/5）。
 *
 * [ModCapabilityProbe] 是壳层唯一的能力提问点：本波把 app 生产源集对业务 Mod 具体类的 7 行 import
 * 全部拔掉后，「谁是家督继任载体」「哪些包声明了外轮域」只剩这两条按能力探测的路。因此这里钉两件事：
 * 1. 继任载体探测只认 [HeirSelectionCapable]，按 packageId 字典序取首个，取到的桥必须是该实例那一件
 *    （不是另造的新对象），本局无载体时返回 null/空集（调用方据此清快照并让设置页整块不渲染）；
 * 2. 外轮域表由载体自声明拼出：按包名升序、去重保序；无载体声明时是空表（外轮完全旁路）。
 *
 * 会话面走生产构造缝 [ModRuntimeAssembly.attach]，manifest 用生产同源编码链落盘，不另写镜像逻辑。
 */
class ModCapabilityProbeTest {

    private val familyPkg = FamilyDeclarations.PACKAGE_ID

    private val logs: MutableList<String> = mutableListOf()

    private fun tempGameRoot(): Path {
        val root = Files.createTempDirectory("mod-probe")
        Files.createDirectories(root.resolve("mods").resolve("rt2"))
        return root
    }

    private fun writeManifest(root: Path, manifest: ModManifest) {
        val bytes = ManifestCodec.encode(ModDeclarationAdapter.toDescriptor(manifest))
        Files.write(root.resolve("mods").resolve("rt2").resolve(manifest.packageId + ".manifest"), bytes)
    }

    private fun attach(root: Path, providers: List<Pair<String, EraMod>>): ModRuntimeSession? =
        ModRuntimeAssembly.attach(
            gameRoot = root.toFile(),
            store = VariableStore(),
            nativeRegistry = NativeMethodRegistry(),
            onVmThread = { true },
            enabled = true,
            logSink = { line -> logs += line },
            modProviders = providers,
            newHost = { inputs ->
                ModRuntimeHost(
                    snapshot = inputs.snapshot,
                    entityKernel = inputs.entityKernel,
                    nativeMethods = inputs.nativeMethods,
                    logSink = inputs.logSink,
                    runtime = inputs.runtime,
                    shortIdOf = inputs.shortIdOf,
                    intVarView = inputs.intVarView,
                    strVarView = inputs.strVarView,
                    storage = inputs.storage,
                )
            },
        )

    private fun diagnostics(): String = logs.joinToString(" | ")

    @Test
    fun `外轮域表 无 providers 时为空`() {
        assertEquals(emptyList<String>(), ModCapabilityProbe.collectOuterRoundDomains(emptyList()))
    }

    @Test
    fun `外轮域表 未声明能力的载体被跳过 不发明域`() {
        val providers = listOf("mod.plain" to PlainMod())
        assertEquals(emptyList<String>(), ModCapabilityProbe.collectOuterRoundDomains(providers))
    }

    @Test
    fun `外轮域表 按包名升序拼接并去重保序`() {
        val providers = listOf(
            "mod.beta" to DomainMod(listOf("LW_X", "LW_Y")),
            "mod.alpha" to DomainMod(listOf("LW_Y", "LW_Z")),
        )
        assertEquals(
            listOf("LW_Y", "LW_Z", "LW_X"),
            ModCapabilityProbe.collectOuterRoundDomains(providers),
        )
    }

    @Test
    fun `本局无载体时 继任探测为空且名册为空`() {
        val session = checkNotNull(attach(tempGameRoot(), emptyList())) { "attach 返回 null：${diagnostics()}" }
        assertNull(ModCapabilityProbe.heirSelectionCarrier(session))
        assertTrue(ModCapabilityProbe.heirSelectionPackages(session).isEmpty())
    }

    @Test
    fun `本局 family 载体在场时 探测到包名与该实例的桥`() {
        val root = tempGameRoot()
        writeManifest(root, FamilyDeclarations.manifest)
        val session = checkNotNull(attach(root, listOf(familyPkg to FamilyMod()))) {
            "attach 返回 null：${diagnostics()}"
        }
        val carrier = checkNotNull(ModCapabilityProbe.heirSelectionCarrier(session)) {
            "没探测到继任载体（activePackages=${session.activePackages}）：${diagnostics()}"
        }
        assertEquals(familyPkg, carrier.first)
        val carrierMod = session.carrierModOf(familyPkg)
        assertTrue("载体实例应是 FamilyMod", carrierMod is FamilyMod)
        assertSame(
            "桥必须是该实例那一件，不是另造的新对象",
            (carrierMod as FamilyMod).heirSelectionBridge,
            carrier.second,
        )
        assertEquals(setOf(familyPkg), ModCapabilityProbe.heirSelectionPackages(session))
    }

    @Test
    fun `多载体时 继任探测按包名升序取首个`() {
        val root = tempGameRoot()
        val alphaPkg = "aaa.probe"
        writeManifest(root, FamilyDeclarations.manifest)
        writeManifest(root, ModManifest(packageId = alphaPkg))
        val alphaMod = HeirCapableMod(mode = "manual")
        val session = checkNotNull(
            attach(root, listOf(familyPkg to FamilyMod(), alphaPkg to alphaMod)),
        ) { "attach 返回 null：${diagnostics()}" }
        val carrier = checkNotNull(ModCapabilityProbe.heirSelectionCarrier(session)) {
            "没探测到继任载体（activePackages=${session.activePackages}）：${diagnostics()}"
        }
        assertEquals("aaa.probe 字典序最小，应当选", alphaPkg, carrier.first)
        assertSame(alphaMod.heirSelectionBridge, carrier.second)
        assertEquals(setOf(alphaPkg, familyPkg), ModCapabilityProbe.heirSelectionPackages(session))
    }

    private class PlainMod : EraMod {
        override fun onLoad(context: ModContext) = Unit

        override fun onEnable() = Unit

        override fun onDisable() = Unit

        override fun onUnload() = Unit
    }

    private class DomainMod(private val domains: List<String>) : EraMod, OuterRoundDomainProvider {
        override fun outerRoundDomains(): List<String> = domains

        override fun onLoad(context: ModContext) = Unit

        override fun onEnable() = Unit

        override fun onDisable() = Unit

        override fun onUnload() = Unit
    }

    private class HeirCapableMod(mode: String?) : EraMod, HeirSelectionCapable {
        override val heirSelectionBridge: HeirSelectionBridge = FakeBridge(mode)

        override fun onLoad(context: ModContext) = Unit

        override fun onEnable() = Unit

        override fun onDisable() = Unit

        override fun onUnload() = Unit
    }

    private class FakeBridge(private val mode: String?) : HeirSelectionBridge {
        override fun successionMode(): String? = mode

        override fun isManualSuccession(): Boolean = mode == "manual"

        override fun candidates(): List<EntityId> = emptyList()

        override fun displayNames(ids: Collection<EntityId>): Map<EntityId, String> = emptyMap()

        override fun chooseSuccessor(successor: EntityId): Boolean = false

        override fun clearSuccessor(): Boolean = false

        override fun pendingSuccessor(): EntityId? = null
    }
}
