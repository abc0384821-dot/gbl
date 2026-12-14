# 第三方组件与许可证

GBL 启动器本体以 GNU GPL v3.0（GPL-3.0-or-later）授权（见 `LICENSE`，版权与第三方声明见 `NOTICE`）。1.6 及更早的旧版本曾以 MIT 发布，已发出的副本其授权不追溯改变；自本变更起的版本一律 GPLv3。

本文档逐个列出随 GBL 分发、或与 GBL 交互的第三方组件，写明：许可证全称、分发形态、该许可证要求的义务、我们的履行现状、对应源码地址。**本文档本身随发布包一起发给用户**（`GBL/licenses/THIRD_PARTY_LICENSES.md`），不是只在仓库里存在。

- 适用版本：GBL **1.6 / 1.6.1**（Windows x86_64，便携完整包 `*-portable.zip` 与增量更新包 `*-update.zip`）
- 阅读顺序建议：第二节（唯一会"传染"我们许可证选择的组件）→ 第三节总表 → 按需看第四节的逐项明细
- 第七节是**尚未履行完的义务与待办**，如实列出，不做粉饰

---

## 一、本项目自身

| 项 | 内容 |
|---|---|
| 作品名称 | GBL Minecraft Launcher |
| 版权 | Copyright (C) 2026 abc0384821-dot and GBL contributors |
| 许可证 | GNU General Public License v3.0 or later（**GPL-3.0-or-later**） |
| 许可证全文 | 仓库根目录 `LICENSE`（GNU GPL v3 官方英文全文，35,149 字节，SHA256 `3972dc9744f6499f0f9b2dbf76696f2ae7ad8af9b23dde66d6af86c9dfb36986`） |
| 担保 | **无任何担保。** 本程序按"现状"提供，不提供适销性、特定用途适用性的默示担保；详见 `LICENSE` 第 15、16 条 |
| 对应源码（GitHub） | https://github.com/abc0384821-dot/gbl |
| 对应源码（Gitee） | https://gitee.com/abc0384821-dot/gbl |
| 源码提供方式 | **每次发布二进制，同一版本的完整对应源码在该两个仓库的对应 tag / release 同时提供**；如需任一已发布二进制对应的源码归档，可从上述仓库的 release 页面取得 |
| 修改与再分发 | 允许。须遵守 GPLv3：分发时附本许可证全文、保留本声明与 `NOTICE`、并在修改过的文件上显著说明"你改过"及修改日期 |

### 许可证变更说明（重要）

| 版本 | 许可证 |
|---|---|
| ≤ 1.6 之前的旧版本 | 曾以 MIT 发布 |
| **≥ 1.6（本版起）** | **GNU GPL v3.0 or later** |

变更原因：GBL 的 3D 皮肤预览与"未列出特殊版本"清单移植了 HMCL（GPLv3）的代码，为合法保留这部分代码，整体许可证改为 GPLv3。**已发出的旧版本副本，其授权不因本次变更而追溯改变**；本次变更之后的版本一律 GPLv3，不存在"两边都算"的情况。

---

## 二、移植自 HMCL 的代码（唯一的 copyleft 传染项，必须保留版权声明）

**HMCL** = Hello Minecraft! Launcher，上游仓库 https://github.com/HMCL-dev/HMCL ，官网 https://hmcl.huangyuhui.net 。

- HMCL 的许可证：**GNU GPL v3.0**，并依 GPLv3 **第 7 条**声明了以下两项附加条款（上游原文意译）：
  1. 分发该程序的修改版本时，**必须以合理方式更改软件名称或版本号**，以示与原始版本不同（GPLv3 §7(c)）；
  2. **不得移除**该程序所显示的**版权声明**（GPLv3 §7(b)）。
- HMCL 的版权归 HMCL 作者与贡献者所有（Copyright (C) Hello Minecraft! Launcher contributors）。

### 2.1 逐文件清单

GBL 中移植自 HMCL 的位置如下，**每个文件头部都带有【第三方代码声明】注释块**，与本节内容一致：

