package com.eratw.port.android

import com.eratw.port.core.save.SaveDiagnostics
import java.io.File

/** 包成员在盘上的形状：单文件 / 整棵目录树 / 必须委托专项回收器的钩子。 */
internal enum class PackageMemberShape { FILE, TREE, HOOK }

/**
 * 一个包的 14 类磁盘成员（唯一权威分类，见 [ModPackageCleaner.MEMBER_TABLE]）。
 *
 * 分类在这里而不是各调用点：历史上卸载写了一份名单、市场换包写了另一份、载体失败收尾写了第三份，
 * 结果 `deleteCarrierArtifacts` 漏清 `.assets` / `.codeid`，市场换包首败即停。成员身份只有一份。
 */
internal enum class PackageMember {
    MODULE,
    MANIFEST,
    SOURCES,
    FINGERPRINT,
    PACK_ID,
    ASSETMAP,
    CODE_ID,
    SETTINGS,
    MEDIA,
    DISABLED,
    TRUSTED,
    RUNTIME_TRUSTED,
    ASSETS,
    CHARA,
}

/**
 * 清扫表的一行：成员身份 + 盘上形状 + 由 packageId 派生文件名的唯一出口。
 *
 * [nameOf] 只允许引用既有单源常量（[ModPackageInventory] / [ModSettingsStore] / [ModDexGate] /
 * [ModEnablement] / [ModMediaReclaim]），不许在这里另写一份字面量。
 */
internal class PackageMemberSpec(
    val member: PackageMember,
    val shape: PackageMemberShape,
    val nameOf: (String) -> String,
)

/** 一次清扫的请求：清谁、清哪几类、为什么（进取证行）、以及运行期信任标记的运行期 id。 */
internal class CleanRequest(
    val packageId: String,
    val members: Set<PackageMember>,
    val reason: String,
    val runtimeTrustIds: List<String> = emptyList(),
    val runHooks: Boolean = false,
)

/**
 * 一次清扫的结果：逐件成败 + 钩子成败，绝不「首败即停」。
 *
 * [absent] 单独计数：本来就不在场的成员不是失败，也不该把 [clean] 判红（幂等重试要能成立）。
 */
internal class CleanReport(
    val removed: List<String>,
    val failed: List<String>,
    val absent: List<String>,
    val hooksFailed: List<String>,
) {
    /** 全部成员与钩子都已落定（失败面为空）。 */
    val clean: Boolean get() = failed.isEmpty() && hooksFailed.isEmpty()

    /** [names] 里实际删掉的件数（市场换包的 Done.removed 只数容器三件套）。 */
    fun removedCountOf(names: Collection<String>): Int = names.count { it in removed }

    /** 首条失败的具体件名（拼玩家可见失败文案用）。 */
    fun firstFailure(): String? = (failed + hooksFailed).firstOrNull()
}

/**
 * 包成员清扫器：声明式清扫表 + 统一容错收集。
 *
 * 四条路径共用同一份表与同一套收集（见 [UNINSTALL] / [MARKET_REPLACE] / [CARRIER_RESIDUE]）：
 * 显式卸载、市场换包、载体导入失败收尾、孤儿 GC。口径差异只剩「清哪几类 + 跑不跑钩子」，
 * 不再各写一份删除循环。
 *
 * 语义边界：
 * - 全部成员按表顺序逐件清扫，**单件失败不影响后续件**，失败件在原位保留并在 [CleanReport.failed] 精确点名；
 * - 每个动作留一条 `MOD_PKG_GC` 取证行（玩家零屏上提示，见 [SaveDiagnostics]）；
 * - 本对象不校验 packageId 形状：卸载路径已在调用前经 [ModEnablement.markerFile] 过闸，市场路径的 id 来自台账。
 */
internal object ModPackageCleaner {

    private const val DIAG_TAG: String = "MOD_PKG_GC"
    private const val MEDIA_HOOK_LABEL: String = "媒体面"
    private const val CODE_HOOK_LABEL: String = "代码产物面"

