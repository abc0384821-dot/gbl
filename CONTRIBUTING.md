# 参与 GBL 开发

欢迎提 Issue、提 PR、改文档。下面是最少必要的信息，照着做能少很多来回。

## 环境

- JDK 27，要带 `javac`、`jar`、`jpackage`
- JavaFX 27.0.1 的三个 Windows jar（`javafx-base` / `javafx-graphics` / `javafx-controls`），放到 `target/libs/`
- 界面必须走 module-path（`module-info.java` 里已声明 `com.mclauncher`）
- 只要在 Windows 10/11 64 位上跑

## 构建与运行

```bash
# 编译（产物在 build/classes）
javac --release 25 -encoding UTF-8 -nowarn \
      --module-path "target/libs/javafx-base-27.0.1-win.jar;target/libs/javafx-controls-27.0.1-win.jar;target/libs/javafx-graphics-27.0.1-win.jar" \
      -d build/classes $(find src/main/java -name '*.java')

# 打 jar
jar --create --file build/mc-launcher.jar -C build/classes .

# 直接起界面（先把 src/main/resources 拷进 build/classes）
java --module-path "build/mc-launcher.jar;target/libs/javafx-base-27.0.1-win.jar;target/libs/javafx-controls-27.0.1-win.jar;target/libs/javafx-graphics-27.0.1-win.jar" \
     --enable-native-access=javafx.graphics,com.mclauncher \
     --module com.mclauncher/com.mclauncher.LauncherApp
```

发布用的整包由 JDK 27 的 `jpackage` 出，参数见仓库根 `README.md` 的「从源码构建」。
`pom.xml` 只作 IDE 依赖参考。

Windows 上中文显示成方块的话，确认编码参数是 `-Dfile.encoding=UTF-8`。

## 提 Issue

请带上这几样：

- GBL 版本号（设置页能看到）和操作系统
- 复现步骤：点了哪里、期望什么、实际什么
- 报错信息或日志片段
- 涉及模组、整合包时给出名字和版本

单个问题一个问题，别把几件事塞进同一个 Issue。

## 提 Pull Request

- 一个 PR 只做一件事，无关改动不要混进来。
- 提交前跑一遍上面「构建与运行」里的 `javac` 编译命令，确保能编过。
- 说明改了什么、为什么改、怎么验证的。界面改动附前后对比截图更好。
- 不要提交 `target/`、日志、密钥、第三方二进制。

## 代码风格

- Java 按 Google Java Style：4 空格缩进，行宽 100 左右，类名大驼峰，方法名小驼峰。
- 公开类和公开方法写 Javadoc，说清用途和边界条件。
- 命名要说人话，别用 `data`、`tmp`、`flag` 这种空词。
- 界面文案面向玩家：不上内部术语，不甩异常堆栈，告诉用户下一步该做什么。
- 加依赖前先想清楚，能不加就不加。

## 目录约定

- `src/main/java/com/mclauncher/`：业务逻辑；`ui/` 放界面层，`multiplayer/` 放联机，`turbo/` 放下载加速。
- `src/main/resources/com/mclauncher/`：样式表、图标、加载器资源。
- `src/main/deploy/`：打包用的图标和 authlib-injector。

## 安全

仓库里不允许出现任何 API Key、token 或个人绝对路径。CurseForge Key 一律从环境变量 `GBL_CF_API_KEY`、`~/.gbl/curseforge.key` 或设置页读取。

## 协议

提交的代码默认以 GNU GPL v3.0（GPL-3.0-or-later）授权发布；提交即表示你同意以该协议分发你的贡献。