| # | 文件 | 移植内容 |
|---|---|---|
| 1 | `src/main/java/com/mclauncher/SkinCube.java` | 逐行移植 HMCL `org.jackhuang.hmcl.ui.skin.SkinCube`：按"盒子展开图"推导贴图坐标的算法、写死的面索引、8 顶点 / 14 贴图点 / 12 三角形的网格 |
| 2 | `src/main/java/com/mclauncher/SkinMultiCubes.java` | 逐行移植 HMCL `org.jackhuang.hmcl.ui.skin.SkinMultipleCubes`（第二图层"外壳"按不透明像素摆小方块） |
| 3 | `src/main/java/com/mclauncher/Skin3D.java` | 移植 HMCL `SkinCanvas`：六个部位（头/身/左右臂/左右腿）的贴图区起点、尺寸、缩放系数逐字照抄；`createPlayerModel()` 的部位组装顺序与偏移量；`enableRotation(0.5)` 的拖拽数学；`SkinHelper.x32Tox64` 的六面镜像 |
| 4 | `src/main/java/com/mclauncher/Skin2D.java` | 2D 皮肤分区表坐标抄自 HMCL `SkinCanvas` |
| 5 | `src/main/java/com/mclauncher/SkinRender.java` | 抄自 HMCL `NormalizedSkin.isSlim()` 的四区域透明检测与纯黑兜底 |
| 6 | `src/main/java/com/mclauncher/ui/FloatScrollBarSkin.java` | 滚动条观感与交互公式参照 HMCL `FloatScrollBarSkin` |
| 7 | `src/main/java/com/mclauncher/UnlistedVersions.java` | 205 条"未列出特殊版本"清单原样搬自 HMCL 仓库 `HMCLCore/src/main/resources/assets/game/unlisted-versions.json` |
| 8 | `src/main/resources/com/mclauncher/theme.css` | 滚动条观感一段参照 HMCL `root.css`（文件头有声明块） |

### 2.2 我们如何满足 HMCL 的两项附加条款

| HMCL 的附加条款 | 我们的做法 | 状态 |
|---|---|---|
| §7(c) 分发修改版须改名以示区别 | 程序名 **GBL**（≠ HMCL）、版本号 **1.6.1**（≠ HMCL 版本号）、包名 `com.mclauncher`（≠ `org.jackhuang.hmcl`）、界面品牌与图标均为自绘 | **已满足** |
| §7(b) 不得移除版权声明 | 上述 8 个文件头部保留【第三方代码声明】；`NOTICE` 第二节与本文档第二节再次声明；**任何人不许删这两处声明** | **已满足** |

### 2.3 边界说明（避免误解）

- **这 8 处之外的 GBL 代码为独立实现**，不来自 HMCL。参考 HMCL 的"行为结论"（例如镜像改写规则、G1GC 参数口径、Java 版本选择策略）属于对事实与方法的使用，不构成代码复制，已在对应源码注释中注明出处。
- GBL 与 HMCL **无隶属关系**，不以 HMCL 名义分发，不声称获得 HMCL 或其作者的背书，也不代表 HMCL 对本项目的任何认可。
- 因为移植了 GPLv3 代码，**GBL 整体以 GPLv3 分发**——这是本文档里唯一一个"我们的许可证选择被它决定"的组件。

---

## 三、第三方组件总表（一览）

| # | 组件 | 版本 | 许可证（全称） | 分发形态 | 义务是否已履行 | 详见 |
|---|---|---|---|---|---|---|
| 1 | **HMCL**（移植代码） | 上游 main 分支（以本仓库内实际拉取的版本为准） | **GPL-3.0** + 依 §7 的两项附加条款 | 源码内嵌（8 个文件/片段） | 已履行（整体改 GPLv3 + 保留声明 + 改名） | §二 |
| 2 | **JavaFX**（base / graphics / controls） | 21（win） | **GPL-2.0-with-classpath-exception** | 随包内置：`app/javafx-*-21-win.jar`（含 54 个 native DLL）+ 链接进 `runtime/lib/modules` | 部分（见 §4.1 三条义务） | §4.1 |
| 3 | **JDK 运行时** | Microsoft Build of OpenJDK **25.0.3+9-LTS** | **GPL-2.0-with-classpath-exception** | 随包内置：`runtime/`（jpackage app-image，76.4 MB `lib/modules`） | 部分（`legal/` 齐全，源码要约待补） | §4.2 |
| 4 | **游戏 JRE** | 同上（39 模块 jlink，含 `java.se`，**不含** JavaFX） | **GPL-2.0-with-classpath-exception** | 随包内置：`core/jre/`（41.3 MB `lib/modules`） | 同上 | §4.2 |
| 5 | **TwelveMonkeys ImageIO**（6 个 jar） | 3.12.0 | **BSD-3-Clause** | 随包内置，但以 **395 个 class 并入** `app/mc-launcher.jar`（不带独立 jar） | **否**（§2 署名义务未满足，见 §7 B-2） | §4.3 |
| 6 | **Terracotta**（陶瓦联机） | 0.4.2（windows-x86_64） | **AGPL-3.0-or-later，附例外** | 随包内置：`core/engines/terracotta/terracotta-0.4.2-windows-x86_64.exe` + `VCRUNTIME140.DLL` | 部分（例外成立性待比对，见 §7 B-3） | §4.4 |
| 7 | **EasyTier** | **v2.5.0-terracotta.2** | **Apache-2.0** | **间接随包内置**：内嵌在 Terracotta 的 exe 内，运行时自解压 | **否**（§4(a)/§4(d) 待补，见 §7 B-1） | §4.5 |
| 8 | **VCRUNTIME140.DLL** | MSVC 14.x 运行时 | **Microsoft 可再分发条款**（非开源） | 随包内置（97,656 字节） | 无需额外动作 | §4.6 |
| 9 | **TIFF 解码** | — | 无第三方（JDK 自带 `java.desktop` 的 ImageIO TIFF reader） | 随 `runtime/` 分发 | 随 JDK | §4.7 |