    /** 14 类成员的唯一清单（顺序 = 清扫顺序）。 */
    val MEMBER_TABLE: List<PackageMemberSpec> = listOf(
        PackageMemberSpec(PackageMember.MODULE, PackageMemberShape.FILE) { id ->
            id + ModPackageInventory.MODULE_EXTENSION
        },
        PackageMemberSpec(PackageMember.MANIFEST, PackageMemberShape.FILE) { id ->
            id + ModPackageInventory.MANIFEST_EXTENSION
        },
        PackageMemberSpec(PackageMember.SOURCES, PackageMemberShape.FILE) { id ->
            id + ModPackageInventory.SOURCES_EXTENSION
        },
        PackageMemberSpec(PackageMember.FINGERPRINT, PackageMemberShape.FILE) { id ->
            id + ModPackageInventory.FINGERPRINT_EXTENSION
        },
        PackageMemberSpec(PackageMember.PACK_ID, PackageMemberShape.FILE) { id ->
            id + ModPackageInventory.PACK_ID_EXTENSION
        },
        PackageMemberSpec(PackageMember.ASSETMAP, PackageMemberShape.FILE) { id ->
            id + ModPackageInventory.ASSETMAP_EXTENSION
        },
        PackageMemberSpec(PackageMember.CODE_ID, PackageMemberShape.FILE) { id ->
            id + ModPackageInventory.CODE_ID_EXTENSION
        },
        PackageMemberSpec(PackageMember.SETTINGS, PackageMemberShape.FILE) { id ->
            ModSettingsStore.memberName(id)
        },
        PackageMemberSpec(PackageMember.MEDIA, PackageMemberShape.HOOK) { id ->
            id + ModMediaReclaim.MANIFEST_SUFFIX
        },
        PackageMemberSpec(PackageMember.DISABLED, PackageMemberShape.FILE) { id ->
            id + ModEnablement.DISABLED_SUFFIX
        },
        PackageMemberSpec(PackageMember.TRUSTED, PackageMemberShape.FILE) { id ->
            ModDexGate.trustMarkerName(id)
        },
        PackageMemberSpec(PackageMember.RUNTIME_TRUSTED, PackageMemberShape.FILE) { id ->
            id + ModDexGate.TRUST_MARKER_SUFFIX
        },
        PackageMemberSpec(PackageMember.ASSETS, PackageMemberShape.TREE) { id ->
            id + ModPackageInventory.ASSET_DIR_SUFFIX
        },
        PackageMemberSpec(PackageMember.CHARA, PackageMemberShape.TREE) { id ->
            id + ModPackageInventory.CHARA_DIR_SUFFIX
        },
    )

    /** 显式卸载：13 类全清 + `code/` 与媒体面钩子（`ModManageUninstall`）。 */
    val UNINSTALL: Set<PackageMember> = PackageMember.values().toSet()

    /**
     * 市场换包（`MarketGameBridge`）：严格保持既有删除面 —— 容器三件套 + `.settings` + 两棵树。
     *
     * 不扩到 `.sources.sha256` / `.assetmap` / `.codeid`：这三个是导入落盘时会被整件覆盖的侧车，
     * 换包不该因它们不存在而改变 `Done.removed` 的语义（0 = 游戏产物本就缺席）。
     */
    val MARKET_REPLACE: Set<PackageMember> = setOf(
        PackageMember.SOURCES,
        PackageMember.MANIFEST,
        PackageMember.MODULE,
        PackageMember.SETTINGS,
        PackageMember.ASSETS,
        PackageMember.CHARA,
    )

    /**
     * 纯资源载体导入失败收尾：清掉可能残留在场的载体件（含 `.assets` / `.codeid`）。
     *
     * 不含 `.settings` / `.off` / `.trusted`：载体失败不该动玩家的偏好与信任表态（卸载才清）。
     */
    val CARRIER_RESIDUE: Set<PackageMember> = setOf(
        PackageMember.SOURCES,
        PackageMember.FINGERPRINT,
        PackageMember.MANIFEST,
        PackageMember.ASSETMAP,
        PackageMember.CODE_ID,
        PackageMember.ASSETS,
        PackageMember.CHARA,
    )

    /**
     * 按 [request] 清扫 [rt2Dir] 下的包成员，逐件容错并返回精确计数。
     *
     * 不抛异常（磁盘 IO 失败折进 [CleanReport.failed]）：调用方都是崩溃/卸载收尾路径，
     * 那里再抛只会把「没删净」变成「界面崩了」。
     */
    fun clean(rt2Dir: File, request: CleanRequest): CleanReport {
        val recorder = Recorder()
        sweepTable(rt2Dir, request, recorder)
        if (PackageMember.RUNTIME_TRUSTED in request.members) sweepRuntimeTrust(rt2Dir, request, recorder)
        runHooks(rt2Dir, request, recorder)
        return CleanReport(recorder.removed, recorder.failed, recorder.absent, recorder.hooksFailed)
    }

    /**
     * 按**实际在场的成员文件**清扫（孤儿 GC 专用）：名单由调用方从盘面枚举，不按 packageId 派生。
     *
     * 形状按「目录 ⇒ 整树 / 文件 ⇒ 单件」现判，与 [ModPackageInventory.gcOrphans] 的成员面一致；共用
     * [sweepOne] 的容错收集与 `MOD_PKG_GC` 留痕，GC 路径不再自带一份删除循环。
     */
    fun cleanPresent(members: Collection<File>, reason: String): CleanReport {
        val recorder = Recorder()
        for (member in members) {
            val shape = if (member.isDirectory) PackageMemberShape.TREE else PackageMemberShape.FILE
            sweepOne(member, shape, reason, recorder)
        }
        return CleanReport(recorder.removed, recorder.failed, recorder.absent, recorder.hooksFailed)
    }

