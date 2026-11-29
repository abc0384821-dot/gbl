# 第三方组件与许可证

GBL 启动器本体以 MIT 协议开源（见 `LICENSE`）。发布包里还带了下面这些第三方组件，
各自按自己的协议分发。完整包与更新包都不改动它们的任何字节。

## 1. JavaFX 21（打包进 runtime 与 app/）

- 组件：`javafx-base` / `javafx-graphics` / `javafx-controls`（含 Windows 原生库）
- 版本：21
- 协议：GPL v2 + Classpath Exception
- 来源：https://openjfx.io
- 说明：以独立 jar 形式随包分发，GBL 不修改其源码。

## 2. TwelveMonkeys ImageIO（WebP 解码）

- 组件（6 个 jar，共约 558 KB）：
  - `com.twelvemonkeys.imageio:imageio-webp:3.12.0`
  - `com.twelvemonkeys.imageio:imageio-core:3.12.0`
  - `com.twelvemonkeys.imageio:imageio-metadata:3.12.0`
  - `com.twelvemonkeys.common:common-lang:3.12.0`
  - `com.twelvemonkeys.common:common-io:3.12.0`
  - `com.twelvemonkeys.common:common-image:3.12.0`
- 协议：BSD 3-Clause
- 来源：https://github.com/haraldk/TwelveMonkeys
- 用途：JavaFX 21 的内置解码器不认 WebP，GBL 用这套 reader 通过 `ImageIO` 解 WebP
  （封面图标与自定义壁纸两条路都用它）。纯 Java 实现，不含 native 库。
- 分发形式：class 被打进 `com.mclauncher` 模块 jar（`app/mc-launcher.jar`），
  运行时不需要额外的 `--module-path`。

### BSD 3-Clause License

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

## 3. TIFF 解码

无需第三方组件：TIFF 由 JDK 自带的 `java.desktop` 模块中的 ImageIO TIFF reader 处理，
随 GBL 的 runtime 一起分发，协议随 JDK（GPL v2 + Classpath Exception）。

## 4. Terracotta 联机引擎（`vendor/engines/terracotta/`）

- 组件：`terracotta-0.4.2-windows-x86_64.exe` + `VCRUNTIME140.DLL`
- 协议：见上游项目说明；GBL 只做原样下发（不修改二进制），使用时按需解出到 `~/.gbl`。

## 5. EasyTier

联机功能底层用到的虚拟局域网实现，由 Terracotta 引擎调用。GBL 不修改其源码，
也不把它打进公开仓库。

---

如果你是从源码构建 GBL：以上第三方依赖由 `pom.xml` 声明，`lib/` 下的 6 个
TwelveMonkeys jar 是随包发布的同一份二进制，构建脚本会把它们的 class 打进模块 jar。
