package com.eratw.port.android

import com.eratw.port.core.entity.ComponentFieldSpec
import com.eratw.port.core.entity.ComponentFieldType
import com.eratw.port.core.entity.ComponentSchema
import com.eratw.port.core.entity.EntityKernel
import com.eratw.port.core.entity.NativeCharaField
import com.eratw.port.core.entity.PackageShortIdRegistry
import com.eratw.port.core.mod.ModDx4WriteGate
import com.eratw.port.core.save.SaveFolderMigration
import com.eratw.port.core.save.SaveService
import com.eratw.port.core.save.SidecarSaveBundle
import com.eratw.port.core.save.SidecarSaveInventory
import com.eratw.port.core.patch.DeclarationConflictException
import com.eratw.port.core.patch.DeclarationSnapshot
import com.eratw.port.core.patch.WriteGrantDeclaration
import com.eratw.port.core.patch.DeclaredCharaFieldRoute
import com.eratw.port.core.patch.ManifestCodec
import com.eratw.port.core.patch.ManifestFormatException
import com.eratw.port.core.patch.ManifestLoader
import com.eratw.port.core.vars.ModCsvCapacityLimitException
import com.eratw.port.core.vars.ModCsvLoadContext
import com.eratw.port.core.vars.VarDef
import com.eratw.port.core.vars.VarType
import com.eratw.port.core.vars.VariableStore
import com.eratw.port.modapi.EntityId
import java.io.File
import java.util.Locale
// RT2 注册表 bin 与预载 reject 面的文件级助手组：与收口写面（ModRuntimeSession.kt 的
// writeRegistryBinAtomically）分居两文件、同属「全局注册表 bin」一族。下列 helper 多为
// 无状态纯过程，不依赖 object 实例；object 内函数数因此不触碰 detekt TooManyFunctions
// 阈值（源头修，不加 Suppress、不动阈值）。
/** 全局注册表 bin 落位：gameRoot 根的 [ModRuntimeAssembly.REGISTRY_BIN_NAME]（裁定 1，运行期生成物非随包资产）。 */
internal fun registryBinOf(gameRoot: File): File = File(gameRoot, ModRuntimeAssembly.REGISTRY_BIN_NAME)


/**
 * [ModRuntimeAssembly.attach] 的 chara 路由供给产物（[wireCharaFieldRoutes] 的返回面）：
 * 唯一构造点第五参的实参来源 + 内核镜像 schema 的终审修正位。
 *
 * @param fields 逐格域清单；空 = 缺省路径（构造点第五参与缺省实参逐位同形）
 * @param mirrorSchemaOverride 用户变量占位类型修正后的镜像 schema（null = 无修正，内核
 *   schema 清单逐位原样）
 * @param originalMirror freeze 派生的原镜像 schema（override 的替换锚；无路由 = null）
 */
internal class CharaFieldRouteSupply(
    val fields: List<NativeCharaField>,
    val mirrorSchemaOverride: ComponentSchema?,
    private val originalMirror: ComponentSchema?,
) {

    /**
     * 内核 schema 清单（[EntityKernel] 构造实参）：override 存在时把镜像替换为终审修正版
     * （其余条目逐位原样；无修正时原清单零拷贝直通）。替换按镜像名匹配——镜像字段名单
     * 一（freeze 已闸撞名），类型修正只动镜像自己的字段。
     */
    fun kernelSchemas(base: List<ComponentSchema>): List<ComponentSchema> {
        val override = mirrorSchemaOverride ?: return base
        val anchor = checkNotNull(originalMirror) { "有镜像终审修正必有原镜像锚（供给缝内部不变量）" }
        return base.map { if (it.name.equals(anchor.name, ignoreCase = true)) override else it }
    }
}

