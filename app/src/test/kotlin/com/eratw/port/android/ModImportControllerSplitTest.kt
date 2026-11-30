package com.eratw.port.android

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * E3 拆分后的**结构闸**：拆文件最容易坏的不是逻辑，是「接线被搬走一半」——本类按实际落点钉四条，
 * 任何一条被破坏就红：
 *
 * 1. **单一职责的落点**：失败收口与包身份只在 `ModImportOutcomes.kt`、编译链入口只在
 *    `ModImportCompilePipeline.kt`；原文件里不许再有这些声明（防「拆一半又贴回来」）。
 * 2. **唯一入口没断**：`import()` 仍在 `ModImportController.kt`；编译入口与身份解析在**导入主链**
 *    （控制器 + 已切出的相位文件）上各只许出现一次，载体链经 `importWithoutSources(` 进，
 *    载体段自身仍只有一份声明。判据钉「主链合计」，不钉死单个文件名（见 [importChainText]）。
 * 3. **编译入口的两个调用方都在**：导入与重编——「编译只有一份实现」靠这两个调用点，拆文件时
 *    最容易漏掉重编那条。
 * 4. **主文件不再膨胀**：`ModImportController.kt` 行数不得超过 [CONTROLLER_LINE_CAP]。
 *
 * 为什么不测行为：E3 是搬移，行为由全量 app 套件前后对照负责；本类只钉「文件与接线的形状」。
 *
 * ## 没搬的部分（照实记，别让下一波以为漏了）
 *
 * 载体导入整段（`importWithoutSources` / `importPureAssetPack` / `writeCarrierArtifacts` 等）
 * **留在了控制器**：搬进新文件后 detekt 增量闸把 4 条存量违例算成新增（`importPureAssetPack`
 * LongMethod 90 / ReturnCount 6、`importWithoutSources` ReturnCount 4、两处
 * `TooGenericExceptionCaught`），而其中 `catch (Exception)` 是**刻意的失败折返**（收窄会改变
 * 行为），`ReturnCount`/`LongMethod` 收窄等于重写落盘收尾段——那是重构，不是 E3 的「纯搬移」。
 * 收窄这四项 = 单独的卡（另立项），不是本条 lane 能顺手带过的。
 */
class ModImportControllerSplitTest {

    private fun sourceOf(name: String): String {
        val candidates = listOf(
            File("src/main/kotlin/com/eratw/port/android/$name"),
            File("../app/src/main/kotlin/com/eratw/port/android/$name"),
        )
        return candidates.firstOrNull { it.isFile }?.readText()
            ?: error("找不到 $name（试了 ${candidates.map { it.path }}）")
    }

    private fun lineCountOf(name: String): Int = sourceOf(name).split('\n').size

    /**
     * 导入主链源码合集（控制器 + 切出去的相位文件）。
     *
     * **2026-11-29 改钉（规矩⑨）** —— E3-2 第 2 步切片 1 把「解包后路由 + 编译相位」搬进
     * `ModImportCompilePhase.kt` / `ModImportSourceFace.kt` 之后：
     * - **旧语义**：`compileToModule(` / `resolveImportIdentity(` 必须出现在 `ModImportController.kt`
     *   里，断言把文件名写死；
     * - **新语义**：判据不变（各只许一处调用、不许两份实现），但落点改为「整条导入主链合计恰好一次」；
     * - **依据**：`ModImportCompilePhase.kt:114`（身份解析）/ `:138`（编译入口）——
     *   搬移是 E3-2 的正当产出，写死文件名的闸会把「搬对了」判成红。
     *
     * 复制成两份仍然会红（合计 2 次），所以判据没有放松，只是不再钉死文件名。
     */
    private fun importChainText(): String =
        IMPORT_CHAIN_FILES.joinToString("\n") { sourceOf(it) }


