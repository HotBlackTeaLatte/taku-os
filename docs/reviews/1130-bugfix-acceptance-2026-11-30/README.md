# 1130 分支模拟器验收（2026-11-30）

按[飞书 Bug 记录](https://vjpiigkbbzm2.jp.larksuite.com/base/PAbObd9ISagwqWsXnbxjjJY3p4f?table=tblkU5qnEw3il9Pd&view=vewUMDBESc)逐条核对：读取指定视图全部 49 条记录，无分页遗漏；筛出状态为「已修复待验收」且「修复版本／PR」包含 `vela/1130-bug-fix` 的 8 条。未修改飞书状态或评论。

## 版本与范围

- 基线：`4b11c797c`；验收发现遗漏后追加修复，并合入最新 CR 提交 `eb5f1e347`。最终代码：`a987a322d`。
- 设备：Android 17 ARM64，AVD `Taku_PR27_Fresh`，序列号 `emulator-5596`。
- 本机编译并安装 Taku Agent、原生 Assistant、Task Broker。没有刷 ROM，没有清空应用数据。SystemUI、Audio 和底层系统沿用模拟器原有版本。
- Broker 使用临时 bind mount 更新，**模拟器重启后需要重新部署 Broker**；两个 APK 的安装持久保留。安装后比较本地产物与设备文件 SHA-256。
- 本轮结论仅适用于该模拟器，不代替 Pixel 9 真机验收。

## 逐条结论

| Bug | 对照场景与实际结果 | 结论 |
|---|---|---|
| BUG-0053 | 建立临时有效路由与旧路由；给测试会话选择旧路由后删除它。原分支仍从运行时缓存取回已删除的组，实发请求出现 404。本轮修复后，读取/发送过滤删除的组，发送清除失效的会话覆盖并使用当前主助手路由，实际收到 `ROUTE_OK`。 | 补修后模拟器通过 |
| BUG-0055 | 用真实任务失败产生长诊断。默认横幅显示简洁中文摘要，完整诊断需主动展开；展开区域有边界，聊天内容仍可见。 | 模拟器通过 |
| BUG-0056 | 点击刷新后看到加载反馈；另有明确的关闭错误入口。关闭只隐藏本轮错误，不重发任务、不抹掉失败记录。 | 模拟器通过；截图中的加载是会话加载状态，不声称是横幅按钮动画特写 |
| BUG-0057 | 中文界面实际失败卡片显示中文标题、正文和恢复按钮；真实停止任务显示「回复已停止」。英文界面对应英文提示。新 CR 的附加诊断备注由跨组件消息码测试覆盖。 | 已测失败/停止场景通过；未制造超时、进程崩溃等所有错误类型 |
| BUG-0058 | 暂时使网关不可用后进入测试会话，出现草稿恢复提示，输入和语音入口禁用；恢复网关并刷新后输入恢复。控制器测试验证未就绪时点击恢复/发送不会清掉提示或调用写入接口。 | 部分设备验证：未完整复现「保留失败卡片＋草稿未就绪」的原始组合，不标整项通过 |
| BUG-0061 | 运行只读命令时，九点状态从处理中切换为「运行命令中…」，完成后显示最终回复，没有 Thinking／执行记录。 | 按本轮用户确认的新口径通过，见下方说明 |
| BUG-0064 | 原 FEED LAB 卡片文字已清晰，但中央白色星芒和标题旁星芒仍不可见。本轮补充浅底深色版本后复验；照片、自定义图片和深色背景上的白色图标保持原样。 | 补修后模拟器通过 |
| BUG-0065 | 错误 `events.press` 在发布前返回 `INVALID_SPEC`；使用 `on.press` 的卡片点击后实际打开系统设置。 | 通用跳转链路通过；当前模拟器没有小红书，原小红书场景待真机复验 |

BUG-0061 原表格要求按发生顺序显示进展、工具调用和最终回复。本轮用户明确选择「保留当前简洁工作状态，只显示最终回复」，所以没有恢复执行记录，也没有把两种交互混为同一个验收标准。

## 本轮新增修复

1. **BUG-0053：运行时缓存仍保留已删除路由。** `ComposerOptions` 按 Settings 的现有组列表过滤目录，覆盖正常读取、缓存回退和主动刷新路径；保留最新 CR 的连接锁和刷新限流。新增回归覆盖删除组、有效组、直接模型以及空组列表。
2. **BUG-0064：白色图形仍淹没在浅底。** 为内置单色 sparkle、lightning、play 增加深色资源；仅在已知浅底的 Image 和页头图标路径应用。没有重新着色用户照片或应用图稿。新增浅底、深底、照片背景及非白色图稿测试。

## 截图

所有图片均来自指定模拟器的实际屏幕；未使用生成图或把桌面空图当验收证据。早期截图记录 `4b11c797c`／本轮补修过程，最新版本补测见后续小节。

### BUG-0053 / 0055 / 0057：真实失败与修复后发送

| 失败时的中文摘要和失败卡片 | 修复后实际收到 ROUTE_OK |
|---|---|
| <img src="screenshots/53-55-error-before-fix.png" width="300"/> | <img src="screenshots/53-route-fixed-result.png" width="300"/> |

### BUG-0055 / 0056：诊断展开、关闭与加载

| 主动展开诊断 | 关闭本轮错误 | 刷新中的会话加载反馈 |
|---|---|---|
| <img src="screenshots/55-error-details.png" width="260"/> | <img src="screenshots/56-error-dismissed.png" width="260"/> | <img src="screenshots/56-loading-1.png" width="260"/> |

### BUG-0057 / 0058：停止提示与草稿保护

| 中文停止提示 | 草稿无法读取，输入禁用 | 恢复后的输入区 |
|---|---|---|
| <img src="screenshots/57-stopped-final.png" width="260"/> | <img src="screenshots/58-draft-unavailable.png" width="260"/> | <img src="screenshots/58-draft-restored.png" width="260"/> |

### BUG-0061：简洁工作状态

| 运行只读命令 | 最终回复 |
|---|---|
| <img src="screenshots/61-tool-4.png" width="300"/> | <img src="screenshots/61-result.png" width="300"/> |

### BUG-0064 / 0065：Feed

| 补修前：文字清晰但白色图形仍不可见 | 点击按钮后真正进入系统设置 |
|---|---|
| <img src="screenshots/64-65-feed-cards.png" width="300"/> | <img src="screenshots/65-button-opened-settings.png" width="300"/> |

## 最终代码 a987a322d 补测

最终版本重新构建、安装并核对哈希后，又执行了以下步骤：

- BUG-0053：给新会话选择临时旧模型组，删除该组后读取选项，生效模型回退到 `group/qa1130-route`；发送后失效覆盖清除，实际任务完成，读到 Android 17、电量 100%。
- BUG-0061：该任务先显示工作状态，最后只显示版本及电量结果。中途的 `Checking now` 没有成为执行记录区。
- BUG-0064：同一 FEED LAB payload 的中央星芒及页头星芒均已可见。
- BUG-0056 / 0058：短暂禁用网关时输入框禁用，刷新显示加载，恢复网关后输入框重新启用。临时暂停的 Broker 已立即恢复。
- BUG-0065：再次点击正确绑定按钮，确认前台窗口属于 `com.android.settings`。

BUG-0055 的长诊断、BUG-0057 的真实失败/停止截图来自前一轮安装版本；最终 CR 合并后的相关分支通过自动化回归，**没有再次复现所有失败类型，不作为最终版本完整错误矩阵通过的证据**。

| 最终版本工作状态 | 最终回复 | 修复后的 Feed 图形 |
|---|---|---|
| <img src="screenshots/head-work-7.png" width="260"/> | <img src="screenshots/head-work-result-stable.png" width="260"/> | <img src="screenshots/head-feed-fixed.png" width="260"/> |

| 草稿读取失败，输入禁用 | 刷新加载反馈 | Feed 按钮打开设置 |
|---|---|---|
| <img src="screenshots/head-draft-unavailable.png" width="260"/> | <img src="screenshots/head-refresh-loading.png" width="260"/> | <img src="screenshots/head-button-settings.png" width="260"/> |

安装文件及 SHA-256 见 [installation.json](installation.json)。原模型连接、场景绑定、默认会话选项和应用语言已恢复；测试卡片已撤回，未删除原有会话和账号。

## 自动化检查

- Agent：613 项测试通过；完整 typecheck、lint 通过。
- Assistant：本地原生构建成功；Android API 检查没有缺失引用。
- 网关：188 项协议断言、Composer 状态/持久提交、333 项 Panel 上下文断言、ComposerOptions 回归通过。
- Broker 与前端消息码：3 项跨组件检查通过。

这些检查与设备截图分别说明测试覆盖，不把编译通过或截图生成成功当成功能验收通过。

修复提交 `a987a322d` 的 7 项 GitHub CI 均通过。
