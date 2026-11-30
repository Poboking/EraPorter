package com.eratw.port.android

/**
 * 已装 Mod 的来源（只影响设置页那行小字，不参与装配裁决）。
 *
 * Wave 2A-Part2 从 app 的 `ModManageModel.kt` 下沉：管理模型面与导入/重编链都要按来源分流，
 * 故归属 :mod-host；同包名 + 同简单名 ⇒ app 侧调用点（裸名 `ModSource`）零改动。
 */
enum class ModSource {
    /** 随包内置的 Kotlin 载体（只有 manifest，没有 .erbm）。 */
    BUILTIN,

    /** 编译好的数据包（.erbm + 同名 manifest 成对在场）。 */
    DATA_PACKAGE,

    /** 玩家从口上导入的包（kojo- 前缀，由 ModImportController 产出）。 */
    IMPORTED,
}
