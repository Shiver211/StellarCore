# GreedyCraft 2 的 StellarCore 1.5.22 维护分支

仓库：https://github.com/Shiver211/StellarCore/tree/gc2-1.5.22

基线固定为 `47477615e390eed9a55c140e8af57f8cf209da70`，提交时间
`2025-04-30 22:57:48 +08:00`，原版本号 `1.5.22`。维护版本为 `1.5.22-gc2.29`。
后续移植在 `gc2-1.5.22` 上单独提交，不合并新版 master 的全部改动。

## 已迁移内容

### gc2.29 客户端启动缓存

启动环境和资源包指纹不再校验 CustomSkinLoader 的归档。每次启动重打包的 `CustomSkinLoader/Core/CustomSkinLoader-Common.jar` 不参与模型、图集及 CCL 缓存的失效判断，皮肤模组仍正常加载。

`LegacyV2Adapter` 按底层资源包校验；Quark 表情包按 `EmoteSystem.emotesDir` 校验，不依赖构造时可能为空的父类目录。

修复 HammerCore `EmptyModelPack` 等动态资源包导致整表缓存被禁用的问题。Mekanism Extras 生成资源按内容校验。比较两次启动的 `engine` 和 `resources` 指纹可定位失效来源；`Unverified pack types` 一次列出所有未支持的资源包类型。

```text
# general.performance.vanilla
B:BakedModelDiskCache=true       # 依赖 ParallelModelLoader、StitcherCache
B:AtlasPixelDiskCache=true       # 依赖 ParallelTextureLoad、StitcherCache
B:AdditionalModelLoaderDiskCache=true
# general.performance.ctm
B:ModelLoaderDiskCache=true
# general.performance.forestry
B:ParallelArboricultureModelBake=true
```

上述为新配置默认值，已有配置以实例为准。烘焙模型和图集快照不用于 OptiFine 或 F3+T。遇到无法验证的资源包时，整表缓存回退到常规加载，日志中查找 `Unverified pack`。CCL 拒绝缓存沿用 `BakedModelDiskCache` 开关。此前的 `ParsedModelDiskCache` 和 `ModelGeometryDiskCache` 不再生效。

首轮等待 `Saved snapshot` 和 `Saved atlas pixel cache` 后退出；用同一 JAR、资源包及配置重启，检查 `Warm cache HIT`、`Warm atlas HIT` 及实际跳过数量。图集解码与方块、物品加载重叠，不要把各阶段耗时直接相加。冷、热启动分别记录主菜单可交互时间，并核对物品覆盖、动画纹理和 F3+T。缓存分块 2 MiB，单表未压缩上限 1536 MiB，像素数组本身仍需堆空间。

### 历史版本（以下开关仅供旧版本参考）

gc2.25 从结构与几何缓存的全局签名中排除启动时重打包的 `CustomSkinLoader/Core/CustomSkinLoader-Common.jar`。皮肤模组照常加载，其他归档的签名规则不变。

gc2.24 为结构和几何磁盘表区分 `file not found`、`format mismatch` 和 `signature mismatch`，签名不一致时打印本轮期望值与文件中的值，`debug.log` 可对照各归档的 `Signature source`。不变更缓存格式和失效规则；更换星核 JAR 后首轮签名变化属正常。

gc2.23 修复 FoamFix `dynamicItemModels=true` 时的启动崩溃。FoamFix 会替换 `ItemLayerModel.bake`，因此物品几何缓存改挂 `getQuadsForSprite`；标准 Forge 和 FoamFix 调用该入口时都可命中。结构缓存、方块面几何缓存和配置不变。
使用实例里的 FoamFix 实际变换离线复现 gc2.22 的注入失败；gc2.23 在相同变换下完成冷启动写入和跨 JVM 的热命中，顶点数据与未缓存结果一致。

gc2.22 在客户端首次模型注册增加两层磁盘缓存：