/**
 * 单条路由行的 attach 终审结论（三参直呼构造；终审体住伴生 [review]——文件顶层函数数
 * 已贴 detekt TooManyFunctions 阈值，regbin helper 组既有注释的同一口径）。
 *
 * @param field 通过时的域行（用户 STR 占位修正 = **以 def 重造的行**，原行被替换）
 * @param mirrorTypeFix 通过且发生占位类型修正时的内核镜像字段修正型（null = 无修正）
 * @param rejection 拒收理由（点名变量与病因此；通过时 null）
 */
private class CharaRouteVerdict(
    val field: NativeCharaField?,
    val mirrorTypeFix: ComponentFieldType?,
    val rejection: String?,
) {
    companion object {

        /**
         * 单条路由行的 attach 期终审（[wireCharaFieldRoutes] 的逐条体；RECON Q3 两段式
         * 第二段，freeze 只做了声明侧形状闸）：① 形状/存在性闸见 [shapeRejection]；
         * ② 类型裁决见 [typeVerdict]。终审体拆两半是 detekt 环形复杂度阈值的源头修法。
         */
        fun review(route: DeclaredCharaFieldRoute, store: VariableStore): CharaRouteVerdict {
            val f = route.field
            // 变量存在性查「用户变量 ∪ 系统注册表」双源（store.userVar 覆盖 #DIM 声明的用户
            // 角色变量——它们不进 VariableRegistry；语义与 bindOf 的解析序同源，attach 期无
            // 运行期帧，私有作用域分支天然不进）。
            val def = store.userVar(f.variable)?.def ?: store.registry.def(f.variable)
            val rejection = shapeRejection(f, def)
            if (rejection != null) return CharaRouteVerdict(null, null, "pkg=${route.packageId} $rejection")
            return typeVerdict(f, checkNotNull(def) { "非拒收结论必有定义（终审内部不变量）" })
        }

        /**
         * 形状/存在性闸：① 变量存在性；② 角色性（`isCharacterData`）；③ 形状/dims
         * （freeze 派生恒 1 维族单格行，`def.dims` 必须恰 1 维且格号 < 尺寸——
         * VARIABLESIZE.CSV 族尺寸与声明跨度漂移在此点名）；④ FLOAT 无投射搬运路径
         * （[NativeCharaField] 只有 INT/STR 两型）；⑤ INT 变量挂 STR 镜像 = 声明面漂移。
         * 返回 null = 形状闸全过（类型裁决交 [typeVerdict]）。
         */
        private fun shapeRejection(f: NativeCharaField, def: VarDef?): String? = when {
            def == null -> "变量 ${f.variable} 未注册（路由行格 ${f.indices.toList()}）"
            !def.isCharacterData -> "变量 ${f.variable} 不是角色变量（isCharacterData=false）"
            f.indices.size != 1 || def.dims.size != 1 ->
                "变量 ${f.variable} 形状不符：路由行恒 1 维族单格" +
                    "（行下标 ${f.indices.toList()}，def.dims=${def.dims.toList()}）"
            f.indices[0] < 0 || f.indices[0] >= def.dims[0] ->
                "变量 ${f.variable} 格 ${f.indices[0]} 越出运行期尺寸 ${def.dims[0]}" +
                    "（VARIABLESIZE.CSV 族尺寸与声明跨度不符——freeze 只查出厂值，运行期在此终审）"
            def.type == VarType.FLOAT ->
                "变量 ${f.variable} 是浮点角色变量，投射器无浮点搬运路径" +
                    "（NativeCharaField 只有 INT/STR 两型）"
            def.type == VarType.INT && f.isStr ->
                "镜像字段 ${f.field} 冻结为 STR 而变量类型 INT（声明面漂移）"
            else -> null
        }

        /**
         * 类型裁决：占位重造只对 STR 变量的占位 INT 行发生（`def.type` 判别）——INT 系统
         * 族行照原样直通，重造错对象会把 INT 镜像字段改写成 STR、内核类型闸当场拒写；
         * STR 占位行重造 = 以 `def` 重造行 + 修正内核镜像字段类型（刀 1 TODO 判据原文；
         * 类型闸不同步修正 = pour 静默写空串）。
         */
        private fun typeVerdict(
            f: NativeCharaField,
            def: VarDef,
        ): CharaRouteVerdict = if (def.type != VarType.STR || f.isStr) {
            CharaRouteVerdict(f, null, null)
        } else {
            CharaRouteVerdict(
                NativeCharaField(f.variable, f.indices, f.field, true),
                ComponentFieldType.STR,
                null,
            )
        }
    }
}