---

## 四、逐项明细

### 4.1 JavaFX 21（OpenJFX）

| 项 | 内容 |
|---|---|
| 组件 | `javafx-base` / `javafx-graphics` / `javafx-controls` |
| 版本 | 21（Windows x86_64 构建） |
| 文件 | `app/javafx-base-21-win.jar`（754,314 B）、`app/javafx-controls-21-win.jar`（2,585,101 B）、`app/javafx-graphics-21-win.jar`（5,918,786 B） |
| 许可证 | **GPL-2.0-with-classpath-exception**（GNU GPL v2 + Classpath Exception） |
| 上游 | https://openjfx.io ｜ 源码 https://github.com/openjdk/jfx |
| 修改情况 | **未修改。** 三个 jar 的 SHA1 与 Maven Central 官方 `org.openjfx:*-win:21` 产物**逐字节一致**：`javafx-base` = `a7e334fbb619859e1010cad06ddcf16e774c87a0`、`javafx-controls` = `76e295d84578a3d9688e092aae3f2ff1cf3e83a9`、`javafx-graphics` = `8083d97ea236079c82cf8e3463b62990340346d4` |
| 分发形态 | ①`app/*.jar` 以独立 jar 随包（供 module-path 解析）；②同时被 jlink 链接进 `runtime/lib/modules`（`runtime/release` 的 `MODULES` 里可见 `javafx.base javafx.graphics javafx.controls`）；③native 库以 54 个 DLL 的形式**内嵌在这三个 jar 里**，运行时由 JavaFX 自行解出 |

#### GPLv2 §5 要求的三条义务，逐条对照

| 义务 | 要求 | 现状 | 待办 |
|---|---|---|---|
| ① 附许可证全文 + CE 声明 | 分发 GPLv2 程序须让接收者拿到许可证副本；CE 的例外文本也须一并给出 | **部分满足**：包内 `runtime/legal/java.base/` 有 GPLv2 全文（`LICENSE`）与 `ASSEMBLY_EXCEPTION`、`ADDITIONAL_LICENSE_INFO`（CE 文本），但那是 **JDK 模块**的 legal 目录，**没有 JavaFX 自己的版权声明与 CE 说明** | 包内补 `licenses/JavaFX-GPLv2-classpath-exception.txt`（含 OpenJFX 版权行 + CE 全文） |
| ② 提供对应源码或三年有效书面要约 | GPLv2 §3 | **未满足**：包内没有任何源码要约或源码地址 | 在 `licenses/` 与本文档写明 `https://github.com/openjdk/jfx`（tag `jfx21`）与 `https://openjdk.org/`，并声明"三年内可依请求提供" |
| ③ 保留版权声明 | 不得删除版权声明 | **未满足**：jar 内 `META-INF/` 只有 `MANIFEST.MF`，无 `LICENSE`/版权行（上游 Maven 产物本身也不带，需我们自己补） | 同上 ① |

#### Classpath Exception 到底覆盖什么（说清楚，避免误解）

- **CE 覆盖"以未修改的 jar 随应用分发"。** CE 允许把 GPLv2 的库与其它代码"静态或动态链接"而不要求其它代码也 GPL——这正是 OpenJFX 官方推荐的用法。
- **CE 覆盖 jlink 拼装。** `runtime/lib/modules` 把 `java.base` 等 JDK 模块、`javafx.*` 模块与 `com.mclauncher` 拼进同一个镜像，法律性质仍是"GPLv2+CE 的库 + 我们的模块"的链接产物，CE 明确允许，**不传染 GBL 自身代码**。
- **但 CE 只解决"传染"，不等于免除上面的三条义务。** 这两个镜像（`runtime/` 与 `app/` 里的 jar）都是 GPLv2 程序的再分发，义务照旧。
- **唯一的红线**：不得修改 JavaFX/JDK 的 class 后仍当官方版分发。我们三个 jar 与官方逐字节一致、模块是 jlink 产物，**未越线**。

### 4.2 JDK 运行时（`runtime/`）与游戏 JRE（`core/jre/`）