- **模型结构**：保存原版／Forge `ModelBlock` 的模型定义、父模型、纹理引用、显示变换和物品谓词覆盖。普通方块变体直接恢复合并结果；`multipart` 和复杂 `forge_marker` 恢复各层 JSON 树，仍使用 Forge 适配器解释条件、变体和自定义参数。Forge 照常链接父模型、解析纹理并注册依赖。支持 JAR/ZIP、原版和 FML 目录包、ResourceLoader 的 `resources` / `oresources`。校验生效资源及所有参与合并的方块状态层；无法验证的动态来源、有 `.mcmeta` 的文件、CIT 专用模型走原流程。
- **几何**：保存标准 `FaceBakery` 顶点、朝向、法线和贴图内局部 UV，另覆盖 Forge `ItemLayerModel` 生成物品的挤出网格。物品层根据贴图 ID、尺寸、帧 alpha、tint 和变换匹配；方块面按几何输入共享模板。命中后仍从本次图集绑定真实 sprite，不缓存整套 `IBakedModel` 或旧图集坐标。生成物品的相同顶点属性只存一次，以减少单条记录占用。OptiFine、自定义 sprite 或未知顶点格式走原流程。

gc2.22 移除 AE2 UVL 专用判定缓存，不改 AE2 的模型加载器；不读取或删除旧 `stellarcore-ae2-uvl-model-rejections.dat`。CTM、LibNine 的旧归档判定缓存和开关保留，二者只记已解析的“不接管”结果。所有磁盘模型缓存都不用于 `F3+T`，不跳过 `ModelBakeEvent`。

```text
# config/stellar_core.cfg；均默认关闭，修改后重启。
# general.performance.vanilla
# cache/stellarcore-model-structure.dat
B:ParsedModelDiskCache=false
# cache/stellarcore-model-geometry.dat
B:ModelGeometryDiskCache=false
# cache/stellarcore-libnine-model-rejections.dat
B:AdditionalModelLoaderDiskCache=false
# LibNine 还需要 ParallelModelLoader、ResourceExistStateCache、L9ModelsIsOfTypeCache。

# general.performance.ctm
# cache/stellarcore-ctm-model-rejections.dat
B:ModelLoaderDiskCache=false
```

用同一个 JAR 和相同模组、资源包、CTM/LibNine 设置做对照。启用缓存后，首轮等两张表都出现 `saved` 再退出；不清缓存直接启动第二次。先看 `[StellarCore-ModelAssets]` 的 `read N records` 与 `cache miss`，再看 `hits` / `source fallback`；`hits` 本身也包含本轮新建记录的复用。结构层比较 `[StellarCore-ModelStartup]` 的 `Blocks`、`Items`，几何层比较并行烘焙或 `Registry after atlas`，同时计入 `Startup caches ready` 的等待时间。图集拼接另计；有缓存也不会跳过它。整包启动收益待实测。

验证：完整测试与构建通过（75 项）。离线应用模型 Mixin，跨两个 JVM 验证目录模型和 multipart 方块状态命中；更换图集位置后，标准方块面和生成物品仍与 Forge 原烘焙的顶点数据逐位一致。另验证了复杂 Forge 方块状态的解析树回放。

gc2.19 移植上游 `522dfef` 的纹理上传缓冲缩容：`TextureUtil.DATA_BUFFER` 初始由 4194304 个 int（16 MiB）降至 65536 个 int（256 KiB），减少初始直接缓冲容量 15.75 MiB。数组和 BufferedImage 上传均保留完整行分块；超宽纹理按需扩容以容纳一行，扩容后复用缓冲。红青立体模式只转换当前片段，避免小分块触发整张源图的重复转换和分配。

```text
# general.performance.vanilla；默认开启，false 并重启可回退。
B:TextureUploadBuffer=true
```

实例没有 OptiFine，本次验证以原版路径为准；代码保留上游的 OptiFine 自动停用条件。`TextureUploadReplayTest` 的 4 项测试重放真实 Minecraft 方法及新 Mixin，核对三个容量常量注入点，覆盖初始直接容量、分块边界/末段、像素/alpha/偏移、BufferedImage、mipmap、过滤/钳制参数、红青立体片段转换、源数组不变以及超宽扩容复用。仅替代 GL 上传为记录器，尚未在游戏内检查画面；上传调用次数会增加，实际内存和性能收益待实测。

