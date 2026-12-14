# OriginOS 6 → 联想小新 Pad Pro GT（TB710FU）移植修复集（自研部分）

> 一次把 **vivo OriginOS 6**（system/system_ext/product，供体 X Fold3 Pro / vivo Pad3）移植到 **联想小新 Pad Pro GT（TB710FU / Topaz，骁龙 8 Gen 3 六核版）** 的实践中，我们自己编写/修改的**自研修复代码**与排障结论整合。
> 底层是联想原厂 ZUXOS 1.5.x（vendor/内核/固件），上层是 vivo OriginOS 6；二者用 Treble 拼接，逐项补兼容。
> 只收录我们自己编写/修改的源码、脚本、配置与分析文档；**不含任何第三方 APK、反编译产物与系统镜像**。

- 许可证：**GPL-3.0**（见 [LICENSE](LICENSE)）
- 场景：vivo OriginOS 6（Android 16）上层 + 联想 ZUXOS 1.5.x vendor/kernel 底座的 Treble 移植；部分经验也适用于后续 Android 17 底座
- 技术栈：Xposed（LSPosed / Vector 框架）、KernelSU / Magisk 模块、erofs/fstab/AVB、SELinux

---

## 一、仓库内容

**初次接触请先读 [前言](docs/前言.md)** —— 风险原则、阶段原则、与 AI 协作方式、以及这份仓库怎么读。

### 快速入口
- **[BUG 总清单（44+ 项，带软链直达修复方法）](docs/BUG_INDEX.md)** ← 按问题查修复，从这里开始

### 通用化技术文档（从一手记录重写、去除本机信息；按主题细分便于查阅）

**① 移植开机** — [总览](docs/port/01_移植开机全过程.md)（含配置阶梯表、证伪清单表）
- [01a 地基与启动前置](docs/port/01a_地基与启动前置.md)（工具链可信 / vbmeta / erofs 双 fstab）
- [01b 配置阶梯与分区组合](docs/port/01b_配置阶梯与分区组合.md)
- [01c 可观测性与翻译层](docs/port/01c_可观测性与翻译层.md)（重打包拿 adb / 禁 32 位翻译层）
- [01d 开机卡点与供体选择](docs/port/01d_开机卡点与供体选择.md)（WMS / 换供体）
- [01e 证伪清单与最小复现](docs/port/01e_证伪清单与最小复现.md)

**② UI / 动画 / 图标** — [总览](docs/fixes/02_UI动画图标类修复.md)（含 14 项修复一览 + 坑点清单）
- [02a 桌面动画与转场](docs/fixes/02a_桌面动画与转场.md) · [02b 图标与主题](docs/fixes/02b_图标与主题.md)
- [02c 工作台与游戏魔盒](docs/fixes/02c_工作台与游戏魔盒.md) · [02d 通知透明与外设交互](docs/fixes/02d_通知透明与外设交互.md)

**③ 通信 / 面部 / 相机 / 硬件** — [总览](docs/hardware/03_通信面部相机硬件类修复.md)（含 13 项修复一览 + 受限清单）
- [03a 跨设备通信与文件共享](docs/hardware/03a_跨设备通信与文件共享.md) · [03b 面部解锁](docs/hardware/03b_面部解锁.md)
- [03c 相机修复](docs/hardware/03c_相机修复.md) · [03d 传感器音频电池与分身](docs/hardware/03d_传感器音频电池与分身.md)

**④ 框架模块与稳定性** — [总览](docs/framework/04_框架模块与稳定性.md)（含 25 条关键坑点清单）
- [04a LSP 模块与 scope](docs/framework/04a_LSP模块与scope.md) · [04b KSU 模块内置化与自愈](docs/framework/04b_KSU模块内置化与自愈.md)
- [04c 稳定性与性能](docs/framework/04c_稳定性与性能.md) · [04d 打包刷写与验收](docs/framework/04d_打包刷写与验收.md)

### 源码与脚本

```
src/
  fixall/
    app-src/                 自研 Xposed hook 源码（多包）
    pending/                 早期草案（留档）
    tools/                   dex 合并/检查工具源码
    xposed_init              模块入口清单
    AndroidManifest.xml
  modules/                   被合并进来的独立自研模块源码
tools/                       构建脚本
```

### 自研 hook 一览（`src/fixall/app-src/com/tb710/fixall/`）

| 类 | 作用 |
|---|---|
| `MultiFreeformFix` | 多小窗数量上限（2→6） |
| `ShareDialogFix` | vivo 互传分享弹窗透明/去重 |
| `VdfsPermProbe` / `ChannelForce` / `ConnRetry` / `CommReconnect` / `EnumRetryHook` / `CommShareOos7Hooks` | 跨设备连接中心 / 原生通信共享 / vdfs 权限与重连 |
| `FaceConsentUnlock` / `FaceEnrollBypass` / `FaceHidlBypass` / `FaceHidlProxy` / `FacePreviewOff` | 面部解锁 HAL 注册、授权解锁、预览关闭等 |
| `GlobalIconNorm` / `IconTierMap` | 第三方主题图标规范化/分级映射 |
| `QSUIHook` | 控制中心/设置 UI 修复 |
| `RamText` | 运存显示文本修改 |
| `CipherProbe` | 加密/软解探测 |
| `com.tb710.forceland.Hook` | 应用方向自适应（默认横屏适配；可改 FULL_USER 四向旋转） |

---

## 二、不包含的内容（授权边界）

以下内容**不在本仓库**，请不要误以为遗漏：

- **第三方/作者 APK**：作者签名的框架修复模块、核心破解、注入框架、应用锁/安装器等
- **反编译产物**：jadx/baksmali 输出的第三方源码（如 `aiofix_jadx`、`vector_inspect`）
- **系统镜像/供体文件**：super.img、boot/init_boot、vendor、framework.jar、OriginOS 系统 APK
- **作者交接包**：OriginOS7 AllInOne 等第三方整合包

> 说明：`build-fixall.ps1` 会引用作者 aiofix 的 `com.tb710.fixall.Hook` 入口与面部 dex（`FaceDexMd5`），
> 这部分是**构建期对作者资产的依赖**，本仓库不含该二进制。自行构建需另行准备兼容的作者模块 dex。

---

## 三、构建

环境：任意可运行 JDK17+ 与 Android SDK build-tools 的平台（脚本为 PowerShell）。

```powershell
# 按 build-fixall.ps1 顶部变量配置 Jdk/Sdk/Keystore 后
powershell -ExecutionPolicy Bypass -File tools\build-fixall.ps1
```

脚本做的事：合并 `src/fixall/app-src` + `src/modules/*/src` 的 java → javac → d8 → dex 合并（含面部 dex）→ apk → zipalign → apksigner。
`xposed_init` 列出每个被 LSP 实例化的入口类，新增 hook 必须同步加一行。

> 注意：修改已安装的 LSP 模块 APK 后，**必须重启设备**让 system_server 重新加载 hook；仅强停目标 App 无效。

---

## 四、来源与致谢

- 全部技术结论来自一手实验记录，已重写为 `docs/` 下的 4 份通用化文档；原始编号日志、数据库与构建环境不在本仓库。
- 构建/签名工具链（JDK、Android SDK、签名密钥）需自行准备，**不含在本仓库**。
- 依赖的开源组件：adb / KernelSU / Magisk / LSPosed / Vector 等，遵循各自许可。

本项目为个人移植实践的副产物，按 GPL-3.0 开源；使用第三方资产请遵循各自授权。
