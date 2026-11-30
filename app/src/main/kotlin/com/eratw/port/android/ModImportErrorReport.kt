package com.eratw.port.android

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * KI-4 报错专页的纯层（2026-11-23）：导向行判据 + 错误报告拼装。
 *
 * 单独成文件是照 [ModImportBatchResultUi] 的同款理由：`ModImportUi.kt` 的顶层函数数已冻结
 * 在 detekt 文件级上限（加了这三个纯函数就顶过 11），本文件只吃 [ModImportFailureKind] 与
 * [ModImportCopy]，不碰状态机与渲染。上屏点 = `ModImportUi.FailureBlock` / `SuccessBlock`。
 */

/**
 * 报错页的导向行（KI-4 ②）：按失败类别指明该找谁——
 *
 * - COMPILE / IDENTITY：错误来自口上包自身（编译错误 / 身份不符是包内容），移植版修不了，
 *   玩家该把报告转给口上作者；
 * - STORAGE：本机存储问题，先自查空间 / 权限，仍失败才轮到移植版；
 * - UNEXPECTED：内部兜底，一律带报告找移植版。
 *
 * 纯函数（Compose 里判不到，单测逐类断言）。
 */
internal fun modImportFailureGuidance(kind: ModImportFailureKind, copy: ModImportCopy = ModImportCopy.ZH): String =
    when (kind) {
        ModImportFailureKind.COMPILE, ModImportFailureKind.IDENTITY -> copy.failureGuidanceAuthorFormat
        ModImportFailureKind.STORAGE -> copy.failureGuidanceStorageFormat
        ModImportFailureKind.PASSWORD -> copy.failureGuidancePasswordFormat
        ModImportFailureKind.ARCHIVE -> copy.failureGuidanceArchiveFormat
        // C2：导向句指向「先装前置再重导」，而不是「去找作者」——缺的是另一个包，不是这份包的错。
        ModImportFailureKind.DEPENDENCY -> copy.failureGuidanceDependencyFormat
        ModImportFailureKind.UNEXPECTED -> copy.failureGuidanceUnexpectedFormat
    }

/**
 * 批量结果里**某一项**的错误报告全文（B2）：与单包报错页同一个拼装器（[modImportErrorReportText]），
 * 只把来源名换成该项自己的名字；成功项 / 取消项返回 null（没有报告可复制）。
 *
 * 为什么单列一层而不是在 Composable 里拼：批量结果面每一行都要能「一键复制这一包」——玩家手里
 * 只该拿到那一项的内容（整批 30 条塞给作者反而定位不了）。展示层那 200 字截断不参与这里：
 * 复制出去的永远是全文（编译错误自带 文件:行）。
 */
internal fun modImportBatchItemReportText(
    item: ModImportBatchOutcome.Item,
    copy: ModImportCopy = ModImportCopy.ZH,
    nowMillis: Long,
): String? {
    val failure = item.outcome as? ModImportOutcome.Failed ?: return null
    return modImportErrorReportText(failure.kind, failure.message, copy, nowMillis, listOf(item.zipName))
}

/**
 * 报告/读数面的本地时间戳（ISO 形 `yyyy-MM-dd HH:mm`，固定 [Locale.ROOT]）：
 * 转给口上作者 / 移植版的报告要能对时，不随设备语言漂移。纯函数。
 */
internal fun formatImportTimestamp(millis: Long): String =
    SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.ROOT).format(Date(millis))

/**
 * 一键复制的错误报告全文（KI-4 ③）：玩家转给口上作者 / 移植版的正文——
 *
 * ```
 * <errorReportTitle>
 * <errorReportKindFormat 填 modImportFailureTitle>
 * <errorReportTimeFormat 填 formatImportTimestamp>
 * <来源行（[sourceNames] 非空才出，逗号连名）>
 * ----
 * <message 全文不截断（编译错误自带 文件:行）>
 * ```
 *
 * 拼装是纯函数（[nowMillis] 由调用方注入，单测钉死时间戳）；message 原文不吞不改
 * （I7 可定位纪律）。[sourceNames] 取预览态的包显示名（Unavailable 时空表 = 省行）。
 */
internal fun modImportErrorReportText(
    kind: ModImportFailureKind,
    message: String,
    copy: ModImportCopy = ModImportCopy.ZH,
    nowMillis: Long,
    sourceNames: List<String> = emptyList(),
): String = buildList {
    add(copy.errorReportTitle)
    add(copy.fill(copy.errorReportKindFormat, modImportFailureTitle(kind, copy)))
    add(copy.fill(copy.errorReportTimeFormat, formatImportTimestamp(nowMillis)))
    if (sourceNames.isNotEmpty()) {
        add(copy.fill(copy.errorReportSourcesFormat, sourceNames.joinToString(", ")))
    }
    add("----")
    add(message)
}.joinToString("\n")
