package com.eratw.port.android

/**
 * 批导入的分组与循环（task-178）：[ModImportController.importBatch] 的唯一实现体。
 *
 * 单独成文件是为了不把控制器类撑破 detekt 的类体上限（[ModImportController] 的既有复杂度
 * 已按签名冻结在 baseline，禁放宽闸门）；分组 / 循环 / 收结果本身与单包链无关，只依赖
 * 「一项 = 一组 [PickedModFile]」和「怎么跑一项」两个口——[run] 的 [importOne] 可注入，
 * 测试因此能构造单项异常 / 循环本体异常，而不必在生产分支里埋开关。
 *
 * 复用口径不变：每项执行仍是调用方传入的**既有单包导入**（生产 = [ModImportController.import]），
 * 编译 / 转码 / 落盘 / 身份校验 / 迁移仍只有那一份实现。
 */
internal object ModImportBatchRunner {

    /**
     * 选中文件 → 批次项分组（纯函数、顺序稳定）：zip 整包各成一项；非 zip 的直选源合成
     * 一项；组在结果里的位置 = 其首个成员在选中序里的位置（所以「zip、散装、zip」⇒ 三项，
     * 中间那项是散装组）。判 zip 用 [ModZip.isZipName]（与相位⓪同一口径）。
     */
    fun groupsOf(files: List<PickedModFile>): List<List<PickedModFile>> {
        val groups = ArrayList<MutableList<PickedModFile>>()
        var loose: MutableList<PickedModFile>? = null
        for (file in files) {
            if (ModZip.isZipName(file.displayName)) {
                groups.add(mutableListOf(file))
            } else {
                var target = loose
                if (target == null) {
                    target = ArrayList()
                    loose = target
                    groups.add(target)
                }
                target.add(file)
            }
        }
        return groups
    }

    /**
     * 逐项顺序跑 [groups]，收成 [ModImportBatchOutcome]。
     *
     * 两层隔离：单项异常由 [itemOutcome] 折成该项自己的一行（后续项继续）；外层 try/catch
     * 兜**循环本体**异常（迭代器 / 项名拼接炸了），已完成项原样保留、原因进
     * [ModImportBatchOutcome.batchFailure]。两个兜底都用调用方的 [unexpected] 折文案——
     * 生产口径是控制器既有的 [ModImportOutcome.Failed] + 玩家面 [ModImportCopy.unexpectedFormat]。
     */
    fun run(
        groups: List<List<PickedModFile>>,
        copy: ModImportCopy,
        importOne: (List<PickedModFile>) -> ModImportOutcome,
        unexpected: (Exception) -> ModImportOutcome.Failed,
        /**
         * B2 批次级进度：每项**开跑前**报一次「第 [index] 个 / 共 [total] 个」（1 起算）。
         *
         * 报在开跑前而不是跑完后：进度条要回答的是「现在走到哪一包」，跑完再报等于玩家看到的
         * 永远是上一包。null = 不需要（重编 / 批量重尝路径零开销）。
         */
        onItemStarted: ((index: Int, total: Int) -> Unit)? = null,
    ): ModImportBatchOutcome {
        val items = ArrayList<ModImportBatchOutcome.Item>(groups.size)
        val loopFailure = runCatching {
            for ((index, group) in groups.withIndex()) {
                onItemStarted?.invoke(index + 1, groups.size)
                val name = group.joinToString(copy.nameListSeparator) { it.displayName }
                val outcome = itemOutcome(group, importOne, unexpected)
                items.add(
                    ModImportBatchOutcome.Item(
                        zipName = name,
                        outcome = outcome,
                        // 单项重试（B2）：**只给失败项**留入参字节（成功项的字节立刻放掉），
                        // 与 pendingPasswordImport 同一条纪律——「玩家还能重试」的才留载荷，
                        // 且宿主关掉覆盖层时整批结果连同载荷一起丢。
                        retryPicked = group.takeIf { outcome is ModImportOutcome.Failed },
                    ),
                )
            }
        }.exceptionOrNull()
        // B1 取消：相位边界抛出的 [ModImportCancelledException] 不是失败，是「这一批到此为止」。
        // 已完成项原样保留（它们各自是一个已独立提交/回滚的事务），取消项不入 items——硬塞成
        // 一项就会在结果页多出一行「失败」，而取消不是失败。后续项根本不再开跑（玩家要求停）。
        if (loopFailure is ModImportCancelledException) {
            return ModImportBatchOutcome(items = items.toList(), cancelled = true)
        }
        return if (loopFailure == null) {
            ModImportBatchOutcome(items = items.toList())
        } else {
            ModImportBatchOutcome(items = items.toList(), batchFailure = foldFailure(loopFailure, unexpected))
        }
    }

    /** 单项异常隔离：可预期的失败由 [importOne] 自己折好；这里兜「跑这一项时冒出来的异常」。 */
    private fun itemOutcome(
        group: List<PickedModFile>,
        importOne: (List<PickedModFile>) -> ModImportOutcome,
        unexpected: (Exception) -> ModImportOutcome.Failed,
    ): ModImportOutcome = runCatching { importOne(group) }
        .getOrElse { foldFailure(it, unexpected) }

    /**
     * 兜底口径与单包链一致：Exception 折成该项 / 批级失败；Error（OOM、栈溢出这类）**不吞**，
     * 原样抛给调用方——批量层不该把进程级故障伪装成「这一包导入失败」。
     *
     * B1 取消是同一条口径的第三种：它是控制流、不是失败，原样抛给 [run] 的取消支，
     * 不许在这里折成一行「这一包导入失败」（玩家会以为是包坏了）。
     */
    private fun foldFailure(
        t: Throwable,
        unexpected: (Exception) -> ModImportOutcome.Failed,
    ): ModImportOutcome.Failed = when {
        t is ModImportCancelledException -> throw t
        t is Exception -> unexpected(t)
        else -> throw t
    }
}
