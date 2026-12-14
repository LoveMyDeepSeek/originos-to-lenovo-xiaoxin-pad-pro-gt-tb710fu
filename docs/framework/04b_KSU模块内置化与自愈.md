← [返回总览](04_框架模块与稳定性.md)

# 04b KSU 模块内置化与自愈启动 / root-allowlist-权限

> 适用范围：类原生 ROM 移植到异厂商 vendor/HAL 平台后的框架适配、模块化修复与稳定性收口。
> 本文只描述可复用的方法、判据和坑点，不绑定具体设备、账号、网络、磁盘或个人身份。所有路径、包名、命令中的设备/文件/模块名均为占位符，请按实际环境替换。
> 文中约定：`<DEV>`=设备标识，`<PKG>`=包名，`<MODULE_ID>`=模块 ID，`<APK>`=APK 文件名，`<CFG>`=配置文件，`<IMAGE>`=镜像文件名，`<OUT>`=输出目录。

## ② KSU 模块内置化与自愈启动

### 问题

早期修复依赖 Root 框架模块（KSU 模块）和开机脚本：模块负责文件覆盖、SELinux 规则、特征表、服务拉起。随着发布包收敛，需要把稳定修复逐步内置进系统镜像，减少 Root 框架依赖，同时保留干净 data/恢复出厂后的自愈能力。内置化过程中容易出现：模块目录被搬空但脚本仍在写它、种子缺符号链接、init 域无法执行 shell、配置库丢失、BOM 导致脚本/配置解析失败等。

### 我们的做法

1. **分层内置**
   - 纯文件/属性/配置类：动画资源、白名单 XML、build.prop 属性、身份属性、删除预置应用、预置系统 APK，直接写进 `/system`/`product`/`vendor`（视分区而定）。
   - SELinux/init 类：把 live 规则追加到 `plat_sepolicy.cil`；把开机脚本收进 `/system/etc/<PROJECT_TAG>/...`，由 init 服务在 `post-fs-data`/`boot_completed` 触发。
   - 仍需动态的项（zram、无线 adb、用户偏好设置）保留为独立 Root 模块或开机脚本。
   - 关键原则：`/system/framework/*.jar`、`/vendor` HAL 配置/二进制、整个 `/system/app` 目录不允许用 overlay 替换，只能离线改镜像并刷写。

2. **自愈启动链**
   - 干净 data 首次开机：基础脚本恢复 `/data/adb`（种子 tar）→ 自动重启 → Root 框架守护启动 → 安装预置用户 APK → 回填模块配置 → 再次重启。
   - 使用幂等 marker 限定阶段，日志集中落盘；首次开机出现 1~3 次自动重启属设计行为，不算故障。
   - 防删/防篡改：以只读系统目录为信任根，检查模块 APK md5/签名、启用位、scope 行数，发现被删/禁用则重装重建；逃生门用 marker 表达“用户主动移除，不再恢复”。
   - 守护脚本按职责分域：init 域只做文件级恢复（`copy`/`chown`/`chmod`/`restorecon`），需要 `pm/dumpsys` 的动作放 Root 框架域执行；避免用 shell 域写 `/data/adb` 导致 marker 建不出来而无限重启。

3. **可观测性**
   - 用独立服务采集开机早期注入日志，按“模块 × 目标进程”聚合命中数；避免用 `nohup logcat` 被 EOF 打断。
   - 审计点：模块目录数量、符号链接是否存在、种子条目数、配置库行数、关键服务 running、属性回读。

### 结论

- 内置化不是“把模块目录搬进 system”这么简单，必须区分文件类、策略类、运行时类。
- 元模块（metamodule）只在确实需要文件覆盖时保留；若所有修复都走镜像+hook+service.d，应果断移除以减少挂载冲突。
- 干净 data 验证是必经环节：旧 data 能跑不代表发布包能跑。
- 自愈脚本必须幂等、有 marker、有上限、有逃生门；否则比不修更危险。

### 坑点