/**
 * chara 路由供给缝（M5-4 刀 2 判据 1/2；与 `wireRelationProjection` 同位同形的分流取证）：
 * 从声明快照路由域（刀 1 freeze 派生）供给逐格 [NativeCharaField] 清单，唯一构造点第五参
 * 吃它。本函数只做 attach 期终审与类型修正，**不二次读 manifest、不复制声明语义**
 * （单源快照，RECON §2 Q3 步 2）。
 *
 * - **无路由** → 空清单 + 空修正（缺省路径逐位不变），FINE 取证一行。
 * - **有路由** → 逐条终审（[CharaRouteVerdict.review]），任一不符 = 收齐全部违规、逐条 logSink
 *   点名后整包拒（与「坏档整包拒」同口径，不做静默降级；先收齐再拒 = 一次装配看到全部
 *   病因此不用逐轮补修）。
 *
 * 日志行是取证面（非玩家可见文案，不进域文案表）。纯过程：无状态、无静态可变全局。
 */
internal fun wireCharaFieldRoutes(
    snapshot: DeclarationSnapshot,
    store: VariableStore,
    logSink: (String) -> Unit,
): CharaFieldRouteSupply {
    val domain = snapshot.charaFieldRoutes
    if (domain.isEmpty()) {
        logSink("mod.attach charaRoutes routes=0 skip(FINE) fields 空表缺省路径保持")
        return CharaFieldRouteSupply(emptyList(), null, null)
    }
    val mirror = requireNotNull(domain.mirrorSchema) { "有路由必有镜像 schema（freeze 域不变量）" }
    val rejections = ArrayList<String>()
    val fields = ArrayList<NativeCharaField>(domain.routes.size)
    val mirrorTypeFix = HashMap<String, ComponentFieldType>()
    for (route in domain.routes) {
        val verdict = CharaRouteVerdict.review(route, store)
        if (verdict.rejection != null) {
            rejections += verdict.rejection
        } else {
            val f = checkNotNull(verdict.field) { "终审通过必有域行（CharaRouteVerdict 内部不变量）" }
            fields += f
            val fix = verdict.mirrorTypeFix
            if (fix != null) {
                mirrorTypeFix[f.field.uppercase(Locale.ROOT)] = fix
                logSink(
                    "mod.attach charaRoutes 类型终审修正 pkg=${route.packageId} " +
                        "field=${f.field} 占位INT→STR（以 def 重造行）",
                )
            }
        }
    }
    if (rejections.isNotEmpty()) {
        for (reason in rejections) logSink("mod.attach charaRoutes 终审拒收 $reason")
        error("chara 路由 attach 终审整包拒（${rejections.size} 条，逐条见日志）：${rejections.first()}")
    }
    // 镜像 schema 的占位类型修正（无修正 = null 直通；修正 = 按 canonical 字段名替换型别，
    // isEntityRef 原样——镜像字段恒非实体引用，行格子不是 EntityId）。
    val override = if (mirrorTypeFix.isEmpty()) {
        null
    } else {
        val spec = mirror.schema
        ComponentSchema(
            spec.packageId,
            spec.name,
            spec.fields.map { fs ->
                val fixed = mirrorTypeFix[fs.name.uppercase(Locale.ROOT)]
                if (fixed == null) fs else ComponentFieldSpec(fs.name, fixed, fs.isEntityRef)
            },
        )
    }
    logSink(
        "mod.attach charaRoutes routes=${fields.size} fields=attached mirror=" +
            if (override == null) "as-frozen" else "type-corrected",
    )
    return CharaFieldRouteSupply(fields.toList(), override, mirror.schema)
}