| 项 | `runtime/`（启动器自身运行时） | `core/jre/`（启动游戏用的 JRE） |
|---|---|---|
| 来源 | **Microsoft Build of OpenJDK 25.0.3+9-LTS** | 同一 JDK 的 jlink 裁剪镜像 |
| 构建方式 | `jpackage` 生成的 app-image（应用类被链进 `lib/modules`） | 39 个模块的 jlink 镜像，**含 `java.se`、不含 JavaFX** |
| 体积 | `lib/modules` 76.4 MB | `lib/modules` 41.3 MB |
| 许可证 | **GPL-2.0-with-classpath-exception** | 同左 |
| 许可证文本 | `runtime/legal/java.*/` 下 `LICENSE` + `ASSEMBLY_EXCEPTION` + `ADDITIONAL_LICENSE_INFO` 齐全（7 个模块目录） | `core/jre/legal/` 下 **39 个模块目录**齐全 |
| 修改情况 | 未修改（jlink/jpackage 正常产物） | 未修改 |

**这不是 Oracle JDK，这一点很关键：**

- 依据：构建脚本写死 `JDK = C:\Program Files\Microsoft\jdk-25.0.3.9-hotspot`；该 JDK 的 `release` 原文 `IMPLEMENTOR="Microsoft"`、`IMPLEMENTOR_VERSION="Microsoft-13877124"`、`JAVA_RUNTIME_VERSION="25.0.3+9-LTS"`、`JAVA_VERSION_DATE="2026-04-21"`；`core/jre/bin/` 内带 `msvcp140.dll` / `vcruntime140_1.dll`（Microsoft 构建的特征）。
- `runtime/legal/java.base/ADDITIONAL_LICENSE_INFO` 里出现 "Oracle America, Inc." 是**上游 OpenJDK 的公共法律文本**，所有 OpenJDK 构建（含 Microsoft 的）都原样带着，**不代表这是 Oracle JDK 二进制**。
- **影响**：Microsoft Build of OpenJDK 是 GPLv2+CE，**可自由再分发**；Oracle JDK 17+ 的二进制走 NFTC（Oracle No-Fee Terms and Conditions），再分发要另按 Oracle 条款。**本项目不使用 Oracle JDK，也不打算换回去。**

**已知缺陷（待修，见 §7 B-4）**：`runtime/release` 与 `core/jre/release` 被裁成只剩 `JAVA_VERSION` 与 `MODULES` 两行，`IMPLEMENTOR`、`JAVA_VERSION_DATE`、`JAVA_RUNTIME_VERSION` 全部丢失。GPL 再分发场景下应保留这些字段，以便任何人能确认"分发的是谁的 GPL 二进制"。

### 4.3 TwelveMonkeys ImageIO（WebP 解码）

| 项 | 内容 |
|---|---|
| 组件（6 个 jar，约 558 KB） | `com.twelvemonkeys.imageio:imageio-webp:3.12.0`、`imageio-core:3.12.0`、`imageio-metadata:3.12.0`、`com.twelvemonkeys.common:common-lang:3.12.0`、`common-io:3.12.0`、`common-image:3.12.0` |
| 版本 | 3.12.0 |
| 许可证 | **BSD-3-Clause**（Copyright (c) 2008-2024, Harald Kuhr） |
| 上游 | https://github.com/haraldk/TwelveMonkeys |
| 用途 | JavaFX 21 内置解码器不认 WebP；GBL 通过 `ImageIO` 用这套 reader 解 WebP（封面图标与自定义壁纸两条路都用它）。纯 Java，不含 native 库 |
| 分发形态 | **不随包带独立 jar**：395 个 `.class` 被并入 `app/mc-launcher.jar` 的 `com/twelvemonkeys/**`；`META-INF/services/javax.imageio.spi.ImageReaderSpi` 未搬，改由 `CoverCodecs` 在运行时手工 `registerServiceProvider` 注册 |
| 修改情况 | **0 修改。** 395 个 class 的 SHA256 与 `lib/` 下 6 个原始 jar 内同名 class **全部一致**（395/395 相同，0 新增，0 修改） |

#### BSD-3-Clause 的三条义务与现状

| 条款 | 要求 | 现状 |
|---|---|---|
| §1 源码再分发 | 保留版权声明、条件清单、免责声明 | 不适用（我们不分发其源码） |
| **§2 二进制再分发** | **须在文档和/或其它随附材料中复制版权声明、条件清单与免责声明** | **未满足**：`mc-launcher.jar` 内无 `META-INF/LICENSE`，包内也无本文档（1.6 包实测）→ 见 §7 B-2 |
| §3 不得用作者名义背书 | 未经许可不得用版权人/贡献者名义为衍生产品背书 | 已满足（未使用其名义） |

**BSD-3 没有源码提供义务，也不是 copyleft**，所以它对 GBL 的许可证选择没有影响；需要做的只有"把声明放进去"。

#### BSD 3-Clause License（全文）