2026-12-07 的完整 `test build` 通过，60 项测试无失败或跳过。安装包已核对新类、客户端 JSON、原区块配置、版本元数据、三个容量常量声明和缓冲/转换/上传方法的 SRG 映射；加载条件仍由独立配置开关控制。

gc2.18 移植上游 `7b701e8` 的强加载区块去重：票据按唯一坐标查询/加载，全部在调用线程执行；普通区块迭代器惰性跳过已返回的强加载坐标，避免同一区块重复 tick。profiler 使用成对的子区段，保留调用方区段。

```text
# general.performance.forge；沿用原开关，false 并重启可回退。
B:ChunkManager=true
```

`ForcedChunkIterationTest` 的 3 项测试通过，提取实际 Mixin 及 lambda 字节码执行，覆盖多票据重复位置、已加载/未加载、普通区块重叠、引用身份不同的同坐标区块、负坐标、空票据、主线程查询和惰性消费。未启动游戏，实际 tick 耗时待实测。

gc2.17 移植上游 `7b701e8` 的 Forge 物品模型表缩容：`register` 和 `rebuildCache` 中的每物品 metadata 表以 1 为初始容量，保留原哈希表扩容、模型查找和重建。Mixin 优先级 1100，沿用上游对 VintageFix 重写的兼容方式。

```text
# general.performance.forge；设为 false 并重启可恢复默认初始容量。
B:ItemModelMesherCapacity=true
```

AE2 对应缩容直接落在本地 `Applied-Energistics-2` 的 `NormalItemVariantList.records`：初始容量为 2，提交 `ae575296c`。没有添加 AE2 缩容 Mixin；原有未提交的 `OreHelper` 修改已保留。AE2 的完整 `test build` 通过。

2026-12-07 的完整构建通过：StellarCore 53 项、AE2 87 项测试无失败或跳过。核对安装包新增类、客户端 Mixin 配置、版本元数据和 `register`/`rebuildCache` 的 SRG 映射；真实 Forge 字节码分别有 2/1 个目标构造点。直接调用新 Mixin 工厂和本地 AE2 新构建中的 records 表，验证初始槽位为 2/4、256 条目扩容与查询、引用身份以及模型表清空重建。该离线验证未启动游戏，画面、资源重载和实际内存收益待实机验收。

gc2.16 移植上游 `7b701e8` 的 NBT 常量池按需创建：byte 仍预创建 256 个常量，short/int/long/float/double 的 327680 个对象改为请求时创建，索引数组保留。原子发布保证并发复用同一实例；范围、浮点整数归一化和 `NBTPrimitiveConstantsPool` 开关保持原行为。

`NBTTagPrimitivePoolTest` 的 3 项测试通过，覆盖隔离类加载器首次初始化、数值与复用范围、浮点规则及 64 次并发请求的同实例和数据可见性。

gc2.15 移植上游 `7b701e8` 的纹理缓存共享像素：仅保存尺寸和 RGB 数组，读取时创建共享数组的 BufferedImage 视图，取走 RGB 时移除图像缓存。保留原引用身份键、资源关流、并行纹理加载和 OptiFine 路径；沿用 `ParallelTextureLoad` 开关。

`AtlasPngReaderTest` 的 2 项测试通过，新增验证实际调色板/交错动画及 RGBA PNG 的共享视图、透明度、带偏移的子区域读取和取走像素后清除图像引用。

gc2.14 移植上游 `1165afb` 的 IC2 电量条修复：`ElectricItemNonDurability=false` 时，充电/放电均在原 `DamageHandler.setDamage` 后立即返回，不再将显示 damage 清零。开关为 true 的零耐久逻辑保持原行为。

2026-12-07 的完整 `test build` 通过，50 项测试无失败或跳过。已核对安装包的新类/Mixin 配置、版本元数据、Locale 的 SRG 方法/字段，以及 IC2 两条分支的打包字节码。IC2 源码与上游修复一致；实际游戏启动、F3+T、语言切换、画面和性能收益仍待实机验收。

