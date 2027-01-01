<div align="center">
    <img src="src/main/deploy/app.png" alt="GBL 启动器" width="96" />
</div>

<h1 align="center">GBL 启动器</h1>

<p align="center"><b>GBL</b> = <b>Grass Block Launcher</b></p>

<div align="center">

[![GitHub](https://img.shields.io/badge/GitHub-abc0384821--dot%2Fgbl-blue?style=flat-square&logo=github)](https://github.com/abc0384821-dot/gbl)
[![Gitee](https://img.shields.io/badge/Gitee-abc0384821--dot%2Fgbl-c71d23?style=flat-square&logo=gitee)](https://gitee.com/abc0384821-dot/gbl)
[![官网](https://img.shields.io/badge/website-gbl--website.pages.dev-2ea44f?style=flat-square)](https://gbl-website.pages.dev/)
[![版本](https://img.shields.io/badge/version-1.8.6-orange?style=flat-square)](https://github.com/abc0384821-dot/gbl/releases)
[![开源协议](https://img.shields.io/badge/license-GPL--3.0-blue?style=flat-square)](LICENSE)

</div>

---

GBL（全称 **Grass Block Launcher**）是一款 Minecraft 启动器，界面用 JavaFX 27 自绘，跑在 Java 27 上（jpackage 打出的运行时）。装游戏、装加载器、管模组、开联机，都在一个窗口里做完。

## 功能

- **版本安装**：原版游戏、资源文件、库文件一键下载，支持镜像加速和断点续传，下完直接能进游戏。
- **加载器**：Fabric、Quilt、Legacy Fabric、Forge、NeoForge、OptiFine、Cleanroom 都能装，装完自动出现在版本列表里。
- **模组管理**：搜索、安装、更新、启停、删除，自动检查前置依赖。数据源是 Modrinth 和 CurseForge，也能导入 `.mrpack` 整合包。
- **版本隔离**：三档一档搞定 —— 隔离所有实例、隔离模组实例、不隔离实例。设置项是全局唯一真源，切完立即生效；隔离的实例用自己的运行目录，游戏里只看到该实例的存档和模组。「游戏管理」里的模组 / 存档 / 加载器跟着当前所选实例走。
- **账号**：微软正版登录，外置登录（LittleSkin、authlib-injector 服务器）。
- **皮肤**：本地皮肤库，3D 预览，随时换回默认皮肤。
- **联机**：内置房间服务，房主开房后拿到邀请码，朋友填码就进同一个世界。
- **显卡**：启动游戏自动切独显的开关。开＝启动时把游戏 Java 指到高性能 GPU、退出恢复原值；关＝撤掉之前写入的偏好，回到系统默认。没有独立显卡的电脑自动跳过。
- **界面**：大窗口和最大化下的动画不掉帧 —— 用 JavaFX 27 的原生扩展窗口，窗口圆角、阴影、边框缩放与最大化交给系统，标题栏仍是 GBL 自绘；系统不支持扩展窗口时自动回退到透明圆角窗。
- **日常使用**：深浅色主题跟随系统、自定义壁纸、高清窗口与任务栏图标、下载中心与自动下载源、自动更新、单实例（重复启动只把已有窗口拉到前面）、开机自启、托盘常驻。

## 下载

- 官网：<https://gbl-website.pages.dev/>
- Gitee Releases：<https://gitee.com/abc0384821-dot/gbl/releases>
- GitHub Releases：<https://github.com/abc0384821-dot/gbl/releases>

官网提供便携包和更新包两种。便携包自带 Java 运行时，解压就能用；更新包给已经装过旧版的人。

## 从源码构建

需要 JDK 27（含 `javac`、`jar`、`jpackage`）和 JavaFX 27.0.1 的三个 Windows jar：
`javafx-base-27.0.1-win.jar`、`javafx-graphics-27.0.1-win.jar`、`javafx-controls-27.0.1-win.jar`，
统一放到 `target/libs/`。界面走 module-path，`module-info.java` 里已经声明模块 `com.mclauncher`。

先编译（`--release 25` 是 JavaFX 27.0.1 的 class 版本要求）：

```bash
javac --release 25 -encoding UTF-8 -nowarn \
      --module-path "target/libs/javafx-base-27.0.1-win.jar;target/libs/javafx-controls-27.0.1-win.jar;target/libs/javafx-graphics-27.0.1-win.jar" \
      -d build/classes $(find src/main/java -name '*.java')
```

再打 jar：

```bash
jar --create --file build/mc-launcher.jar -C build/classes .
```

想直接看界面，把 `src/main/resources` 一并拷进 `build/classes`，然后挂 module-path 起：

```bash
java --module-path "build/mc-launcher.jar;target/libs/javafx-base-27.0.1-win.jar;target/libs/javafx-controls-27.0.1-win.jar;target/libs/javafx-graphics-27.0.1-win.jar" \
     --enable-native-access=javafx.graphics,com.mclauncher \
     --module com.mclauncher/com.mclauncher.LauncherApp
```

要一个双击即开、自带 Java 27 运行时的包，用 JDK 27 的 `jpackage`（`--input` 目录里放 `mc-launcher.jar`
和那三个 JavaFX jar，同一目录也当 `--module-path`）：

```bash
jpackage --type app-image --name GBL --app-version 1.8.6 \
         --icon src/main/deploy/app.ico \
         --input build/app-input --module-path build/app-input \
         --module com.mclauncher/com.mclauncher.LauncherApp \
         --java-options -Dfile.encoding=UTF-8 \
         --java-options --enable-native-access=javafx.graphics,com.mclauncher \
         --dest build/dist
```

Windows 的 cmd 里续行符是 `^`，PowerShell 和 shell 里是反斜杠，按自己用的终端换一下就行。
`pom.xml` 只留给 IDE 认依赖（`javafx.version` 与 `maven.compiler.release` 和上面一致），命令行构建以这三步为准。
`src/main/deploy/` 里放着窗口图标（`app.ico` / `app.png`）和 `authlib-injector.jar`，打包和外置登录时按相对路径取。

## 项目结构

```
pom.xml                             IDE 依赖参考（命令行构建用 JDK 27 的 javac / jar / jpackage）
src/main/java/com/mclauncher/       主程序：启动、下载、加载器、模组、账号、更新、版本隔离
  multiplayer/                      联机：房间服务、邀请码、隧道、网络探测
  turbo/                            下载加速：分段并发与校验
  ui/                               界面层与自绘控件
src/main/resources/com/mclauncher/  样式表（theme.css / popup-dark.css）、图标与加载器资源
src/main/deploy/                    打包用图标与 authlib-injector
docs/                               架构、需求、类图与时序图
```

## CurseForge API Key

仓库里不放任何 key。要用 CurseForge 相关功能，按下面任一种方式给：

- 环境变量 `GBL_CF_API_KEY`
- 本机文件 `~/.gbl/curseforge.key`，内容就是一行 key
- 启动器「设置」页里粘贴

三种都没有时，CurseForge 相关功能不可用，其它功能照常。

## 仓库里有什么，没有什么

这里只有 GBL 自己的代码。没有第三方启动器的源码，也没有任何 API Key 或 token。

联机引擎的第三方二进制（terracotta）和 Java 运行时不在仓库里，发布打包时会下载并按 SHA256 校验。

## 参与贡献

- 报 Bug、提需求：到 [GitHub Issues](https://github.com/abc0384821-dot/gbl/issues) 或 [Gitee Issues](https://gitee.com/abc0384821-dot/gbl/issues)，写清版本号、操作系统、复现步骤。
- 改代码：Fork 之后提 Pull Request，说明改了哪儿、为什么改。
- 更多细节看 [CONTRIBUTING.md](CONTRIBUTING.md)。

## 开源协议

本项目以 [GNU GPL v3.0](LICENSE)（GPL-3.0-or-later）授权。版权与第三方声明见 [NOTICE](NOTICE)，
各类第三方组件的许可证全文、版权行与对应源码地址见 [THIRD_PARTY_LICENSES.md](THIRD_PARTY_LICENSES.md)。

本程序是自由软件：你可以依据自由软件基金会发布的 GPLv3（或你选择的任何更新版本）重新分发和/或修改它；
发布时不提供任何担保。分发修改版时须保留版权声明，并以合理方式更改名称或版本号以与原版区分。

部分皮肤预览与滚动条代码移植自 [HMCL](https://github.com/HMCL-dev/HMCL)（GPL-3.0，含其 GPLv3 §7 附加条款），
逐文件清单见 `NOTICE`。GBL 与 HMCL 无隶属或背书关系。

第三方组件（JavaFX、authlib-injector、terracotta 等）各按自己原有的协议发布，详见各自的发行说明和 `pom.xml`。

## 说明

GBL 是非官方启动器，和 Mojang Studios、Microsoft 没有关系。Minecraft 是 Mojang Studios 的商标，请用正版账号登录游戏。