```text
Copyright (c) 2008-2024, Harald Kuhr
All rights reserved.

Redistribution and use in source and binary forms, with or without
modification, are permitted provided that the following conditions are met:

1. Redistributions of source code must retain the above copyright notice, this
   list of conditions and the following disclaimer.

2. Redistributions in binary form must reproduce the above copyright notice,
   this list of conditions and the following disclaimer in the documentation
   and/or other materials provided with the distribution.

3. Neither the name of the copyright holder nor the names of its contributors
   may be used to endorse or promote products derived from this software
   without specific prior written permission.

THIS SOFTWARE IS PROVIDED BY THE COPYRIGHT HOLDERS AND CONTRIBUTORS "AS IS"
AND ANY EXPRESS OR IMPLIED WARRANTIES, INCLUDING, BUT NOT LIMITED TO, THE
IMPLIED WARRANTIES OF MERCHANTABILITY AND FITNESS FOR A PARTICULAR PURPOSE ARE
DISCLAIMED. IN NO EVENT SHALL THE COPYRIGHT HOLDER OR CONTRIBUTORS BE LIABLE
FOR ANY DIRECT, INDIRECT, INCIDENTAL, SPECIAL, EXEMPLARY, OR CONSEQUENTIAL
DAMAGES (INCLUDING, BUT NOT LIMITED TO, PROCUREMENT OF SUBSTITUTE GOODS OR
SERVICES; LOSS OF USE, DATA, OR PROFITS; OR BUSINESS INTERRUPTION) HOWEVER
CAUSED AND ON ANY THEORY OF LIABILITY, WHETHER IN CONTRACT, STRICT LIABILITY,
OR TORT (INCLUDING NEGLIGENCE OR OTHERWISE) ARISING IN ANY WAY OUT OF THE USE
OF THIS SOFTWARE, EVEN IF ADVISED OF THE POSSIBILITY OF SUCH DAMAGE.
```

### 4.4 Terracotta（陶瓦联机）

| 项 | 内容 |
|---|---|
| 组件 | `terracotta-0.4.2-windows-x86_64.exe`（9,402,880 B）+ `VCRUNTIME140.DLL`（97,656 B）+ `port.txt` + `.complete` |
| 版本 | 0.4.2（Windows x86_64） |
| 位置 | 完整包内 `GBL/core/engines/terracotta/`（老布局 `GBL/engines/terracotta/` 亦兼容）；增量更新包**不含**该组件 |
| 许可证 | **GNU Affero General Public License v3.0 or later（AGPL-3.0-or-later），附例外条款** |
| 上游 | https://github.com/burningtnt/Terracotta ｜ 发行页 `https://gitee.com/burningtnt/Terracotta/releases` ｜ 镜像 `https://cnb.cool/HMCL-Terracotta/Terracotta/-/releases` |
| SHA256 | exe `74c10568a7fea9c1d38cf8d2d4ca90baf1517f8e5a26c63d3349db70bc449796`；DLL `475ab98b7722e965bd38c8fa6ed23502309582ccf294ff1061cb290c7988f0d1` |

#### 上游的例外条款（原文意译，两条并列，满足任一条即可）

1. 如果你的程序**以打包方式包含本作品未经修改的二进制形式**，而**没有**静态或动态地链接到本作品 → 相应的行为**不会导致你的程序被 AGPL 覆盖**；
2. 或者你的程序**仅通过本作品提供的进程间通信接口（如 HTTP API）**与未经修改的本作品交互，且**在你的程序用户界面明显处标示了本作品的版权信息** → 同样**不会**被 AGPL 覆盖。

#### 我们怎么用它（据此主张例外成立）

| 事实 | 依据 |
|---|---|
| 随包分发的是**未修改**的官方二进制 | 完整包内即上游发行包中的 exe 与 DLL；构建/打包流程对这两个文件做 SHA256 双校验（`74c10568…` / `475ab98b…`），不做任何重打包、加壳、改壳、改签名 |
| **未做任何链接**（不静态、不动态） | GBL 以**独立子进程**方式启动该 exe，只通过它的 **HTTP API**（读取其写出的 `port.txt` / `%TEMP%/terracotta/terracotta.lock` 端口后访问本地接口）交互；Java 侧无 JNI、无 JNA、无 `System.loadLibrary`、无进程内共享内存 |
| 未修改其源码，也不内嵌其代码 | GBL 源码中不含 Terracotta 的 Rust 代码；`Terracotta` 仅以字符串、URL、SHA256 与进程参数形式出现 |

因此：**AGPL 的 copyleft 不延伸到 GBL 自身代码**，GBL 可以按 GPLv3（而非 AGPL）分发。

#### 我们仍需履行的 AGPL 义务