gc2.13 移植上游 `ae55d8a` 与 `951f20e`：SplashProgress.finish 返回且启动线程停止后，将 16 MiB 上传缓冲引用置空；再次 start 时恢复。全局/TESR Tessellator 的初始容量降至 64 KiB，不修改 BufferBuilder 扩容或顶点写入。堆外内存由 JVM 回收，并非置空后立即归还。

2 项缓冲测试通过：真实 BufferBuilder 从 64 KiB 扩容后全部顶点字节保持一致；直接调用生命周期 Mixin 验证存活线程保留缓冲、结束后释放、重新启动恢复直接缓冲且不重复替换。Mixin 编译映射检查通过；游戏内绘制及实际内存收益待实机验收。

```text
# general.performance.forge
B:ReleaseSplashUploadBuffer=true
# general.performance.vanilla
B:TessellatorInitialCapacity=true
# 两项均可设为 false 并重启以单独回退。
```

gc2.12 移植上游 `1a3e29f` 的语言加载优化：Forge 从已缓冲的 UTF-8 内容识别 `PARSE_ESCAPES`，仍交给 `Properties.load` 解析转义；原版 Locale 直接扫描字符缓冲，减少每行列表、数组及无用的格式匹配器。保留 Forge hook、重复键覆盖顺序与调用方关流行为。

`LanguageLoadingReplayTest` 的 2 项测试通过：提取实际 Forge/Locale 与新 Mixin 的方法字节码进行对照，覆盖转义、Unicode、格式符、混合换行、重复键写入顺序、一万行文件和读取失败。游戏内语言切换与启动收益待实机验收。

```text
# general.performance.forge；设为 false 并重启可恢复原解析路径。
B:LanguageLoading=true
```

gc2.11 移植上游 `7b701e8` 的 PNG 单次读取：并行纹理加载中通过同一资源流读取 PNG 尺寸、动画元数据及像素；保留 1.5.22 的 BufferedImage/RGB 缓存与 OptiFine 路径。失败预读会关流并清理缓存，后续沿用原加载路径。

`AtlasPngReaderTest` 的 2 项测试通过，覆盖小调色板/交错动画 PNG、大 RGBA PNG 的像素一致性、单次开流和损坏文件关流。游戏画面及启动收益待实机验收。

```text
# general.performance.vanilla；要求 ParallelTextureLoad=true。
B:SingleReadAtlasPng=true
# 设为 false 并重启可恢复原 PNG 读取路径。
```

gc2.9 集中修复 CTM：

- `ResourceMetadataCache` 合并同一资源的并发读取，成功、缺失及 IOException 均缓存到下一次 `invalidateCaches()`；失败继续抛异常，重载更换缓存实例，避免旧任务回写。沿用 `TextureMetadataHandlerImprovements` 开关。
- `MixinMetadataSectionCTM` 只兼容不存在的 `BLOOM`，默认使用 `CUTOUT`，指定纹理使用 `TRANSLUCENT`；真实存在的 BLOOM 和其他渲染层不变，其他无效层继续报错。`MixinResourceUtilBloom` 与缓存入口通过线程局部上下文传递纹理路径，正常、异常及嵌套读取后恢复上下文。该兼容独立于并行加载开关。
- 所有纹理资源及其他模组 JAR 保持原样。保留亮度参数不等于恢复 Lumenized 后处理泛光。

`test build` 通过，39 项测试无失败。实际 CTM 1.0.2.31 JAR 在缓存开启/关闭两种模式下注入并执行 181 份原始 BLOOM 定义，177 份 CUTOUT、4 份 TRANSLUCENT，解析后其他字段与基准一致。离线执行还验证缺失/失败缓存、重载重试、64 次同键并发及关流；仅替代配置初始化与资源 I/O，不代表已启动游戏。画面与启动收益仍待实机验收。