/**
 * 阶段二并集装载（era-arch-v61u.md:160 的 ∪ 半边）：全局 bin 先、磁盘全部 sidecar 快照后。
 *
 * 只读装载：不写盘、不删任何东西（GC 不在本函数：孤儿侧车 GC 已随 RT2 MODGC 落在
 * 迁移相位，孤儿包 GC 落在 `ModChainAssembly.assemble` 开态入口）。
 * 形状判定全部走 core-vm 的单一来源 [SidecarSaveInventory]（RT2 MODGC 裁定 1）：
 * 伴生件后缀反推 [SidecarSaveInventory.companionBodyOf] 给出候选本体，再按
 * [SidecarSaveInventory.containerPath] 精确确认「这一件就是容器成员」—— `.rt2.part` /
 * `.rt2.bak` / `.journal` 等其它伴生件因此天然出局；本体形状
 * [SidecarSaveInventory.isLogicalSaveBody] 与 M4-3 删除相位 / 迁移面同一份知识；
 * 本函数不再持有第二份后缀表（regbin TODO ③ 销账）。
 *
 * 每个源独立 fail-closed（契约裁定 3）：坏档/冲突上日志面 + 跳过该源，其余源照并；
 * bin 缺失 = 正常首启；全部源坏 = 空注册表会话照常。装配期不抛穿。
 */
internal fun loadRegistryUnion(
    gameRoot: File,
    registry: PackageShortIdRegistry,
    logSink: (String) -> Unit,
) {
    // ① 全局 bin（缺失 = 正常首启，不写任何东西）
    val bin = registryBinOf(gameRoot)
    if (bin.isFile) {
        mergeRegistrySource(bin, { it }, registry, logSink)
    } else {
        logSink("mod.registry 全局 bin 缺失，正常首启（空注册表基线）")
    }
    // ② 磁盘全部 sidecar 快照：gameRoot 根 + sav 目录（含孤儿片：本体 .sav 缺失也并入）。
    // 用 filter 预处理而非循环内多次 continue：形状判定一次成形，避开 detekt 多跳转判据。
    for (dir in listOf(gameRoot, File(gameRoot, SaveFolderMigration.SAV_FOLDER))) {
        val sidecars = (dir.listFiles() ?: emptyArray())
            .filter { f ->
                val body = SidecarSaveInventory.companionBodyOf(f.name)
                f.isFile &&
                    body != null &&
                    // 必须是**容器成员**本身（不是 journal/.part/.bak 等其它伴生件）：
                    // 后缀反推给出本体，再按单源 containerPath 精确确认成员名。
                    f.name == SidecarSaveInventory.containerPath(body) &&
                    SidecarSaveInventory.isLogicalSaveBody(body)
            }
            .sortedBy { it.name }
        for (f in sidecars) {
            mergeRegistrySource(
                f,
                { raw -> SidecarSaveBundle.decode(raw).registrySnapshot },
                registry,
                logSink,
            )
        }
    }
}

/**
 * 并入单个源的注册表字节。[extract] 负责从源文件字节取出 [PackageShortIdRegistry.encode]
 * 产物：全局 bin 的字节本身即该产物（原样返回）；sidecar 源文件是 [SidecarSaveBundle]
 * 容器，取 [SidecarSaveBundle.registrySnapshot] 段（SidecarSaveBundle.kt:59/:175 decode 读回）。
 *
 * 复用 [PackageShortIdRegistry.mergeSnapshot]（SaveService.kt:212 缝的同一原语）——它先
 * 全量冲突校验再写入，异常前不会半合并，故「跳过该源」是干净的；操作的是会话级同一实例
 * （SaveService.kt:51 注入的 pkgRegistry 即本处 registry）。
 */