    @Test
    fun `失败收口与包身份只在收口文件里`() {
        val outcomes = sourceOf("ModImportOutcomes.kt")
        assertTrue(outcomes.contains("fun ModImportController.failed("))
        assertTrue(outcomes.contains("fun ModImportController.packageIdFor("))
        val controller = sourceOf("ModImportController.kt")
        assertFalse("failed 不许再在控制器里声明", controller.contains("private fun failed("))
        assertFalse("packageIdFor 不许再是控制器成员", controller.contains("internal fun packageIdFor("))
        assertEquals(
            "packageId 常量只许一处声明",
            1,
            controller.split("internal const val PACKAGE_ID_BYTES").size - 1,
        )
        assertFalse("收口文件不许再复制一份常量", outcomes.contains("const val PACKAGE_ID_BYTES"))
    }

    @Test
    fun `导入入口仍然只走一条编译链与一条载体链`() {
        val controller = sourceOf("ModImportController.kt")
        assertEquals("import() 必须还在控制器（唯一入口）", 1, controller.split("fun import(").size - 1)
        assertEquals(
            "编译入口在主链上只许一处调用（import → compileToModule）",
            1,
            importChainText().split("compileToModule(").size - 1,
        )
        assertTrue("载体分支必须从 import 进", controller.contains("importWithoutSources("))
        assertEquals(
            "载体整段只许一份声明（搬走或留下都可，不许两处）",
            1,
            controller.split("private fun importPureAssetPack(").size - 1 +
                sourceOf("ModImportCompilePipeline.kt").split("importPureAssetPack(").size - 1,
        )
        val pipeline = sourceOf("ModImportCompilePipeline.kt")
        assertTrue("编译入口必须落在管道文件", pipeline.contains("fun ModImportController.compileToModule("))
        assertFalse("编译入口不许留在控制器", controller.contains("fun compileToModule("))
    }

    @Test
    fun `编译入口的两个调用方都在`() {
        assertTrue(
            "导入侧必须调 compileToModule（切片 1 后落在 ModImportCompilePhase.kt）",
            importChainText().contains("compileToModule("),
        )
        assertTrue(
            "重编侧必须调同一个 compileToModule（编译只有一份实现）",
            sourceOf("ModRecompile.kt").contains("compileToModule("),
        )
    }

    @Test
    fun `身份解析段只在身份文件里`() {
        val identity = sourceOf("ModPackageIdentity.kt")
        assertTrue(
            "身份解析段必须落在身份文件（E3-2 第一刀）",
            identity.contains("fun ModImportController.resolveImportIdentity("),
        )
        assertEquals(
            "主链上只许调用一次 resolveImportIdentity（切片 1 后落在 ModImportCompilePhase.kt）",
            1,
            importChainText().split("resolveImportIdentity(").size - 1,
        )
        val controller = sourceOf("ModImportController.kt")
        assertFalse(
            "原始的 resolve 调用不许再回到控制器（整段搬走了）",
            controller.contains("ModPackageIdentity.resolve("),
        )
        assertTrue(
            "拒导必须折成失败面返回（不是忽略）",
            identity.contains("ImportIdentityResolution.Denied("),
        )
    }