| 内容 | 来源与适配 |
| --- | --- |
| 加载后冻结模型池，清空并收缩底层哈希表 | Gct-Core `42972db0668ebe6bc95c923228200cea63214a6e` 中的 `StellarQuadPoolHelper` 和 4 个 stellarcore mixin；改为星核源码原生实现。保留加载期间去重、冻结后同步返回原对象、异步/延迟提交跳过的行为。 |
| HUD 缓存维度黑名单及 IGI 绘制 | 本地 bansoukou 的 `StellarCore-1.5.22.jar`；对应上游 `af8dd723bb4f64b30763d8d6fd5b29282ec6fe84`。继续读取现有 `HudCachingDimensionBlacklist`。 |
| 无锁小写字符串池 | 上游 `019acc5eace2f09aa6ea2dbfc6a72dc82f5540ca`；使用 `NonBlockingHashMap` 和原子计数。 |
| CTM 纹理完整路径缓存、线程安全元数据缓存 | 上游 v1.6.8 的 `MixinResourceUtil`，文件最后变更为 `1c138ceb2394b3e8702010a5271704840cb1e9b7`；未移植连接规则缓存，资源重载时清理路径缓存。 |
| LibNine 按资源缓存模型类型 | 上游同一提交的 `MixinL9Models`；保留 1.5.22 的资源重载注册实例，并保留跨命名空间识别模型的原实际行为。 |
| 默认资源包类路径索引（gc2.2） | 每次模型加载前一次扫描所有命名空间；仅完整索引的确定未命中跳过 `Class.getResource`。命中保留原加载器与路径校验，OptiFine 资源提供逻辑仍先执行，资源重载/加载结束释放索引，同时关闭存在性探测流。 |
| 特殊资源来源兼容（gc2.3） | 对无法枚举的非 `file:` URL 单独保留原 `URLClassLoader.findResource` 查询，索引未命中时再检查这些来源。修复 Forge `asmgen:/` 和 ZenUtils `jar:` 地址使整个索引回退的问题；加载结束关闭辅助加载器，记录其他禁用原因。 |
| 成功定位后复用 URL（gc2.4） | 默认资源包通过路径校验后，直接打开已定位 URL，避免 `Class.getResourceAsStream` 再次搜索类路径。保留 OptiFine 优先资源流、路径校验异常回退、开流失败返回 null；局部变量不跨调用共享。 |
| 共享外部资源目录索引（gc2.5） | ResourceLoader 与 B.A.S.E 在模型加载期间共用目录快照；保留各自 isFile/exists 语义、资源优先级和原开流逻辑，加载结束及资源重载释放。特殊路径、符号链接或扫描失败回退原查询。 |
| IGI 物品图标帧缓冲缓存（gc2.6） | 文字绘制后将延迟图标绘入同一 FBO，沿用 HUDFPS；修复 CanoeEdition 图标纹理生成后的嵌套 FBO 恢复并保留目标 alpha。`HUDFramebufferItemCache` 默认开启，重启生效；关闭后恢复逐帧图标绘制。 |
| 路径校验异常时复用 URL（gc2.7） | 修复 Windows 对 JAR 资源路径校验抛出 IOException 后再次搜索类路径的问题。正常开流与异常回退通过 `@Share` 复用同次调用的 URL，保留路径校验、OptiFine 优先资源流及开流失败返回 null。 |
| 类路径直接定位与归档配方预检（gc2.8） | 1) `ClasspathAssetIndex` 保留父加载器优先的 JAR URL 映射，命中与未命中均 O(1) 解析，不再扫描全部 JAR；对非 `file:` 条目跳过 `FolderResourcePack.validatePath`（消除 Windows 规范化开销），探针已知 JAR 命中跳过开流解压；2) 新增 `ArchivePathIndex` + `MixinCraftingHelper` / `Avaritia` `_factories.json` 预检（配置项 `FastModAssetLookup`），启动后在 `loadComplete` 清理，消除并发 `ZipFileSystemProvider.removeFileSystem` 锁竞争；3) 扩展 `DirectoryResourceIndex` 改为零分配字符串与顶级域快速剪枝，补齐 `OverridingResourceLoader`、ResourceLoader `getInputStream`（末尾文件名一致时跳过 `getCanonicalFile()`）以及原版 `FolderResourcePack.getFile`（保持大小写敏感后缀校验，跳过 `validatePath`/`isFile()`）。 |