- 系统分区为 erofs+fsverity 时，overlay 替换 framework jar 会导致 init/zygote 链 EIO，起不来。
- `/vendor` 上叠 overlay（包括单目录 tmpfs）在本类混合 ROM 上多次导致卡 LOGO；应离线改 vendor 镜像。
- 元模块依赖 `/data/adb/metamodule` 符号链接触发；只解压种子而不建链接，元模块完全不挂。
- 干净 data 首启没有 metamodule 工具脚本；安装模块前要先补齐。
- `ksud module install` 在开机早期可能因尝试挂 `/system_root` 失败，需显式 BOOTMODE。
- 模块目录被搬空后“目录还在”是假象，里面的初始化脚本不会再执行。
- 内置化遗漏 SELinux 规则时，live 规则与镜像规则同时缺失；迁移清单必须逐条核对。
- init 域不能执行任意 shell/toybox；不要假设 `/system/bin/sh` 可直接被 init exec。
- 在 permissive init 域里 `am`/`settings` 常失败，被认为是 SELinux 域而非 uid 的问题；需要显式域切换。
- 配置文件带 UTF-8 BOM 会导致首行解析失败；以 root:root 0640 存放会让普通进程读不到，必须 0644 且无 BOM。
- 种子必须用 `.backup` 导出配置库，`cp` 主库+热 WAL 会丢表。
- 防删逻辑中 `pm path` 空值退出码 0 会把“未安装”误判成“pm 不可用”。
- `sed` 里 `&` 表示整个匹配，含 `&` 的署名要转义。
- 自愈/守护脚本放 shell 域写不了 `/data/adb`，marker 建不出来会无限重启。

---

## ③ root/allowlist/权限

### 问题

Root 权限在移植环境中有多层含义：Root 框架自身授权列表决定是否安装 `su` 二进制；SELinux 域决定命令能否执行；AppOps 决定某个系统 App 能否使用摄像头等能力；native bridge 服务需要系统签名或特权权限。配置错误表现为：脚本里 root 命令无效、某个修复“看似启用但无效果”、通知发不出去、服务绑定被拒。

### 我们的做法

1. **预置最小 allowlist**
   - 在种子中预置 allowlist，只给固定系统 UID（如 shell）授权；这样首启 Root 框架会自动安装 su，adb 侧直接有 root，无需手动在管理器点授权。
   - 第三方应用默认不给 root，除非明确需要（如安装重定向类工具）。

2. **SELinux 规则分区**
   - Live 规则用 `magiskpolicy --live` 或 Root 框架 `sepolicy apply`；持久化则写进镜像 CIL。
   - 需要区分 `priv_app`、`system_app`、init 域、Root 域；例如 KSU 管理器的 WebUI 需要 `priv_app` 在自身数据目录创建 FIFO，必须同时覆盖 `privapp_data_file` 与 `app_data_file` 两类上下文。
   - 规则源类型集合在 CIL 中不能写成 `(allow (a b) ...)`，要拆成单源；关键字是 `typetransition`；`typeattributeset` 必须“属性在前、成员在后”。

3. **AppOps/签名与代理模式**
   - 某些厂商键事件处理 App 没有 CAMERA 权限，无法直接开手电筒。首选桥接：在有 CAMERA 权限的 SystemUI 进程中注册接收器，厂商 App 侧把调用改成发广播，由 SystemUI 执行 `setTorchMode`。
   - 修改系统 App 的 APK 会因签名/完整性失败；优先用运行时 hook 转发，不重签系统包。
   - `cmd notification post` 以 uid 0 执行会失败且退出码仍为 0；必须以 shell UID 发布自愈通知。

### 结论

- Root 可用 ≠ 所有命令可用；必须同时看域、上下文、AppOps 与签名。
- 权限问题优先用“桥接/代理”而不是改系统 APK。
- 任何“看起来成功但没效果”的 root 操作，先查退出码是否可信、域是否正确、目标文件 SELinux 标签是否正确。

### 坑点

- `sepolicy.rule` 在部分环境是假成功；要 `magiskpolicy --live` 并回读策略验证。
- KSU WebUI 打不开通常是 FIFO 创建权限缺失，不是网络问题；虚拟域名由 WebView 内部拦截。
- `privapp_data_file` 与 `app_data_file` 要同时加规则，否则管理器数据目录类型不匹配。
- `cmd notification post` root 域会报 invalid pkg，但退出码 0。
- 系统 App 没 CAMERA 权限时 `setTorchMode` 必失败，需找有权限的代理进程。
- 改系统 App 的 APK/签名通常过不了完整性校验；运行时 hook 更稳。
- 新建系统目录时不打 SELinux 标签，App 会打不开自己的 APK。
- 用 `runcon` 验证某个域能否 exec 二进制是有效手段，但 init→目标域的 transition 要单独确认。
- allowlist 只有固定系统 UID 可静态预置，第三方 UID 需运行时解析。
- 某个厂商 daemon 的“进程名”不是“包名”，作用域只能按包名加。