    /**
     * 提交相位的**调用序与补偿序**（E3-2 第 4 片新增，A1/A2 边界的结构钉）。
     *
     * 为什么必须钉：`snapshot → finalize → commit → restore` 这串搬错不会当场炸，只会在
     * 「四件套提交失败」这一条罕见路径上留下坏引用（旧字节被删 + 新地址键成孤儿 + `.codeid`
     * 指向新身份）。顺序靠人眼看不出，靠断言能。
     *
     * 钉的是**文本顺序**（源码里谁先出现），因为 Kotlin 里这四步是顺序语句；一旦有人把
     * restore 挪到 commit 之前、或把快照挪到 finalize 之后，索引关系立刻反过来。
     */
    @Test
    fun `提交相位调用序——快照优先于finalize且补偿在提交之后`() {
        val persist = sourceOf("ModImportPersist.kt")
        // 四件套提交只许落在 runFourPieceCommit 一个函数里：注入缝（fourPieceMove 非 null / null）
        // 本来就两个分支各一行调用，但两行**同属一次提交语义**（同一个 fourPieces、同一个事务）。
        // 判据因此钉「函数归属」而不是「字符串次数」——次数会把注入缝判成两份事务。
        val commitFnAt = persist.indexOf("private fun ModImportController.runFourPieceCommit(")
        assertTrue("四件套提交必须收在一个函数里（runFourPieceCommit）", commitFnAt >= 0)
        val commitBody = persist.substring(commitFnAt)
        assertEquals(
            "四件套提交在提交函数里只许两个分支各一次（注入缝 / 默认换名）",
            2,
            commitBody.split("ModArtifactTransaction.commit(").size - 1,
        )
        assertEquals(
            "控制器里那一次 commit 只能是载体两件套（四件套提交不许留在控制器）",
            1,
            sourceOf("ModImportController.kt").split("ModArtifactTransaction.commit(").size - 1,
        )
        val snapshotAt = persist.indexOf("snapshotCodeFace(")
        val finalizeAt = persist.indexOf("finalizeCodeArtifact(")
        val commitAt = persist.indexOf("ModArtifactTransaction.commit(")
        // 注意：**不能**在全文件里找第一个 `faces.asset.plan.staged?.discard()`——台账失败支里也有
        // 一处，全文件索引会把「失败支顺序」误判成通过（2026-11-29 反向证明抓到的判据漏洞）。
        // 所以先框到 runFourPieceCommit 函数体，再在体内比顺序。
        val saSuccessAt = commitBody.indexOf("discardAfterFourPieceSuccess(")
        val failureBranch = commitBody.substring(saSuccessAt)
        val discardAt = failureBranch.indexOf("faces.asset.plan.staged?.discard()")
        val restoreInBranch = failureBranch.indexOf("restoreOnFourPieceFailure(")
        val gcInBranch = failureBranch.indexOf("gcHalfBaked(")
        assertTrue("快照必须在文件里（A1 undo-log 落点）", snapshotAt >= 0)
        assertTrue(
            "A1：快照必须先于代码产物 finalize（finalize 会写新 .codeid 并 prune 旧版本，快照晚了就无旧可回）",
            snapshotAt < finalizeAt,
        )
        assertTrue("代码产物 finalize 必须先于四件套提交（A1 前移）", finalizeAt < commitAt)
        assertTrue("失败支里必须有三面 discard", discardAt >= 0)
        assertTrue(
            "失败支顺序：三面 discard 必须先于 restore（先回收未提交面，再恢复已改的代码产物面）",
            discardAt < restoreInBranch,
        )
        assertTrue("A1：restore 之后才跑半成品 GC", restoreInBranch in 0 until gcInBranch)
    }

    /**
     * 成功支与失败支的守卫关系：`discardAfterFourPieceSuccess` 只能在 `persistFailure == null`
     * 里执行；能到它前面，说明「提交失败却把 undo-log 丢了」——那是 A1 判据的反面。
     */
    @Test
    fun `提交成功支只在无失败时丢弃undo日志`() {
        val persist = sourceOf("ModImportPersist.kt")
        val guardAt = persist.indexOf("persistFailure == null")
        val dropAt = persist.indexOf("discardAfterFourPieceSuccess(")
        val restoreAt = persist.indexOf("restoreOnFourPieceFailure(")
        assertTrue("成功支必须有 persistFailure == null 守卫", guardAt >= 0)
        assertTrue(
            "discardAfterFourPieceSuccess 必须写在成功支里（守卫之后、restore 之前）",
            guardAt < dropAt && dropAt < restoreAt,
        )
        assertEquals("丢弃 undo-log 只许一处", 1, persist.split("discardAfterFourPieceSuccess(").size - 1)
    }