早期维护版已删除旧 bansoukou 包中没有对应实现的 `ParallelModelLoaderBlackListPredefined`、
`DirectoryResourcePackIndex` 两个无效配置项；gc2.5 为本次实际实现重新加入后者，默认开启。
并行模型黑名单仍使用原有 `ParallelModelLoaderBlackList`。
默认资源包索引覆盖父加载器和 Manifest 附加类路径；
未知加载器、无法读取的 jar 或指向资源的旧式 JarIndex 保留原查询。
gc2.3 的 `complete=true` 表示已覆盖全部查询来源，包括按需查询的 `fallbackSources`，
并非所有来源都被转换成了文件索引。虚拟来源中的新增资源仍由原协议处理器决定。
gc2.5~gc2.8 的目录索引接入 ResourceLoader 1.5.3（`NormalResourceLoader` 与 `OverridingResourceLoader`）、原版 `FolderResourcePack` 及 B.A.S.E 3.14.0，
同时受 `ResourceExistStateCache` 与 `DirectoryResourcePackIndex` 控制。
未加入模型磁盘缓存或 HEI 专项优化。

原始文件 SHA-256：

```text
mods/StellarCore-1.5.22.jar
e6235c16ab45ed5497b4664b1eb236abd63cd13ebe4b5d968014478cb7b59403
bansoukou/StellarCore-1.5.22.jar
551ae038df0eeeacadfc071e481dce3e4185822d0058d6f0e99e2a6d25566592
```

## 构建

使用 JDK 17 运行 Gradle 8.2。字节码版本保持原 1.5.22 的情况：
主体为 Java 8，生成的版本常量类 `Tags` 为 Java 17。
恢复旧构建所需的变更包括 RFG 1.4.2、GTNH HTTPS Maven、取消 Azul 厂商限制，
以及显式使用 UTF-8 处理资源并保留 JSON 转义，避免损坏中文模组描述和换行。
GitHub Actions 同步使用 JDK 17。

```powershell
$env:JAVA_HOME = 'C:\Program Files\Java\jdk-17'
.\gradlew.bat test build --no-daemon --console=plain
# 游戏安装包：build/libs/StellarCore-1.5.22-gc2.29.jar
# 不要安装 -dev、-sources 或 -javadoc 包。
```

本地 `test build` 已通过，共 24 项 JUnit 测试。3 项覆盖模型池生命周期及字符串池；
16 项覆盖类路径索引和默认资源包，包括查询、父加载器、Manifest、目录变更、重建、多版本 jar、
未知来源回退、并行查询、探测流关闭、原版资源索引回退及动态 ResourceLocation，
以及虚拟资源增删、关闭后回退、带目录或类文件后缀的 `jar:` URL。

gc2.6 另使用实际 IGI 3.0.0.20 与新星核 Mixin 做离线转换和调用链验证：
确认重复行修复、冷纹理的 FBO/viewport 恢复、绘制顺序、缩放、状态变化及开关回退；
1000 个未刷新帧中无物品绘制、NBT 哈希/复制或额外 GL 查询。游戏类型及 GL 状态使用替身，画面和 FPS 仍需游戏内验收。
gc2.5 新增 5 项覆盖目录快照的本机大小写规则、isFile/exists、特殊路径回退、
重建、并发共享和诊断模式。实际 ResourceLoader/B.A.S.E jar 的注入离线验证通过。
gc2.4 新增直接打开已定位 URL、IOException 返回 null 的测试；原版及 OptiFine G5
字节码的 Mixin 注入离线验证通过，确认成功分支替换一次、异常回退分支仍保留。
CTM 1.0.2.31、LibNine 1.2.2 的目标类和方法已核对。

gc2.8 的 `test build` 通过，30 项 JUnit 测试无失败（新增 2 项 `ArchivePathIndexTest`、各 1 项 `ClasspathAssetIndexTest` / `DefaultResourceProbeTest`，以及 2 项覆盖域剪枝与大小写敏感后缀校验的 `DirectoryResourceIndexTest`，并扩充现有 `assertSameLookup` 校验 O(1) JAR URL 与原加载器一致）。
启动时间实测待替换 jar 后验证。

