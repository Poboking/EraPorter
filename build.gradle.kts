// 根构建脚本：仅做插件版本声明与全模块公共配置
//
// AGP 8.8.2 的最低 Gradle 版本是 8.10.2（本仓 wrapper 正是该版本）。
plugins {
    kotlin("jvm") version "2.0.20" apply false
    kotlin("android") version "2.0.20" apply false
    // 壳层 Compose：编译器插件版本必须与 Kotlin 同版（2.0.20）。
    id("org.jetbrains.kotlin.plugin.compose") version "2.0.20" apply false
    id("com.android.application") version "8.8.2" apply false
    id("com.android.library") version "8.8.2" apply false
}

allprojects {
    group = "com.eratw.port"
    version = "0.1.0-SNAPSHOT"
}

// ---------------------------------------------------------------------------
// 公开仓档位：壳层仓独立检出时的用例范围
//
// 下面这批用例断言的是**单仓检出的目录形状**——app 与 core-vm / render / mod-api
// 同级、夹具树在仓根 fixtures/ 下，靠 `../core-vm/src/main/kotlin/...` 这类相对路径
// 直接读引擎源码与夹具。壳层与引擎拆成两个仓后这些路径不成立，整类不生成；
// 引擎侧同名语义由 Kotera 自己的用例覆盖，这里不重复。
//
// 单仓检出（仓根下同时有 core-vm/ 与 fixtures/，即 app 与引擎同源）或加
// `-PeratwFullTests` 时照常生成、照常跑。
// ---------------------------------------------------------------------------
val monorepoLayout =
    file("core-vm/src/main/kotlin").isDirectory && file("fixtures").isDirectory
val layoutEvidenceTests = listOf(
    "com.eratw.port.android.BootUnpackWireTest",
    "com.eratw.port.android.BootViewMetricsWireTest",
    "com.eratw.port.android.CommandEndWaitWiringTest",
    "com.eratw.port.android.EraA2CharaTemplateTrackTest",
    "com.eratw.port.android.EraW1AssetOverlayWiringTest",
    "com.eratw.port.android.EraW1CharaLinkOrderTest",
    "com.eratw.port.android.GameHostFrameWireTest",
    "com.eratw.port.android.GameHostGenerationGateWireTest",
    "com.eratw.port.android.GameHostMeasureWireTest",
    "com.eratw.port.android.MetricsSingleSourceTest",
    "com.eratw.port.android.ModContextFaceGateTest",
    "com.eratw.port.android.ModCsvPlanWireTest",
    "com.eratw.port.android.ModDx3CharaTrackProbeTest",
    "com.eratw.port.android.ModImportAssetsTest",
    "com.eratw.port.android.ModSessionTeardownInventoryTest",
    "com.eratw.port.android.SaveCheckpointWiringTest",
)
if (!monorepoLayout && !providers.gradleProperty("eratwFullTests").isPresent) {
    subprojects {
        tasks.withType<Test>().configureEach {
            filter { layoutEvidenceTests.forEach { excludeTestsMatching(it) } }
        }
    }
}

