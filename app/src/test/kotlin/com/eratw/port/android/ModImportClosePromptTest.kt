package com.eratw.port.android

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * B1 关闭确认面的**形态判据 + 接线哨兵**（纯 JVM，无 Compose）。
 *
 * 判据侧钉 [modImportClosePromptOf] 的三种形态；接线侧读源码钉「宿主真的走了 gate」
 * ——JVM 单测实例化不了 Activity，与 `ShellDesignSystemTest` 同一口径，断的是接线还在，
 * 不是渲染好看。
 *
 * 反向证明锚（两条）：① 把 [modImportClosePromptOf] 的 `sealed` 分支摘掉（恒
 * [ModImportClosePrompt.CANCELLABLE]）⇒「过了写盘边界，取消键必须置灰」红；② 把宿主的
 * `dismissModImport` 改回直接关（不经 `requestDismiss`）⇒ 接线哨兵红。
 */
class ModImportClosePromptTest {

    // ------------------------------------------------------------------ 形态判据

    @Test
    fun `没在导入时不显示确认面 关闭键照旧直接关`() {
        assertEquals(
            "非导入中（待机 / 结果页）点关闭不许弹确认——那一侧没有可取消的东西",
            ModImportClosePrompt.NOT_SHOWN,
            modImportClosePromptOf(importing = false, prompted = false, sealed = false),
        )
        assertEquals(
            "玩家点过关闭、但导入已经收场：确认面自己收起，不许留一颗对着完成导入的取消键",
            ModImportClosePrompt.NOT_SHOWN,
            modImportClosePromptOf(importing = false, prompted = true, sealed = true),
        )
    }

    @Test
    fun `导入中没点关闭时不显示确认面`() {
        assertEquals(
            "导入进行中、玩家还没点关闭：动作行仍是正常形态",
            ModImportClosePrompt.NOT_SHOWN,
            modImportClosePromptOf(importing = true, prompted = false, sealed = false),
        )
    }

    @Test
    fun `导入中点了关闭且令牌还活着 两颗键都可点`() {
        assertEquals(
            "导入中点关闭必须先问：两颗键（后台继续 / 取消导入）都可点",
            ModImportClosePrompt.CANCELLABLE,
            modImportClosePromptOf(importing = true, prompted = true, sealed = false),
        )
    }

    @Test
    fun `过了写盘边界 取消键必须置灰并给原因句`() {
        assertEquals(
            "令牌封了（已进入写盘段）后再请求取消必然无效：取消键置灰，不许假装还能取消",
            ModImportClosePrompt.WRITING_SEALED,
            modImportClosePromptOf(importing = true, prompted = true, sealed = true),
        )
        for (copy in listOf(ModImportCopy.ZH, ModImportCopy.EN, ModImportCopy.JA)) {
            assertTrue(
                "${copy.lang}：写盘段不可取消必须有一句玩家可读的原因，不许只置灰不说话",
                copy.closePromptCancelBlocked.isNotBlank(),
            )
        }
    }

    // ------------------------------------------------------------------ 接线哨兵

    @Test
    fun `宿主关覆盖层必须经 gate 问一次 不许直接关`() {
        val host = sourceOf("SettingsActivity.kt")
        assertTrue(
            "dismissModImport 必须先问 gate（requestDismiss），导入中只开确认面、不关覆盖层",
            host.contains("!gate.requestDismiss(importing)"),
        )
        assertTrue(
            "确认面「后台继续」必须走 gate.choose(KEEP_RUNNING)：只收覆盖层，不动令牌",
            host.contains("choose(ModImportCloseChoice.KEEP_RUNNING)"),
        )
        assertTrue(
            "确认面「取消导入」必须走 gate.choose(CANCEL_IMPORT)",
            host.contains("choose(ModImportCloseChoice.CANCEL_IMPORT)"),
        )
        assertTrue(
            "点取消的当下必须再判一次 isSealed：确认面开着时导入可能刚好跨过封印",
            host.contains("if (token?.isSealed == true)"),
        )
        assertTrue(
            "gate 必须与令牌同生：起跑处用同一个令牌新建",
            host.contains("ModImportCloseGate(cancellation)"),
        )
    }

    @Test
    fun `动作行必须按形态渲染三颗键与原因句`() {
        val parts = sourceOf("ModImportChromeParts.kt")
        assertTrue(
            "取消键文案必须取表（closePromptCancelImport），不许就地写字面量",
            parts.contains("text = copy.closePromptCancelImport"),
        )
        assertTrue(
            "后台继续文案必须取表（closePromptKeepRunning）",
            parts.contains("text = copy.closePromptKeepRunning"),
        )
        assertTrue(
            "取消键只有令牌还活着时才可点（置灰闸就是这一行）",
            parts.contains("enabled = prompt == ModImportClosePrompt.CANCELLABLE"),
        )
        val ui = sourceOf("ModImportUi.kt")
        assertTrue(
            "写盘段不可取消的原因句必须画在动作行正上方（copy.closePromptCancelBlocked）",
            ui.contains("copy.closePromptCancelBlocked"),
        )
    }

    private fun sourceOf(relative: String): String {
        val candidates = listOf(
            File("src/main/kotlin/com/eratw/port/android/$relative"),
            File("../app/src/main/kotlin/com/eratw/port/android/$relative"),
        )
        val file = candidates.firstOrNull { it.isFile }
            ?: error("找不到 $relative（试了 ${candidates.joinToString { it.path }}）")
        return file.readText(Charsets.UTF_8).replace("\r\n", "\n")
    }
}