| 义务 | 现状 | 待办 |
|---|---|---|
| 附 AGPL-3.0 全文 | **未满足**：1.6 包内无 AGPL 文本 | §7 B-1：包内 `licenses/AGPL-3.0.txt` |
| 保留版权声明、告知用户这是 AGPL 软件 | **未满足**：联机页曾在 1.2.2 删掉过 license 脚注，目前界面无任何 Terracotta 版权行 | §7 B-5：恢复/新增界面版权行（同时满足例外第 2 条，双保险） |
| 提供对应源码或书面要约 | **未满足**：包内无源码地址 | §7 B-1：写入 `https://github.com/burningtnt/Terracotta`（tag `v0.4.2`） |

#### 待核事项（**决定例外是否继续成立**，§7 B-3）

上面两个 SHA256 是我们自己三处（构建脚本、打包脚本、Java 常量）固定下来的值，**尚未与上游 `v0.4.2` release 资产逐字节比对**。比对通过 → 例外成立（现状结论有效）；比对不通过（说明该 exe 被谁改过/重打包过）→ 例外立即失效，GBL 将构成 AGPL 衍生作品，必须整体按 AGPL-3.0 开源。**这一条必须在下一个发布版前完成并回填结论。**

### 4.5 EasyTier

| 项 | 内容 |
|---|---|
| 组件 | EasyTier（虚拟局域网组网实现，Terracotta 的网络层依赖） |
| 版本 | **v2.5.0-terracotta.2**（Terracotta 的 fork 构建，非上游原版） |
| 许可证 | **Apache-2.0** |
| 上游 | https://github.com/EasyTier/EasyTier |
| 分发形态 | **随包分发，但它是"间接"的**：EasyTier 的二进制被**内嵌在 Terracotta 的 exe 里**，由该 exe 在运行时自解压释放（exe 内可检出 `embedded-easytier`、`Releasing easytier to`、`Easytier: v2.5.0-terracotta.2`、`easytier-core.exe`、`easytier-cli.exe`、`7z` 等字符串）。因此**用户拿到 GBL 完整包时，同时也拿到了 EasyTier 的二进制** |
| 修改情况 | 相对上游 EasyTier 是**修改过的构建**（版本号带 `-terracotta.2` 后缀）。该修改由 Terracotta 项目完成，GBL 未再改动 |

#### Apache-2.0 §4 的四条义务

| 条款 | 要求 | 承担者与现状 |
|---|---|---|
| §4(a) | 向接收者提供 Apache-2.0 许可证副本 | **我们**：未满足 → §7 B-1 补 `licenses/Apache-2.0.txt` |
| §4(b) | 修改过的文件须带显著声明说明"你改过" | 主要由 **Terracotta** 承担（它 fork 并构建）；GBL 作为再次分发者在本文档如实写明"这是 Terracotta 的 fork 构建" |
| §4(c) | 保留所有版权、专利、商标、归属声明 | **我们**：随包无归属声明 → §7 B-1 补 EasyTier 版权行 |
| §4(d) | 若上游含 `NOTICE` 文件，须随附其内容 | **待核**（§7 B-6）：需确认 EasyTier v2.5.0 是否带 `NOTICE`；带则必须随包 |

Apache-2.0 **不是 copyleft**，对 GBL 的许可证选择没有影响，只需要把许可证副本与归属声明放进去。

### 4.6 VCRUNTIME140.DLL

| 项 | 内容 |
|---|---|
| 组件 | Microsoft Visual C++ 运行时库（x64） |
| 版本 | MSVC 14.x（随 Terracotta 发行包提供） |
| 许可证 | **Microsoft 可再分发条款**（专有软件，非开源） |
| 分发形态 | 随包内置 97,656 B，位于 `core/engines/terracotta/` |
| 说明 | 该文件是 Terracotta 官方发行包自带的一份，GBL 只做**原样转发**，不单独销售、不修改。只要分发方持有 Visual Studio / MSVC 的可再分发许可（构建 Terracotta 的 Rust MSVC 工具链即依赖该许可），随应用附带分发是被允许的 |

### 4.7 TIFF 解码（无第三方）

TIFF 由 JDK 自带 `java.desktop` 模块中的 ImageIO TIFF reader 处理，随 `runtime/` 一起分发，许可证随 JDK（GPL-2.0-with-classpath-exception），**不引入任何第三方组件**。

---

## 五、不计入本作品授权范围的素材

**这一节的作用：下列素材的版权不属于我们，因此它们也不在 GBL 的 GPLv3 授权范围内。** 任何人再分发 GBL 时，对这些素材需自行判断其可用性，不能因为"GBL 是 GPLv3"就认为它们也可自由使用。

