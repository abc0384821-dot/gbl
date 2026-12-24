<div align="center">
    <img src="src/main/deploy/app.png" alt="GBL Launcher" width="96" />
</div>

<h1 align="center">GBL — Grass Block Launcher</h1>

<p align="center"><b>GBL</b> = <b>Grass Block Launcher</b></p>

<div align="center">

[![GitHub](https://img.shields.io/badge/GitHub-abc0384821--dot%2Fgbl-blue?style=flat-square&logo=github)](https://github.com/abc0384821-dot/gbl)
[![Gitee](https://img.shields.io/badge/Gitee-abc0384821--dot%2Fgbl-c71d23?style=flat-square&logo=gitee)](https://gitee.com/abc0384821-dot/gbl)
[![Website](https://img.shields.io/badge/website-gbl--website.pages.dev-2ea44f?style=flat-square)](https://gbl-website.pages.dev/)
[![Version](https://img.shields.io/badge/version-1.7.7-orange?style=flat-square)](https://github.com/abc0384821-dot/gbl/releases)
[![License](https://img.shields.io/badge/license-GPL--3.0-blue?style=flat-square)](LICENSE)

</div>

---

**GBL** stands for **Grass Block Launcher**: a Minecraft launcher with a hand-drawn JavaFX
interface, running on Java 21. Install the game, add loaders, manage mods and host a
multiplayer room — all from one window.

## Features

- **Game installation** — vanilla game files, assets and libraries in one pass, with mirrors
  and resumable downloads. It is ready to launch when the download finishes.
- **Loaders** — Fabric, Quilt, Legacy Fabric, Forge, NeoForge, OptiFine and Cleanroom. Each
  installation shows up in the version list on its own.
- **Mod management** — search, install, update, enable/disable and delete, with automatic
  dependency checks. Sources are Modrinth and CurseForge; `.mrpack` modpacks can be imported.
- **Accounts** — Microsoft login plus authlib-injector (LittleSkin and compatible) servers.
- **Skins** — local library, 3D preview, and a one-click return to the default skin.
- **Multiplayer** — built-in room service. The host opens a room and shares the invite code;
  friends enter the code and join the same world.
- **Everyday use** — light/dark theme follows the system, auto-update, single instance
  (a second launch focuses the existing window), start with Windows, tray icon.

## Download

| Channel | Link |
| --- | --- |
| Website | <https://gbl-website.pages.dev/> |
| Gitee Releases | <https://gitee.com/abc0384821-dot/gbl/releases> |
| GitHub Releases | <https://github.com/abc0384821-dot/gbl/releases> |

Two packages are published. The **portable build** ships its own Java runtime — unzip and
run. The **update package** is for machines that already have an older GBL installed.

## Build from source

You need JDK 21 (with `javac`, `jar` and `jpackage`) and Maven 3.9 or newer.

```bash
git clone https://github.com/abc0384821-dot/gbl.git
cd gbl
mvn -f pom.xml package
```

To run the interface straight from the sources:

```bash
mvn -f pom.xml javafx:run
```

To produce a self-contained app image that starts on double-click:

```bash
jpackage --type app-image --name GBL \
         --input target --main-jar mc-launcher.jar \
         --main-class com.mclauncher.LauncherApp \
         --icon src/main/deploy/app.ico
```

Line continuation is `^` in `cmd.exe` and a backslash in PowerShell or a POSIX shell — use
whichever your terminal expects. `src/main/deploy/` holds the window icon and
`authlib-injector.jar`; the build picks them up by relative path.

## Project layout

```
pom.xml                        Maven build; JavaFX goes through module-path
src/main/java/com/mclauncher/  core: launcher, downloads, loaders, mods, accounts, updates
  multiplayer/                 multiplayer: room service, invite codes, tunnel, probing
  ui/                          interface layer and custom-drawn controls
src/main/resources/            icons, skins, stylesheets (theme.css / popup-dark.css)
src/main/deploy/               packaging icon and authlib-injector
docs/                          architecture, requirements, class and sequence diagrams
```

## CurseForge API key

No key is stored in this repository. To use the CurseForge features, provide one in any of
these ways:

- environment variable `GBL_CF_API_KEY`
- local file `~/.gbl/curseforge.key`, containing the key on a single line
- paste it on the launcher's **Settings** page

Without a key the CurseForge features stay disabled; everything else keeps working.

## What this repository contains — and what it does not

Only GBL's own code lives here. There is no third-party launcher source and there are no API
keys or tokens of any kind.

The third-party multiplayer engine binary (terracotta) and the Java runtime are not part of
this repository; the packaging step downloads them and verifies their SHA256.

## Contributing

- **Bugs and feature requests** — open an issue on
  [GitHub Issues](https://github.com/abc0384821-dot/gbl/issues) or
  [Gitee Issues](https://gitee.com/abc0384821-dot/gbl/issues). Include the version number,
  your OS and the steps to reproduce.
- **Code changes** — fork the repository, then open a pull request that says what changed
  and why.
- More detail is in [CONTRIBUTING.md](CONTRIBUTING.md).

## License

This project is licensed under the [GNU GPL v3.0](LICENSE) (GPL-3.0-or-later). Copyright and
third-party notices are in [NOTICE](NOTICE); full license texts, copyright lines and upstream
source addresses for every third-party component are in
[THIRD_PARTY_LICENSES.md](THIRD_PARTY_LICENSES.md).

This program is free software: you can redistribute it and/or modify it under the terms of
the GNU General Public License as published by the Free Software Foundation, either version 3
of the License, or (at your option) any later version. It is distributed without any
warranty. If you distribute a modified version, keep the copyright notices and mark the
changed names or version numbers so it is distinguishable from the original.

Parts of the skin preview and scrollbar code are ported from
[HMCL](https://github.com/HMCL-dev/HMCL) (GPL-3.0, including its GPLv3 section 7 additional
terms); the per-file list is in `NOTICE`. GBL is not affiliated with or endorsed by HMCL.

Third-party components (JavaFX, authlib-injector, terracotta and others) ship under their own
licenses; see their release notes and `pom.xml` for details.

## Disclaimer

GBL is an unofficial launcher and is not affiliated with Mojang Studios or Microsoft.
Minecraft is a trademark of Mojang Studios — please play with a legitimate account.