gc2.7 的 `test build` 通过，24 项 JUnit 测试无失败。另对真实原版 DefaultResourcePack
注入修复并执行正常开流、Windows JAR 路径校验异常、开流失败、缺失资源及路径校验失败：
正常和异常分支均已替换；包含 64 次并发调用的 69 次调用共查找资源 69 次。
启动时间收益尚未实测。

gc2.2 已核对原版和 OptiFine G5 补丁后的 `getResourceStream` 注入点与 SRG 映射。
gc2.2 已启动实测，但日志为 `complete=false`，主要索引优化未启用。
gc2.3 使用从实际游戏抓取的类路径和 Forge 原协议处理器离线复现为
665 个 jar、166648 条资源、`complete=true`。随后一次启动实测同样为 `complete=true`，
构建耗时 503ms；尚待纹理目检及 F3+T 资源重载验收。

## 安装与回退

gc2.29 升级：退出游戏，备份并移走旧星核 JAR，只安装 `StellarCore-1.5.22-gc2.29.jar`。单项回退时关闭对应开关并重启，不必清理缓存。未自动更改游戏目录。

gc2.14 包含 gc2.11 的 PNG 单次读取、gc2.12 的语言解析、gc2.13 的缓冲释放/缩容和 IC2 电量条修复。退出游戏后备份并移出旧星核包，再安装 `StellarCore-1.5.22-gc2.14.jar`。已有配置会在首次启动时生成上述 4 个默认开启的新开关；PNG 优化要求原 `ParallelTextureLoad=true`。单项回退设对应开关为 false 并重启；IC2 修复随 JAR 回退。

在游戏退出后操作。备份放到 `minecraft` 外，避免被模组或补丁加载器再次扫描。

gc2.9 升级：备份并移走 `StellarCore-1.5.22-gc2.8.jar`，安装 `StellarCore-1.5.22-gc2.9.jar`。
在 `config/stellar_core.cfg` 的 `general.bugfixes` 下添加（不依赖 `general.performance.ctm` 的开关）：

```text
ctm {
    B:MissingBloomLayerFallback=true
    S:TranslucentBloomTextures <
        moretcon:textures/blocks/bloom/blockgravitonium_bloom.png
        moretcon:textures/blocks/bloom/liquidgeodesium_flowing.png
        moretcon:textures/blocks/fluids/liquidgeodesium_flowing.png
        moretcon:textures/blocks/fluids/liquidgeodesium_still.png
     >
}
```

路径为完整纹理资源位置，不带 `.mcmeta`。关闭 `MissingBloomLayerFallback` 并重启可停用兼容；关闭 `TextureMetadataHandlerImprovements` 并重启可停用并行加载及缓存优化。完整回退时恢复原 JAR 和配置。

gc2.8 升级：备份并移走旧星核 `StellarCore-1.5.22-gc2.7.jar`，安装 `StellarCore-1.5.22-gc2.8.jar`。
`general.performance.forge.FastModAssetLookup` 默认开启，设为 `false` 重启即可回退归档配方路径预检。

gc2.7 升级：备份并移走旧星核 jar，安装 `StellarCore-1.5.22-gc2.7.jar`，配置不变。

gc2.6 升级：替换星核 jar，保留 `HUDFramebuffer=true` 与原 `HUDFPS`。
仅回退图标缓存时，将 `general.performance.ingameinfoxml.HUDFramebufferItemCache` 设为 false 后重启。
搭配 GCT-Core 的 `Enable IGI Duplicate Overlay Fix`，每行及附带图标只入队一次。

gc2.5 升级：备份并移走 gc2.4，安装 `StellarCore-1.5.22-gc2.5.jar`。
仅回退目录索引时，将 `general.performance.vanilla.DirectoryResourcePackIndex` 设为 false 后重启。
诊断参数 `-Dstellarcore.verifyDirectoryResourceIndex=true` 会逐次比对原文件查询并返回原结果，
只用于兼容性检查；性能测试应移除该参数。

gc2.3 升级 gc2.4：备份并移出旧 gc2.3 jar，安装 gc2.4 jar，配置不变。
本次与 GCTCore 的 GeckoLib 骨架索引、NuclearCraft 资源合并优化组合测试。