| 素材 | 位置 | 权利归属 | 说明 |
|---|---|---|---|
| `steve.png`（920 B）、`alex.png`（958 B） | `mc-launcher.jar` 内 `skins/` | **Mojang / Microsoft 版权素材**（Minecraft 官方默认皮肤） | 仅作"未设置皮肤时的默认值"随包分发。**不在 GPLv3 授权范围内。** 计划在后续版本换成自绘皮肤 |
| `logo_24/32/64/256.png`、`app.ico` | `mc-launcher.jar` 内、`app/app.ico` | 本项目自绘 | 草方块造型属**概念借用**，未复制 Minecraft 任何素材文件；由本项目以 GPLv3 授权 |
| `loaders/*.png`（`forge` / `fabric` / `neoforge` / `quilt` / `optifine` / `cleanroom` / `legacyfabric` / `grass` / `chest` / `command` / `craft_table` / `april_fools`） | `mc-launcher.jar` 内 `com/mclauncher/loaders/` | **各加载器项目/其作者的商标与版权** | 仅用于"选择加载器"时**识别用途**，不表示任何隶属、合作或背书关系。**不在 GPLv3 授权范围内** |
| 用户自备的游戏文件（`assets/objects`、`versions/*/*.jar`、`libraries/`、存档、日志） | 用户目录 `.minecraft/` | Mojang / 用户本人 | GBL **不分发**这些文件（见 §6），它们由用户本机从官方渠道获取或由用户自己创建 |

---

## 六、仅运行时获取、不随包分发

下列组件**不出现在任何发布包内**（完整包与增量包均无），由 GBL 在用户机器上按需从上游获取，因此**不构成我们对其的分发**，我们也不对其承担分发方义务。列出是为了让用户知道"这些东西是运行时会下载的"。

| 组件 | 许可证 | 获取方式 | 说明 |
|---|---|---|---|
| **authlib-injector**（v1.2.8） | **AGPL-3.0** | 运行时从 GitHub Releases 下载（`https://github.com/yushijinhun/authlib-injector/releases`） | 作为 `-javaagent` 注入**游戏进程**（独立 JVM），GBL 自身不链接、不修改它。用户自行下载、自行接受其许可 |
| Minecraft 游戏本体与资源（`assets` / `versions` / `libraries`） | Mojang 最终用户许可协议 | 运行时从 `launchermeta.mojang.com`、`piston-meta.mojang.com`、`libraries.minecraft.net`、`resources.download.minecraft.net` 下载；镜像可用时改走 `bmclapi2.bangbang93.com` | GBL **不托管、不缓存、不再分发**任何 Minecraft 文件 |
| Modrinth / CurseForge | 各自服务条款（非开源许可证） | 运行时调用其 API / CDN | 内容（模组、整合包、资源包）版权归各自作者 |
| LittleSkin / CSL 皮肤站 | 各自服务条款 | 运行时调用其 API | 皮肤素材版权归上传者 |
| BMCLAPI | 服务条款 | 作为 Mojang 官方源的加速镜像 | 仅改写下载地址，不改变内容归属 |

---

## 七、义务履行状态与待办（如实列出）

| 编号 | 事项 | 涉及组件 | 影响 | 优先级 | 状态 |
|---|---|---|---|---|---|
| **B-1** | 发布包内新增 `GBL/licenses/` 目录：`THIRD_PARTY_LICENSES.md`（本文档）+ `GPL-3.0.txt` + `GPL-2.0-with-classpath-exception.txt` + `AGPL-3.0.txt` + `Apache-2.0.txt` + `BSD-3-Clause.txt` + `EasyTier-NOTICE.txt`（若上游有 NOTICE） | 全部 | 目前 1.6 包内**除 JDK 自带 `legal/` 外没有任何第三方许可证文本**，是最大的一处缺口 | P0 | **未完成** |
| **B-2** | `app/mc-launcher.jar` 内加 `META-INF/LICENSE`（TwelveMonkeys BSD-3 全文 + 版权行） | TwelveMonkeys | 直接违反 BSD-3 §2 | P0 | **未完成** |
| **B-3** | 将 `terracotta-0.4.2-windows-x86_64-pkg.tar.gz`（上游 v0.4.2 release 资产）与本包内 exe/DLL 做 SHA256 逐字节比对，**把结论回填本文档 §4.4** | Terracotta | 决定 AGPL 例外是否继续成立；不通过则 GBL 须整体改 AGPL | P0 | **未完成** |
| **B-4** | 恢复 `runtime/release`、`core/jre/release` 中的 `IMPLEMENTOR` / `IMPLEMENTOR_VERSION` / `JAVA_RUNTIME_VERSION` / `JAVA_VERSION_DATE` | JDK/JRE | GPL 再分发的溯源信息 | P1 | **未完成** |
| **B-5** | 在联机页恢复/新增 Terracotta 版权行（如"联机功能由 Terracotta 提供，AGPL-3.0"） | Terracotta | 同时满足例外第 2 条（双保险）与"告知用户"义务 | P1 | **未完成** |
| **B-6** | 确认 EasyTier v2.5.0 是否带 `NOTICE` 文件，带则随包 | EasyTier | Apache-2.0 §4(d) | P1 | **未完成** |
| **B-7** | 把 `skins/steve.png`、`skins/alex.png` 换成自绘皮肤 | Mojang 素材 | 消除唯一的 Mojang 素材随包风险 | P2 | **未完成** |
| **B-8** | 构建流程加一条"许可证检查"：包内缺 `licenses/` 或缺 `META-INF/LICENSE` 即拒绝打包 | 全部 | 防止义务再次被漏掉 | P1 | **未完成** |
| **B-9** | 官网增加"开源与第三方"页，App 内增加"关于 → 第三方许可"入口 | 全部 | 用户可发现性（不影响许可证义务本身） | P2 | **未完成** |