private fun mergeRegistrySource(
    file: File,
    extract: (ByteArray) -> ByteArray,
    registry: PackageShortIdRegistry,
    logSink: (String) -> Unit,
) {
    try {
        registry.mergeSnapshot(extract(file.readBytes()))
        logSink("mod.registry merge ok src=${file.name} count=${registry.count}")
    } catch (_: Exception) {
        // 坏 magic / 容器坏档 / decode 异常 / merge 冲突一律 fail-closed：上日志面 + 跳过该源，
        // 其余源照并；不拒载游戏、不抛穿装配（契约裁定 3）。Error 依 SaveFileIo 先例上抛。
        logSink("mod.registry warn 跳过损坏源 src=${file.name}（坏档或冲突）")
    }
}

/**
 * 装载前置段（`ModRuntimeAssembly.csvLoadContext` 的 `ManifestLoader.load`）的诊断留痕出口
 * （Lane DY，task-124 判据 2）。
 *
 * ## 为什么 catch 落在这里而不是 `GameHost.assembleSession`
 *
 * `assembleSession` 依赖 Android 视图 / 像素度量面，JVM 单测跑不到真接线；把「留痕 +
 * 原样重抛」收在本对象（前置段唯一生产入口的包装），负控才能对**真生产入口**断言「恰一行」，
 * GameHost 侧只留一行接线（源码哨兵钉住）。链装配（`assembleWithCatalog`）**不**包进来：
 * 它内部已有整链 catch + 原样重抛，再包一层会双份留痕。
 *
 * 落成独立对象而不是 [ModRuntimeAssembly] 的成员 / 文件级函数：该 object 与文件级函数都
 * 已贴着 detekt 的 `TooManyFunctions` 闸（存量 10/10、11/11），再加一个是红。
 */
internal object ModPreloadTrace {

    /**
     * 前置段装载的留痕包装：`csvLoadContext` 抛出的 [DeclarationConflictException] /
     * [ManifestFormatException] / [ModCsvCapacityLimitException] 先在**装配期同一条**
     * `modLogSink`（= `ModManageDiagnostics.record` + logcat）上留痕，再把**原实例**重抛
     * —— 类型/消息/时机不变，玩家仍看到启动失败屏。
     *
     * 三类失败是前置段仅有的 fail-closed 闸（声明冲突 / 坏 manifest 字节 / CSV 注入位硬上界），
     * 任何一类漏留痕 = 装配期 canonical 行缺失、玩家重启后设置页失败小节整节不渲染
     * （M2-BUG-01 同症状类）。容量越界的归因纪律见
     * [ModChainAssembly.tracePreloadCapacityReject]（表级违规无包归因 ⇒ `mod.reject` 取证行）。
     *
     * @param diagSink 装配期诊断 sink（生产 = `GameHost.modLogSink`，必须与链装配 / attach 同一实例）。
     * @param csvLogSink 本段既有的容量越界日志 sink（缺省不写；容量越界的 canonical 留痕
     *   不依赖它 —— 走 [diagSink] 的 `mod.reject` 行）。
     */
    fun csvLoadContextTraced(
        gameRoot: File,
        diagSink: (String) -> Unit,
        csvLogSink: (String) -> Unit = {},
    ): ModCsvLoadContext? = try {
        ModRuntimeAssembly.csvLoadContext(gameRoot, csvLogSink)
    } catch (e: DeclarationConflictException) {
        ModChainAssembly.tracePreloadReject(diagSink, all(gameRoot), e)
    } catch (e: ManifestFormatException) {
        ModChainAssembly.tracePreloadBadManifest(diagSink, badManifestName(gameRoot), e)
    } catch (e: ModCsvCapacityLimitException) {
        ModChainAssembly.tracePreloadCapacityReject(diagSink, all(gameRoot), e)
    }

    /** 前置段已读入的 manifest 磁盘文件名清单（与 `csvLoadContext` / 链装配同序同源）。 */
    private fun all(gameRoot: File): List<String> = files(gameRoot).map { it.name }