    private fun sweepTable(rt2Dir: File, request: CleanRequest, recorder: Recorder) {
        for (spec in MEMBER_TABLE) {
            // 钩子型成员（媒体面）与运行期信任标记各走专项通道，避免同件删两遍或绕过既有闸；
            // 不在本次删除面上的成员直接跳过。
            val skip = spec.member !in request.members ||
                spec.shape == PackageMemberShape.HOOK ||
                spec.member == PackageMember.RUNTIME_TRUSTED
            if (skip) continue
            sweepOne(File(rt2Dir, spec.nameOf(request.packageId)), spec.shape, request.reason, recorder)
        }
    }

    private fun sweepOne(target: File, shape: PackageMemberShape, reason: String, recorder: Recorder) {
        if (!target.exists()) {
            recorder.absent.add(target.name)
            return
        }
        val removed = if (shape == PackageMemberShape.TREE) target.deleteRecursively() else target.delete()
        if (removed && !target.exists()) {
            recorder.removed.add(target.name)
            note(target.name, "包成员已删除（" + reason + "）")
        } else {
            recorder.failed.add(target.name)
            note(target.name, "包成员删除失败，原地保留（" + reason + "）")
        }
    }

    /**
     * 运行期信任标记（`<runtimeId>.trusted`）：必须经 [ModTrustStore.distrustMarker] 的路径闸删除，
     * 不能在这里裸 `File.delete()`（标记 id 来自 `.codeid` 侧车，属外部可写输入）。
     */
    private fun sweepRuntimeTrust(rt2Dir: File, request: CleanRequest, recorder: Recorder) {
        for (runtimeId in request.runtimeTrustIds) {
            val marker = File(rt2Dir, runtimeId + ModDexGate.TRUST_MARKER_SUFFIX)
            if (!marker.exists()) {
                recorder.absent.add(marker.name)
                continue
            }
            val cleared = runCatching { ModTrustStore.distrustMarker(rt2Dir, runtimeId) }.getOrDefault(false)
            if (cleared && !marker.exists()) {
                recorder.removed.add(marker.name)
                note(marker.name, "运行期信任标记已删除（" + request.reason + "）")
            } else {
                recorder.failed.add(marker.name)
                note(marker.name, "运行期信任标记删除失败（" + request.reason + "）")
            }
        }
    }

    /**
     * 关联清理钩子：媒体面（清单内旁挂文件）与 `code/`（dex 产物树）。
     *
     * 两者都只 WARN 不改卸载结局（既有口径），但失败会进 [CleanReport.hooksFailed] 让调用方看得见。
     */
    private fun runHooks(rt2Dir: File, request: CleanRequest, recorder: Recorder) {
        if (!request.runHooks) return
        // 媒体清单本身作为一件记录成败（卸载/换包之后它必须不在场）；清单内的旁挂文件由
        // [ModMediaReclaim] 按清单逐件清，失败折 hooksFailed 不算件级失败。
        val mediaName = request.packageId + ModMediaReclaim.MANIFEST_SUFFIX
        val mediaPresent = File(rt2Dir, mediaName).isFile
        val mediaCleared = runCatching { ModMediaReclaim.uninstall(rt2Dir, request.packageId) }
            .getOrDefault(false)
        if (!mediaCleared) {
            recorder.hooksFailed.add(MEDIA_HOOK_LABEL)
        } else if (mediaPresent && !File(rt2Dir, mediaName).exists()) {
            recorder.removed.add(mediaName)
            note(mediaName, "媒体清单已删除（" + request.reason + "）")
        }
        runCatching { ModCodeReclaim.uninstall(rt2Dir, request.packageId) }
        val codeDir = File(File(rt2Dir, MOD_CODE_DIR_NAME), request.packageId)
        if (codeDir.exists()) recorder.hooksFailed.add(CODE_HOOK_LABEL)
    }

    private fun note(name: String, detail: String) {
        runCatching { SaveDiagnostics.note(DIAG_TAG, name, detail) }
    }

    /** 可变的逐件收集器（对外只出不可变 [CleanReport]）。 */
    private class Recorder {
        val removed: MutableList<String> = ArrayList()
        val failed: MutableList<String> = ArrayList()
        val absent: MutableList<String> = ArrayList()
        val hooksFailed: MutableList<String> = ArrayList()
    }
}
