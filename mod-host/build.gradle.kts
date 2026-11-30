plugins {
    alias(libs.plugins.kotlin.jvm)
}

// Wave 2A：Mod 领域的纯 JVM 宿主机层。
//
// 铁律 4：本模块是 `kotlin.jvm` 纯 JVM —— 不依赖 Android SDK、不依赖 `:platform`
// （AGP 变体与纯 JVM 模块的消费面不兼容），且源码里 0 个 android 包 import。
// 包名沿用搬迁前的 `com.eratw.port.android` / `com.eratw.port.platform.storage`
// （路线 A：保包名平移），调用方 import 零变动。
//
// 依赖方向单向：:mod-host -> :core-vm（api，传递 :mod-api）；
// :platform 用 api 再导出本模块，原有「经 :platform 拿 ModStore」的模块继续无感。
kotlin {
    jvmToolchain(libs.versions.jvmTarget.get().toInt())
}

dependencies {
    // 下沉文件用到 core 的类型（ModRuntimeHost 等）；api 因为它出现在公开签名上。
    api("com.eratw.port:core-vm")
    // 单测是 JUnit4（与 :app / :platform 同口径：ModStoreTest 用 TemporaryFolder）。
    // Gradle 的 Test 任务缺省即 JUnit4，故不必设 useJUnitPlatform。
    testImplementation(libs.junit4)
}