    /**
     * 坏 manifest 字节的磁盘文件名定位：按 `ManifestLoader.load` 的同一遍历序逐件重解码，
     * 第一个解码失败的即它（`ManifestFormatException` 的唯一来源 = `ManifestCodec.decode`）。
     * 万一定位不到，回落磁盘清单摘要 —— 宁可取证源粗一点，也不伪造一个不确定的文件名。
     */
    private fun badManifestName(gameRoot: File): String {
        val diskNames = all(gameRoot)
        for (file in files(gameRoot)) {
            if (runCatching { ManifestCodec.decode(file.readBytes()) }.isFailure) return file.name
        }
        return ModChainAssembly.diskNamesSummary(diskNames)
    }

    /**
     * 磁盘 manifest 清单：直接复用同文件私有的 [manifestFilesIn]（过滤/排序/停用闸同一份实现，
     * 不复制第二套扫描口径 —— 该口径演进时这里自动跟随）。
     */
    private fun files(gameRoot: File): List<File> =
        ModRuntimeAssembly.manifestFilesIn(ModRuntimeAssembly.manifestDirFor(gameRoot))
}

// ---------------------------------------------------------------------------
// ModDX4-B1：受控写面的装配辅助。收进文件级私有 object 而不是裸顶层函数：本文件顶层
// 函数数已抵 detekt TooManyFunctions（file）阈值，object 作用域自成一个计数单元。
// attach 的注入段与兑现闭包消费它们。
// ---------------------------------------------------------------------------

/** ModDX4-B1 写面装配辅助（见 object 内各成员 KDoc；无状态，全静态纯函数）。 */
internal object ModDx4WriteAssembly {

    /**
     * 各包 manifest 的 `write-grants` 段读数（packageId → 授权清单）。
     *
     * 与 [ModRuntimeAssembly.manifestFilesIn] 的启用集是同一批盘上 manifest（= 装载相位
     * ManifestLoader 消费的同一清单）；解码走 ManifestCodec.decode 的复用作用域（attach 内
     * 同字节缓存命中，零二次真解析）。无授权的包不出键。
     */
    fun grantsOf(manifests: List<File>): Map<String, List<WriteGrantDeclaration>> =
        manifests.mapNotNull { file ->
            val descriptor = ManifestCodec.decode(file.readBytes())
            if (descriptor.writeGrants.isEmpty()) null else descriptor.packageId to descriptor.writeGrants
        }.toMap()

    /**
     * 受控写的整型落库体：按名寻址形态与读侧（ModRuntimeAssembly.readIntVar）同形 ——
     * 0 维标量写本体、1 维非角色数组写 0 号元素（ERB 裸引用同形）。
     *
     * 授权闸（ModDx4WriteGate.authorize）已保证键存在且形态可寻址；这里的 def 缺席分支是
     * 授权闸之后的双重防御，抛 IllegalArgumentException 而不是静默吞（绝不写错格）。
     * 在转移边界兑现点执行（VM 线程），不在 API 调用点。
     */
    fun applyInt(store: VariableStore, name: String, value: Long) {
        val def = checkNotNull(store.registry.def(name)) {
            "受控写兑现时变量定义缺失：$name（授权闸已校验存在性，此处缺席 = 不变量破坏）"
        }
        if (def.argCount == 0) {
            store.writeInt(name, LongArray(0), value)
        } else {
            store.writeInt(name, longArrayOf(0L), value)
        }
    }

    /** 受控写的字符串落库体：口径同 [applyInt]，走 `writeStr`。 */
    fun applyStr(store: VariableStore, name: String, value: String) {
        val def = checkNotNull(store.registry.def(name)) {
            "受控写兑现时变量定义缺失：$name（授权闸已校验存在性，此处缺席 = 不变量破坏）"
        }
        if (def.argCount == 0) {
            store.writeStr(name, LongArray(0), value)
        } else {
            store.writeStr(name, longArrayOf(0L), value)
        }
    }
}