    /**
     * ⑤″′ 台账**在**四件套提交之前，且失败支三面回收齐全（C1 fail-closed 的形状）。
     */
    @Test
    fun `身份台账先于四件套提交且失败回收三面`() {
        val controller = sourceOf("ModImportController.kt")
        val ledgerAt = controller.indexOf("recordIdentityLedger(")
        val commitAt = controller.indexOf("commitFourPiece(")
        assertTrue("台账调用必须在控制器里（阶段顺序可见）", ledgerAt >= 0)
        assertTrue("C1：台账必须先于四件套提交（提交后再写台账会让失败包留下指向空身份的行）", ledgerAt < commitAt)
        val persist = sourceOf("ModImportPersist.kt")
        val ledgerFnAt = persist.indexOf("fun ModImportController.recordIdentityLedger(")
        assertTrue("台账实现落在提交相位文件", ledgerFnAt >= 0)
        val catchAt = persist.indexOf("catch (e: IOException)", ledgerFnAt)
        assertTrue("台账失败支必须 catch IOException", catchAt > ledgerFnAt)
        val failureBody = persist.substring(catchAt, minOf(persist.length, catchAt + 600))
        listOf(
            "faces.asset.plan.staged?.discard()",
            "faces.media.plan.staged?.discard()",
            "faces.codeArtifactPlan?.discard()",
        ).forEach { discardCall ->
            assertTrue("台账失败支必须回收：$discardCall", failureBody.contains(discardCall))
        }
    }

    @Test
    fun `主文件行数不许涨回原样`() {
        val lines = lineCountOf("ModImportController.kt")
        assertTrue("ModImportController 现在 $lines 行，超上限 $CONTROLLER_LINE_CAP", lines <= CONTROLLER_LINE_CAP)
    }

    /**
     * B1 封印点只在主链上出现一次（E3-2 第 3 片新增）。
     *
     * 为什么钉这条：`cancellation?.seal()` 是「盘上零改动 → 开始出现非事务暂存面」的唯一分界。
     * 相位切分最容易犯的错不是忘掉它，而是**搬动时多出一处**（例如 stage 段复制一份、或某面各自
     * seal 一次）——那样第二批取消请求会在别名不同的窗口里被吞掉，单测看不出来。
     *
     * 这不是「测形状的洁癖」：seal 的语义是单向不可逆（`ModImportCancellation.seal`），
     * 第二处调用点必然改变某条路径的取消结局。
     */
    @Test
    fun `取消封印点全链只许一处`() {
        val chain = importChainText()
        assertEquals(
            "seal() 在主链上只许出现一次（B1 封印点唯一）",
            1,
            chain.split("cancellation?.seal()").size - 1,
        )
        assertTrue(
            "封印点必须落在 stage 相位文件里（E3-2 第 3 片：ModImportStaging.kt）",
            sourceOf("ModImportStaging.kt").contains("cancellation?.seal()"),
        )
        // 封印必须出现在进入 STAGE_ASSETS 之后、资源面 stage 之前：顺序错了会让「取消窗口」多开或早关。
        val staging = sourceOf("ModImportStaging.kt")
        val enterAt = staging.indexOf("enter(ModImportStage.STAGE_ASSETS")
        val sealAt = staging.indexOf("cancellation?.seal()")
        val stageAt = staging.indexOf("ModImportAssets.stageSafely(")
        assertTrue("STAGE_ASSETS 必须先于 seal（enter=$enterAt, seal=$sealAt）", enterAt in 0 until sealAt)
        assertTrue("seal 必须先于资源面 stage（seal=$sealAt, stage=$stageAt）", sealAt in 0 until stageAt)
    }

    private companion object {
        /**
         * 主文件行数上限：**随文件缩小而下调**（E3-2 第 3 片后 1045 行，上限 1060 = 实值 + 15）。
         *
         * 为什么要跟着降：上限钉在旧值等于闸跟着文件一起松——1,313 行时定 1,280 是有意义的，
         * 拆到 1,045 行后仍钉 1,280，就等于允许 235 行职责悄悄长回来而闸不响。
         * 每次切片搬完后按实值重定（留十几行给下一次小修的余量），并在提交信息里写明。
         */
        const val CONTROLLER_LINE_CAP: Int = 1010

        /** 导入主链文件；搬运范围变化时同步这里（`ModImportController` + 已切出的相位文件）。 */
        val IMPORT_CHAIN_FILES = listOf(
            "ModImportController.kt",
            "ModImportCompilePhase.kt",
            "ModImportSourceFace.kt",
            "ModImportStaging.kt",
            "ModImportPersist.kt",
        )
    }
}
