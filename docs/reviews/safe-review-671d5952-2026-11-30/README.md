# 安全修复：云构建与模拟器验收

验收代码：`vela/safe-review` / `671d595234532640173a1bf635d052f2cb509b83`。设备：`emulator-5596`，`Taku_PR27_Fresh`，Android 17 / API 37 / ARM64。

**结论：本次组件构建、正常功能路径及指定的非攻击式检查通过；不等于完整安全审计或正式 ROM 发布验收。** 对照 [安全计划](../../security-review-2026-11-30.md) 发现并修复了 4 处逻辑边界，已推送。下表明确区分设备实测、隔离测试和待验证项目。

## 本次修复

1. **手动代理设置被误删或被误认成自动设置。** 原实现仅凭 URL 与默认值相同就标记/删除。现在仅清理带自动标记且值未被修改的配置；手动改值会解除自动管理。旧镜像中没有标记的值来源无法判定，保留供用户检查，Agent 文档说明了清除标记的方法。8 个隔离测试通过，旧实现有 4 处失败。
2. **REA 停用失败仍记成迁移成功。** 只有停用成功才写入迁移标记；失败返回错误，下次可以重试。覆盖首次安装和已有安装的测试，旧实现失败、修复后通过。
3. **插件权限检查的 5 秒超时没有覆盖阻塞读取。** 原先先读输出，之后才等待进程结束。改为有界等待后读取有大小上限的结果；超时或异常拒绝授权。测试使用内存中的进程替身，没有制造设备阻塞。
4. **插件仍在加载时，`STARTING` 要等待 120 秒才返回。** 现在立即返回 `STARTING`，加载完成后使用真实管理器。测试不依赖计时等待。

## 对照计划的结果

| 计划项 | 验证和结论 | 本次未覆盖 |
| --- | --- | --- |
| 1. REA / Frida 默认关闭 | 新启动脚本和 manifest 已安装，设备没有 Frida 进程；迁移及失败重试通过隔离测试。 | 该模拟器没有 REA 包或已注册插件，未运行真实升级迁移、启用/停用 Frida，也未验证运行中的 Frida 防火墙。 |
| 2. 正式发布签名 | 发布保护相关 CI 通过；组件签名校验通过，保持现有开发镜像兼容。 | 仍为 AOSP test-key 调试环境；没有生成生产密钥、签名完整 target-files 或刷正式 ROM。不能据此认定正式发行安全问题已解决。 |
| 3. Home 权限分层 | 实际 Kotlin 策略的 27 项隔离检查通过，覆盖控制/任务分类、未知方法及回复/草稿/语音文本裁剪。未授权测试 App 的 `assistant/get` 被拒绝；root 和 ADB 读取正常。 | 未切换用户的全局权限模式，也未对真实聊天执行第三方任务/写入请求。 |
| 4. Gemini / fal 密钥 | 审阅确认 Live 与 fal 的保存/删除均归类为凭据操作，普通 App 在执行前被拒绝。云编译通过，音频设置读取及 GUI 正常，安装前后设置一致。 | 未尝试替换或删除用户密钥，也未发送麦克风声音。 |
| 5. 证书绑定、YOLO 不自动给 root | `AppPermissionPolicyTest` 通过，设备权限中心与读取结果均为 `deny`，`allowRootInYolo=false`。 | 未构造同包名重签、UID 复用或提升真实应用权限。 |
| 6. Clock / Weather | 未授权 App 的读取均被拒绝；root、ADB 读取成功；桌面组件显示正常。 | 未改用户城市、闹钟或媒体状态。 |
| 7. God Mode 身份与加载顺序 | 宿主云编译和回归测试通过；设备 CLI 列表读取正常、服务运行；即时 `STARTING` 与权限超时已修正。 | 没有抢占 socket 或伪造服务；设备插件列表为空，未实测慢插件加载。 |
| 8. Magpie 管理入口 | `accounts/openMagpie` 打开 `org.agentos.agent/.bridge.MagpieConsoleActivity`，页面正常加载、切换 Routing 正常。重启时 key 哈希发生变化；3430 防火墙仅允许 root、system、TakuAgent UID，再拒绝其余调用方。 | 未提取或公布 key，也未尝试重放旧链接或从其他 App 探测端口。 |
| 9. 自动代理 | 8 项隔离测试覆盖系统包存在/缺失、手动值、自动标记。设备无系统 FlClash，更新前后均未凭空生成代理配置。 | 未安装冒名 App；无标记的旧默认 URL 保留，需人工判断其来源。 |
| 10. DNS | `taku_dns` 链已建立，root/system 放行、其余拒绝；resolver 正常运行。 | 未用普通 App 绕过网络策略；iptables 不可用时的 best-effort 行为仍按计划保留。 |
| 11. 连接和工作线程 | NativeBridge 路由 140 项、family 54 项、socket 17 项、ownership 207 项检查通过；实际 broker 等四个服务正常运行。 | 没有洪泛、耗尽线程或抢占 socket；重启后首次解锁前的启动时序仍需完整镜像验收。 |