从已经部署的 gc2.2 升级到 gc2.3 时，只备份并移走 `StellarCore-1.5.22-gc2.2.jar`，
安装 `StellarCore-1.5.22-gc2.3.jar`。GCT 和配置无需再次改动，仍由现有
`ResourceExistStateCache` 开关控制。回退时恢复此前备份的 jar。

以下为从原始 1.5.22 首次迁移的步骤：

1. 备份 `mods/StellarCore-1.5.22.jar`、`mods/GCT-Core-1.0.42.jar`、
   `bansoukou/StellarCore-1.5.22.jar`、`config/GCTCore/GCTMixin.cfg` 和 `config/stellar_core.cfg`。
2. 将旧 mods 星核包移出实例，放入 `StellarCore-1.5.22-gc2.3.jar`，
   同时替换本批清理星核 mixin 后的 `GCT-Core-1.0.42.jar`。
3. 将旧 bansoukou 星核包移出实例；其中的类覆盖已迁入源码。
4. 清理 `GCTMixin.cfg` 的旧 `Freeze StellarCore Quad Pools After Load` 配置项，
   以及 `stellar_core.cfg` 中上述两个无效配置项。
5. 在星核 `general.performance.forge` 下使用 `B:FreezeQuadPoolsAfterLoad=true`，
   保留现有 HUD 维度黑名单和其他配置。

本批 GCT-Core 已移除星核 mixin、注册项、辅助类、旧开关和编译桩。
若仅更换星核而继续使用未清理的旧 GCT-Core，则须将旧冻结开关设为 `false`。

回退时移走新星核 jar，并恢复以上 5 个备份文件。

## 验证启动收益

2026-11-15 的 gc2.5 首轮诊断 `Fsla8o1gQa`：同一资源目录构建一次，9462 条目录/文件记录，
耗时 99ms；487141 次查询与原 isFile/exists 比对，0 差异。
随后 `lNbRPF6u6Z` 已确认诊断关闭，目录构建 89ms，MOD_LOAD 为 195.924s。
Cleanroom 的 RELOAD_BLOCKS + RELOAD_ITEMS + RELOAD_BAKING 合计 39.407s，
此前 gc2.4 的 `zAnlNZmvfv` 同边界为 46.772s；主线程两个目录包查询采样合计 4.268s → 1.340s。
两轮之间还关闭了 Windows 上的 FoamFix Linux 链接补丁；这是单轮观测，不能将全部阶段差值归因于目录索引。
诊断版与性能版的 POSTINIT 也相差 9.812s，与模型目录查询分属不同阶段。
F3+T 游戏内重载和同条件多轮对照尚待完成，不能宣称已得到稳定节省时间。

在相同 Java、启动参数、模组和资源包下比较旧版与维护版，各采样至少 3 次。
检查主菜单、HUD 黑名单维度和 F3+T 资源重载后的纹理，再对比相同阶段的 Spark 数据。
原采样 `https://spark.lucko.me/HOlEFs9rzM` 的 MOD_LOAD 为 253.643 秒，
并非完整启动时间；不同线程的采样耗时不能直接相加作为节省时间。

gc2.1 对照采样为 `https://spark.lucko.me/aO5IN27fJI`，覆盖 255.408 秒。
gc2.2 实测 `https://spark.lucko.me/rCuiutU5yF` 覆盖 252.040 秒，
但索引回退，不能把比 gc2.1 少的 3.368 秒归因于索引收益。
gc2.3 实测 `https://spark.lucko.me/4x5K9doQpO` 覆盖 256.462 秒。
默认资源包查询的 Client thread 采样耗时从 9.760 降到 4.700 秒，
主资源重载从 35.496 降到 31.632 秒；其他初始化阶段变慢，整段采样没有缩短。
两轮之间另有 GCT jar 与配置修改，因此不是严格的单变量对照。
日志 `StellarCore-ClasspathAssetIndex` 输出资源数、jar 数、构建时间和 `complete`；
gc2.3 另列出 `fallbackSources`。只有已覆盖全部来源且确认资源不存在时才跳过原查询。