---

## 八、核对方式（1.6 / 1.6.1 实测）

下面每条结论都能用一条命令复核，全部只读，不会修改任何文件。命令在项目根目录执行（Windows 的 Git Bash 环境）。

```bash
# 1) 包内到底有哪些条目（1.6 完整包实测 424 条）
python -c "import zipfile;z=zipfile.ZipFile('1.6-portable.zip');print(len(z.namelist()))"

# 2) 包内是否含 Minecraft 文件（应为 0 条：assets/objects、versions、libraries、.minecraft）
python -c "import zipfile;z=zipfile.ZipFile('1.6-portable.zip');print([n for n in z.namelist() if any(k in n for k in ('assets/objects','/versions/','/libraries/','.minecraft'))])"

# 3) 增量更新包恰好 3 条（app/mc-launcher.jar、app/GBL.cfg、runtime/lib/modules）
python -c "import zipfile;print(zipfile.ZipFile('1.6-update.zip').namelist())"

# 4) JavaFX 三个 jar 是否与 Maven 官方逐字节一致（1.6 实测三个 SHA1 全部相同）
sha1sum target/dist/GBL/app/javafx-*-21-win.jar ~/.m2/repository/org/openjfx/*/21/*-win.jar

# 5) WebP 解码器 395 个 class 是否与 lib/ 下 6 个原始 jar 一致（实测 395/395 相同、0 修改）

# 6) Terracotta exe 里是否内嵌 EasyTier（应命中 embedded-easytier / easytier-core.exe）
strings -a target/dist/GBL/core/engines/terracotta/terracotta-0.4.2-windows-x86_64.exe | grep -iE "easytier|embedded"

# 7) JDK 来源（应看到 IMPLEMENTOR="Microsoft"、JAVA_RUNTIME_VERSION="25.0.3+9-LTS"）
cat "/c/Program Files/Microsoft/jdk-25.0.3.9-hotspot/release" | head -6

# 8) 包内 JDK 的许可证文本是否齐全（runtime 7 个模块目录、core/jre 39 个模块目录）
ls target/dist/GBL/runtime/legal/ | wc -l ; ls target/dist/GBL/core/jre/legal/ | wc -l
```

1.6 实测的关键数字（1.6.1 打包后应用同一组命令复核）：

| 指标 | 1.6 实测值 |
|---|---|
| `1.6-portable.zip` 条目数 | 424 |
| `1.6-portable.zip` 大小 | 100,460,735 字节 |
| `1.6-update.zip` 条目数 | 3 |
| 包内 Minecraft 文件条目数 | 0 |
| JavaFX jar 与官方 SHA1 一致数 | 3 / 3 |
| WebP class 与原始 jar 一致数 | 395 / 395（0 修改） |
| `runtime/lib/modules` | 76,420,351 字节 |
| `core/jre/lib/modules` | 41,272,668 字节 |

---

## 九、从源码构建 GBL

- 第三方依赖由 `pom.xml` 声明：`org.openjfx:javafx-{controls,base,graphics}:21`（含 `win`/`mac`/`linux` classifier）与 `com.twelvemonkeys.*:3.12.0` 共 6 个构件。
- `lib/` 下的 6 个 TwelveMonkeys jar 与随包发布的二进制是**同一份**；构建脚本把它们的 `.class` 打进 `com.mclauncher` 模块 jar，因此运行时不需要额外的 `--module-path`。
- JavaFX 必须走 module-path（见 `module-info.java`），classpath 启动会报"缺少 JavaFX 运行时组件"。
- 若你重新分发自行构建的版本：**它同样受 GPLv3 约束**，须附 `LICENSE` 全文、保留 `NOTICE` 与本文件、并在修改过的文件上注明修改内容与日期；同时仍需履行 §4 中各第三方组件的义务（尤其 §4.1 的三条与 §4.4 的 AGPL 声明）。

---

**文档版本**：对应 GBL 1.6 / 1.6.1
**最后更新**：2026-12-14
**问题反馈**：https://github.com/abc0384821-dot/gbl/issues