## 构建与安装

- 从 Mac 通过本地控制脚本启动构建机，使用已固定的 SSH 指纹核验。云端 x86_64 / 64 核主机交叉生成 ARM64；Mac 未执行 Android 编译。
- 复用 Gradle、SDK、NDK、Node 缓存，构建 Agent、Assistant、broker、God Mode 和 Clock/Weather。Audio 复用此前云编译产物，逐项核对 **89 个源码输入哈希和两个产物哈希**，确认与本次代码一致。
- 7 个新产物及 2 个 Audio 缓存产物均取回。构建输入清单核验通过，Agent APK 仅包含 `arm64-v8a`；所有 APK 签名校验通过。见 [构建回执](evidence/build-receipt.json)。
- 保留数据覆盖安装 6 个 APK，更新 3 个 JAR、4 个启动脚本和 REA manifest；共 14 个设备端文件逐一核对哈希。见 [安装回执](evidence/install-receipt.json)。
- **这是组件热更新，不是刷入新 ROM。** 为增加新脚本使用内存系统目录挂载，保持原文件标签；直接从 `/data` 挂载曾触发 init 执行限制，失败时已自动回滚。最终部署没有关闭 SELinux、没有修改数据分区安全属性。**重启会丢失这些运行时挂载，需要重新部署或刷入对应镜像。**
- 用户数据未清空；权限模式、音频配置、HOME 和输入法保留。临时只读测试 App 已卸载，ADB 恢复普通 shell。见 [最后检查](evidence/final-checks.json)。
- 构建完成且工作锁空闲后，从 Mac 执行停止；云主机已确认 `TERMINATED`，源码、缓存留在 `/mnt/taku-build`。

## 截图

截图均为本次安装后的实际画面，已逐张打开核对。图片不用于证明截图本身无法验证的安全边界。

| 桌面组件正常显示 | 权限中心与只读请求拦截记录 |
| --- | --- |
| ![更新后的桌面](screenshots/01-home-updated.png) | ![权限中心](screenshots/02-permission-center.png) |

| 音频设置读取正常 | Taku 内部的 Magpie 控制台 |
| --- | --- |
| ![音频设置](screenshots/03-audio-settings.png) | ![Magpie Routing](screenshots/05-magpie-routing.png) |

插件管理页可打开；当前确实没有插件，故此图仅用于说明测试前提，**不算已安装插件的功能验证**。CLI 同时返回成功及空列表。

![插件列表为空](screenshots/06-plugin-manager.png)

## 可复核记录

- [只读测试 App：4/4 拒绝未授权访问](evidence/read-only-probe.txt)
- [设备功能及配置检查](evidence/smoke.json)
- [宿主回归结果摘要](evidence/host-tests.txt)
- [Magpie 实际前台 Activity](evidence/console-focus.txt)
- [控制台防火墙](evidence/taku_ai_web.txt) · [AI 网关防火墙](evidence/taku_ai.txt) · [DNS 防火墙](evidence/taku_dns.txt)
- CI：[push](https://github.com/Taku-OS/taku-os/actions/runs/46358413836) · [PR](https://github.com/Taku-OS/taku-os/actions/runs/46358420179)，共 14 项通过。

完整构建日志、产物、回滚备份及私有状态快照保存在本机 `out/safe-review-acceptance-20261130/`。私有快照、账号截图、密钥和完整设备日志没有提交到仓库。
