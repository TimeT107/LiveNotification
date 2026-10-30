# HOOK_MAP — SystemUI hook 落点命名表

本模块在 `com.android.systemui` 进程里挂了 20 余处 hook。它们分散在
`island/`、`lockwidgets/`、`chip/` 三个子包里，落点有大量重叠（同一个方法上
往往挂着两三份回调），而类名又长又容易记错。

为了让「讨论 / 定位 / 改代码」有共同的词汇，这里给每个落点一个稳定 ID 和短名。
**新增、删除、迁移任何 hook，都要先改这张表。** 常量定义见
`app/src/main/java/com/example/livenotification/HookIds.kt`。

---

## 一、命名规则

```
[域].[阶段].[动作]
```

**域**（谁的业务）

| 域 | 含义 |
|---|---|
| `CORE` | 跨模块共享的注入基础设施（进程入口、全局 View 总线） |
| `ISLAND` | 锁屏岛 |
| `LW` | 锁屏小组件（LockWidgets） |
| `CHIP` | 实时通知 / Live Update / promoted 通知的样式改造 |
| `BUBBLE` | 气泡通知（目前无 SystemUI hook，仅 NotificationListener） |

**阶段**（落在 AOSP 通知管线的哪一层，由外向内）

| 阶段 | 含义 |
|---|---|
| `INFRA` | 运行环境：Application、Context、全局 View 生命周期 |
| `ENTRY` | 数据与资格：NotificationEntry、HeadsUpManager、promoted 标志 |
| `HOST` | 宿主容器：KeyguardRootView、NotificationShadeWindowView、Hub |
| `VIEW` | 视图层：ExpandableNotificationRow、NotificationContentView、注入的自绘 View |
| `STATE` | 状态来源：StatusBarState、KeyguardState、Doze |
| `DEBUG` | 临时诊断探针，确认后可删 |

**动作**（对落点做了什么）

| 动作 | 含义 | 危险度 |
|---|---|---|
| `CTX` | 只为拿 Context / 日志句柄 | 低 |
| `MOUNT` | 把自绘 View 挂进系统容器 | 中 |
| `FALLBACK` | 兜底路径，主路径失手时才生效 | 低 |
| `OBSERVE` | 只读，只打日志，不改参数不改结果 | 极低 |
| `DETECT` | 不是 hook，只是一条判定函数 | 无 |
| `REPLACE` | 改写方法参数 / 换掉对象 | **高** |
| `MUTATE` | 不换 View，原地改既有视图的属性与子节点 | **高** |
| `GUARD` | 拦截式兜底（拦崩溃、拦越界） | 中 |
| `GATE` | 决定「现在能不能显示」的门禁 | 低 |

短名（`PascalCase`）用于口头讨论、commit message、日志排查时的快速指代。

---

## 二、CORE — 共享注入基础设施

| ID | 短名 | 落点 | 干什么 |
|---|---|---|---|
| `CORE.INFRA.APP_CTX` | `AppCtx` | `android.app.Application#onCreate()` | 拿 SystemUI 的 Application Context |
| `CORE.INFRA.VIEW_ATTACH` | `ViewAttachHub` | `android.view.View#onAttachedToWindow()` | 全局视图 attach 总线，所有「按 id/类名找宿主」的注入都从这里分流 |

### ⚠ 重复挂载现状（性能隐患）

这两个落点被各模块**各自**挂了一遍，没有合并：

| 落点 | 挂了几份 | 挂载方 |
|---|---|---|
| `Application#onCreate` | **4** | `SystemUiHook.hookApplicationCreate`、`LockWidgetsHook.hookApplicationCreate`、`ChipHook.hookContext`、`ChipReplaceHook.hookContext` |
| `View#onAttachedToWindow` | **3** | `SystemUiHook.hookFrameworkViewAttach`、`SystemUiHook.installBubbleProbe`、`LockWidgetsHook.hookViewAttach` |
| `NotificationShadeWindowView#onAttachedToWindow` | 2 | `SystemUiHook.hookNotificationShadeWindowView`、`LockWidgetsHook.hookShadeWindowFallback` |
| `GlanceableHubContainerController#<init>` | 2 | `SystemUiHook.hookGlanceableHubController`、`LockWidgetsHook.hookOverlayState` |
| `StatusBarStateControllerImpl`（3 个方法） | 2 | `SystemUiHook.hookStatusBarStateController`、`LockWidgetsHook.hookStatusBarState` |
| `KeyguardStateControllerImpl`（2~3 个方法） | 2 | `SystemUiHook.hookKeyguardStateController`、`LockWidgetsHook.hookKeyguardState` |

`View#onAttachedToWindow` 每个 View 挂载都要进 **3 次**回调，这个方法的调用频率
是「整个 SystemUI 里所有 View」，属于最热路径。建议后续合并为单一
`ViewAttachHub`：只挂一次，回调内按 `view.id` / `simpleName` 分发到
ISLAND / LW / SHADE_TREE_DUMP 三个消费者。

---

## 三、CHIP — 实时通知样式改造

### 3.1 侦察层（只读，可安全保留）

| ID | 短名 | 落点 | 干什么 |
|---|---|---|---|
| `CHIP.INFRA.APP_CTX` | `ChipCtx` | `Application#onCreate()` | 拿 SystemUI Context；`ChipReplaceHook` 还用它建模块 Context 用于 inflate |
| `CHIP.ENTRY.HU_UPDATE` | `HuUpdateProbe` | `...notification.headsup.HeadsUpManagerImpl#updateNotification(NotificationKey, PinnedStatus)` | 观察点 chip 后通知是否真的进入 HU / pinned，确认链路走到 |
| `CHIP.ENTRY.HU_PIN` | `HuPinProbe` | `...HeadsUpManagerImpl#setEntryPinned(NotificationEntry, PinnedStatus)` | 观察 pin 状态翻转，作为「chip 被点击」的旁证 |
| `CHIP.ENTRY.CHIP_CLICK` | `ChipClickProbe` | `...collection.coordinator.HeadsUpCoordinator$attach$3$1#emit(Object)` | chip 点击的 flow collector 入口，参数就是被点通知的 key。**Kotlin 合成类名，跨版本易变** |
| `CHIP.ENTRY.PROMOTED_FLAG` | `PromotedProbe` | `...collection.NotificationEntry#<init>(...)` | 每条通知构造时 dump `flags`，判 `FLAG_PROMOTED_ONGOING(0x40000)` 资格。频率高，是真机排查「为什么没出 chip」的一锤定音点 |
| `CHIP.VIEW.EXPANSION` | `RowExpansionProbe` | `...row.ExpandableNotificationRow#onExpansionChanged(boolean, boolean)` 和 `#setUserExpanded(boolean)` | 观察展开 / 收起的时机与来源 |
| `CHIP.VIEW.CONTENT_OBSERVE` | `ContentProbe` | `...row.NotificationContentView#setHeadsUpChild(View)`、`#setContractedChild(View)`、`#setExpandedChild(View)` | dump 到底是哪个 setter 收到了真实视图（只记 `child != null`）。**正是它试出了 `CardSwap` 的落点** |

### 3.2 改造层（会改系统行为，受开关控制）

| ID | 短名 | 落点 | 干什么 |
|---|---|---|---|
| `CHIP.VIEW.CONTENT_REPLACE` | **`CardSwap`** | `...row.NotificationContentView#setContractedChild(View)`、`#setExpandedChild(View)` | `before` 阶段把参数 View 换成模块自绘的 `view_chip_card.xml`；仅处理 promoted 通知；根 View 打 tag `0x4C495645` 防重复包裹；开关 = `chip_replace.json` |
| `CHIP.VIEW.TEMPLATE_MUTATE` | **`CardRestyle`** | 借 `CORE.INFRA.VIEW_ATTACH` 分流：`simpleName == "ExpandableNotificationRow"` → `IslandController#onMaybeChipRow` → `ChipCardRestyler#ensure/update` | 不换 View，在系统 A17 进度模板上就地改造：行背景透明、整卡改圆角深色、插专辑封面、标题加粗、进度行下插时间行 + 媒体控制行。700ms ticker 幂等重跑 |
| `CHIP.VIEW.ROW_DETECT` | `RowDetect` | 非 hook：`ChipCardRestyler#isChipRow(View)` = 树里存在 `android:tag="progress"` 的模板根 | 判定这条 row 是不是 A17 的 promoted/expanded 进度模板 |
| `CHIP.VIEW.VISIBILITY_GUARD` | **`VisGuard`** | `android.view.View#setVisibility(int)`（after） | 被 CardRestyle 压制（GONE）的系统视图（header/text/title/alt_subtext/right_icon）被恢复可见时当场按回 GONE。**红线：这些视图绝不能 removeView**——SystemUI 的 `NotificationHeaderViewWrapper.onContentUpdated` 对 header findViewById 后直接 setTag，摘走即 NPE → SystemUI 崩溃循环 |
| `CHIP.VIEW.REBIND_AFTER` | **`RebindAfter`** | `...row.wrapper.NotificationHeaderViewWrapper#onContentUpdated`（after） | 模板 rebind 的确定性收尾点：after 里调 `ChipCardRestyler.resuppress(mView)`，把 header/text/right_icon 重压回 GONE 并把系统文本同步进注入标题。比 VisGuard 更可靠（rebind 必走此处，不依赖 setVisibility 路径） |
| `SHADE.ROW.HIDE` | **`ShadeHide`** | `...row.ExpandableNotificationRow#onNotificationUpdated`（after）+ VisGuard 扩展 | 我们自己发的音乐通知（id=1003 主卡 + id=9999 分组摘要）在通知栏里隐藏（GONE），NotificationEntry 不动，锁屏 promoted chip 不受影响。开关 = `hide_own_card.json`（默认开）。打 `lnHideShadeRow` additional field，VisGuard 按回 GONE |
| `FP.ICON.HIDE` | **`FpHide`** | `CORE.INFRA.VIEW_ATTACH` 分流 + VisGuard 扩展 | 隐藏锁屏指纹**图标显示**（候选类：`keyguard.ui.view.DeviceEntryIconView`、`biometrics.UdfpsKeyguardView`，真机 dump 待确认）。用 INVISIBLE 占位，**绝不碰 UdfpsView**（INVISIBLE 的 View 收不到触摸，会弄坏指纹解锁）。开关 = `fingerprint_hide.json`（默认关，岛设置页） |

### 3.3 两套改造的关系（重要）

- `CardSwap` 与 `CardRestyle` **互斥**：`CardSwap` 一旦开启，系统模板根被整体替换，
  `RowDetect` 找不到 `tag="progress"` 的模板 → `CardRestyle` 静默失效。代码里目前**没有互斥保护，也不会报错**
  （音乐通知例外：`ChipCardExtras.markExempt` 让 `CardSwap` 主动跳过）。
- `CardSwap` 只换内容卡（`NotificationContentView` 的 child），系统外壳（行背景、
  展开箭头、action 行、时间戳、宽度约束）仍由系统绘制。
- `CardRestyle` 连行背景一起改，视觉自由度更高，但依赖系统模板的结构稳定性。

### 3.4 依赖的系统资源 id（**framework-res / `android` 包**，不是 SystemUI）

2026-10-28 校正：Android 17 已把 chip 版式换成 2025 版式，旧的一组
`chip_title / chip_badge / chip_time / chip_progress`（A16 SystemUI）在本机
PixelOS 17 的 SystemUI 与 framework-res 资源表里**都不存在**（各 0 条），
所以旧判据恒失败、`CardRestyle` 从不生效。A17 的真实模板是
`res/layout/notification_2025_template_promoted_progress.xml`（展开态为
`..._expanded_progress.xml`，结构相同）：

```
FrameLayout  id=status_bar_latest_event_content  tag="progress"   ← 主判据（靠 tag）
└ LinearLayout（垂直，整卡）
    ├ FrameLayout（首行）
    │   ├ include notification_2025_template_header  → id=notification_header
    │   ├ LinearLayout id=notification_main_column
    │   │     id=title / id=alt_subtext / id=text / id=right_icon
    │   └ include notification_2025_right_icon
    ├ LinearLayout（进度行）
    │   ├ CachingIconView id=notification_progress_start_icon
    │   ├ NotificationProgressBar id=progress          ← 真正的条在它内部
    │   └ CachingIconView id=notification_progress_end_icon
    └ include notification_2025_action_list
```

折叠态音乐模板是 `notification_2025_template_collapsed_media`（根类
`MediaNotificationView`、`tag="media"`），天然不会被命中 —— 改造只作用于展开那条。
`CardSwap` 的自绘布局仍沿用 `chip_*` 这组名字（`view_chip_card.xml` / `view_chip_row.xml`），
那是模块自己的资源，和系统无关，**不要混为一谈**。

```
android:id/status_bar_latest_event_content   tag="progress"  ← 主判据
android:id/title            android:id/alt_subtext
android:id/text             android:id/right_icon
android:id/progress         android:id/notification_main_column
```

---

## 四、ISLAND — 锁屏岛

| ID | 短名 | 落点 | 干什么 |
|---|---|---|---|
| `ISLAND.INFRA.APP_CTX` | `IslandCtx` | `Application#onCreate()` | 初始化日志、读配置、注册配置广播 |
| `ISLAND.INFRA.VIEW_ATTACH` | `IslandViewAttach` | `View#onAttachedToWindow()` | 用 `id` 比对 / 类型匹配识别锁屏根布局（`hookAllMethods` 不遍历父类，这是最稳的路径） |
| `ISLAND.HOST.KEYGUARD_ROOT` | `IslandMount` | `...keyguard.ui.view.KeyguardRootView` 构造 + 继承链 `onAttachedToWindow` + `id/keyguard_root_view (0x7f0a0460)` | **核心**：把自绘岛挂进锁屏根布局 |
| `ISLAND.HOST.SHADE_FALLBACK` | `IslandMountFallback` | `...shade.NotificationShadeWindowView#onAttachedToWindow()` | 兜底：attach 后在消息队列里按 id 反复找根布局（attach 时子 View 还没 inflate） |
| `ISLAND.STATE.BAR_STATE` | `BarState` | `...statusbar.StatusBarStateControllerImpl#setState(int, int)`、`#setDozeAmountInternal(float)`、`#updateUpcomingState()` | 状态来源。`setDozeAmountInternal` 的渐变值（0=亮屏 → 1=AOD）是**跟随屏幕亮度的真实信号**，比定时器猜可靠 |
| `ISLAND.STATE.KEYGUARD_STATE` | `KeyguardState` | `...policy.KeyguardStateControllerImpl#notifyKeyguardState(...)`、`#notifyKeyguardGoingAway(...)` | 读 `mShowing` / `mOccluded`（锁屏是否显示 / 是否被遮挡） |
| `ISLAND.STATE.SCREEN_ON` | `ScreenOn` | `...KeyguardStateControllerImpl#update(boolean)`（由 `hookScreenOn` 单独处理） | 亮灭屏。**同一方法 island 与 LW 读数语义不同，改动前先看两边注释** |
| `ISLAND.STATE.HUB_GATE` | `HubGate` | `...shade.GlanceableHubContainerController#<init>` + 字段 `hubShowing` / `shadeShowing` / `anyBouncerShowing` | 覆盖层门禁：微件界面 / 下拉通知栏 / PIN 键盘出现时岛必须让路 |
| `ISLAND.STATE.DOZE_GUARD` | `DozeGuard` | `...doze.DozeMachine#requestState(State)` | `before` 拦：`CentralSurfaces` 未就绪就 `param.result = null`，避免 SystemUI 在就绪前切 Doze 直接崩 |
| `ISLAND.DEBUG.SHADE_TREE` | `ShadeTreeDump` | 借 `CORE.INFRA.VIEW_ATTACH`，类名含 `Promot` / `Bubble` / `Chip` 时 dump 视图树 | 定位「点 chip 弹出的卡」由哪些 View 组成。**临时探针，样式确定后可删** |
| `FP.ICON.HIDE` | `FpHide` | `View.onAttachedToWindow` 判定 + `View.setVisibility` 全局钩子（VisGuard） | 隐藏锁屏指纹图标（只 INVISIBLE 不碰触摸）。**2026-10-30 教训**：VisGuard 里重设可见性前必须先判当前值，否则钩子自递归 → StackOverflowError → SystemUI 崩溃循环 → LSPosed 安全模式；钩子体必须整体 try/catch。crash 缓冲重启即清空，SystemUI 崩溃优先查 dropbox（`su -c dumpsys dropbox --print system_app_crash`，CrashLogCollector PART 0） |

---

## 五、LW — 锁屏小组件

| ID | 短名 | 落点 | 干什么 |
|---|---|---|---|
| `LW.INFRA.APP_CTX` | `WidgetCtx` | `Application#onCreate()` | 初始化 `WidgetLog`、读 `isInteractive`、接门禁回调 |
| `LW.INFRA.VIEW_ATTACH` | `WidgetMount` | `View#onAttachedToWindow()` + `id == keyguard_root_view` | 挂小组件。判定顺序刻意做成「先比 id（一次 int 比较）」，失败路径不打日志 |
| `LW.HOST.SHADE_FALLBACK` | `WidgetMountFallback` | `...shade.NotificationShadeWindowView#onAttachedToWindow()` + `postDelayed(300/900/2000/4000ms)` | 兜底：attach 后多轮重试按 id 找 |
| `LW.STATE.HUB_GATE` | `WidgetHubGate` | `...GlanceableHubContainerController#<init>` + 三个 public 字段 | 让路门禁（字段是 public，缓存 Field 后读，比每次反射查表便宜） |
| `LW.STATE.BAR_STATE` | `WidgetBarState` | `...StatusBarStateControllerImpl#setState` / `#setDozeAmountInternal` / `#updateUpcomingState` | 状态来源（与 `ISLAND.STATE.BAR_STATE` 同落点，两份回调） |
| `LW.STATE.KEYGUARD_STATE` | `WidgetKeyguardState` | `...KeyguardStateControllerImpl#notifyKeyguardState` / `#notifyKeyguardGoingAway` / `#update` | 状态来源。注释里记了坑：`update(Z)` 的参数语义随调用点变，不能当 `screenOn` 用 |

---

## 六、怎么用这套名字

**讨论 / commit**

```
fix(chip): CardSwap 开启时 CardRestyle 静默失效 → 加互斥门禁
perf(core): 合并 3 份 ViewAttachHub 回调为单总线
```

**排查日志** —— 在 logcat 里按短名 grep：

```
adb shell su -c "cat /data/data/com.android.systemui/files/livechip/*.log" | grep CardSwap
adb logcat | grep -E "CardSwap|CardRestyle"
```

**新增一个 hook 时的检查清单**

1. 定 ID：`域` 选 ISLAND / LW / CHIP / CORE；`阶段` 按它在管线的位置；`动作` 按危险度选词。
2. 在 `HookIds.kt` 加常量（KDoc 写一句「干什么」+ 短名）。
3. 在本文件的对应小节加一行，落点必须写到 `完整类名#方法(参数)`。
4. 若落点已被别人挂过，在「重复挂载现状」表里 +1，并在注释里说明「为什么不能复用」。
5. 回调内所有代码用 `runCatching` 包住 —— SystemUI 里抛异常 = 整机 UI 崩。

**删除一个 hook 时**

1. 从 `HookIds.kt` 删常量 → 编译器会揪出所有引用。
2. 从本文件删行，并从「重复挂载现状」表减数。
3. 确认没有别的模块依赖同一落点（尤其 `ViewAttachHub` 与 `Application#onCreate`）。

---

## 七、待办（由这张表暴露出来的）

- [ ] **合并 `ViewAttachHub`**：3 份 `View#onAttachedToWindow` 回调合并为 1 份 + 分发器。
- [ ] **合并 `Application#onCreate`**：4 份合并为 1 份，Context 广播给各模块。
- [ ] **`CardSwap` / `CardRestyle` 互斥门禁**：开启 `CardSwap` 时自动跳过 `CardRestyle`，并在设置页提示。
- [ ] **删除 `ISLAND.DEBUG.SHADE_TREE`**：样式已稳定，探针可下线。
- [ ] **日志统一前缀**：各 `mark()` 消息前置 `[ID]`，让 ADB 日志可按 ID 直接 grep。

---

## 八、高德进程钩子（导航指令抓取）

作用域：`com.autonavi.minimap`（含 `:locationservice` / `:widgetProvider` 子进程）。
代码：`navihook/NaviBridgeHook.kt`，回传走显式广播
`com.example.livenotification.NAVI_BRIDGE`（令牌 `SIG` 校验，不用 `sentFromUid`）。

| 落点 | 目的 | 真机结论 |
|---|---|---|
| `Application#onCreate`（经 `Instrumentation#callApplicationOnCreate`） | 拿 Context 发广播 | 必需（早期 `currentApplication()` 为 null） |
| `android.view.View#setContentDescription(CharSequence)` | **主力通道** | 横幅文字不在 `text` 里，在 contentDescription 里 |
| 轻量探针（Handler 每 1.5s 扫可见 View 树） | **主力兜底** | 不依赖任何 hook 点，读当前屏幕，最稳 |
| `android.widget.TextView#setText` | 成品文字 | 首页命中，导航页几乎不命中 |
| `ajx3.widget.view.Label/TextArea/Html/textColor... #setText` | AJX3 自绘文本 | 导航页只吐出「直行」这类片段 |
| 同上 `#setAttribute(name=text/html/value/title)` | AJX3 属性通道 | 少量命中 |
| `ajx3.Ajx#*`（全量静态带 String 方法） | 找数据下发通道 | 装了 3 个，导航无数据 |
| `android.webkit.WebView#loadUrl / evaluateJavascript` | JS 载荷 | 无命中 |
| `android.view.ViewRootImpl#setView` | 抓窗口根（探针的锚点） | **`Activity#onResume` 在高德不触发，只能挂这个** |
| `android.graphics.Canvas#drawText / drawTextRun` | 自绘兜底 | 只认含「米」的短串 |
| `android.speech.tts.TextToSpeech#speak` | 语音原文 | 高德自带合成器，走不到这里 |
| 视图树 dump（每 20s，仅诊断） | 判定横幅结构 | **落盘会冲爆样本文件，已改为不落盘** |

**两条硬约束（真机踩过）**

1. 高德是「单 Activity + AJX 多页面」：页面切换后旧页面**不销毁**，
   路线预览页那一整列「50米后右转 进入 XX路」永远留在同一棵 View 树里。
   扫描必须过滤 `isShown && width>0 && height>0`，否则：
   - 「路线详情」字样恒在 → 预览页保护会把正在导航的页面全丢掉；
   - `viewtree` 的 320 条文字配额被缓存列表占满，真正的横幅挤不进去。
2. 同一时刻树上挂着**当前指令**和**下一个路口**两条候选
   （实测 `78米后右转␁33米后右转`）。拼接后解析会取到后一条的距离，
   必须由 `pickPrimary()` 先挑「既有距离又有动作」的那条再解析。

**横幅的真实句式（都支持）**

| 原文（contentDescription） | core | line2 |
|---|---|---|
| `沿立冬路直行112米` | `沿立冬路直行` | 空 |
| `78米后右转` | `78米后右转` | 空 |
| `右转 进入 立秋路` | `右转` | `进入立秋路` |
| `直行 62米` | `62米后直行` | 空 |
3. 同一路口会先后回传**完整句和分片**：`沿立冬路直行113米`（View.desc）
   之后还有 `直行`（单个 Label 的 setText）。分片没有距离，
   若直接覆盖会把卡片闪成"没有距离"。接收端用 `BRIDGE_MERGE_MS=20s` +
   `sameInstruction`（分片不带转向词 → 视为同一指令）只补空缺、不清空；
   转向词变了（直行→右转）则必须丢掉旧距离，否则新指令会挂着上一段的米数。

---

## 九、锁屏岛 × 实时通知联动（v9.29）

**结论：不需要新的跨进程通道。** 实时通知的正文本来就在我们自己发的通知里
（`ln.chip.*` extras），岛又运行在 SystemUI 进程、本来就遍历得到通知行 ——
所以岛直接读同一份数据，和通知栏永远一致，也不依赖模块进程活着。

| 角色 | 位置 | 干什么 |
|---|---|---|
| 数据源 | `island/live/LiveFeed.kt` | 遍历通知栈 → 反射取 sbn → `ChipCardExtras.read` → 分组排序 |
| 采集时机 | `IslandController.maybeRefreshLive` | 主线程、节流 900ms、音乐锁屏期间跳过 |
| 渲染 | `IslandView.STATE_LIVE` | 收起=应用图标+主行+右侧量；展开=图标+lead/core/line2 |
| 开关 | 锁屏岛设置页「让岛显示实时通知」 | `live_on_island`（默认开） |
| 排序 | 实时通知优先级页 | 由 `ConfigPush` 把 `live_order` 抄进配置快照 |

**分组判定（不用改任何 Manager）**

| channelId | sbn.id | group |
|---|---|---|
| `live` | 1001 / 1011 | trip |
| `express` | 1002 | express |
| `verification` | 1021 | verification |
| `flashlight` | 1031 | flashlight |
| `nav_live` | 1102 / 1103 / 其他 | ride / food / nav |
| `music_playback_v2` | — | **不参与**（媒体会话独立驱动，岛的音乐形态更丰富） |

**优先级：媒体 > 实时通知 > 系统状态（充电/耳机/闹钟）。**
实时通知有内容时不再显示状态 chip —— 后者信息量最小，不该抢位置。

**去重：岛显示哪条，就把锁屏上那一行设成 INVISIBLE。**
SystemUI 自己收起的通知行本来就是 INVISIBLE（通知小岛采集处的注释有实证），
所以这是它的原生状态。只在「锁屏正被看着」时才压制（解锁/下拉/息屏一律还原），
每次扫描重新断言一次；`stopPolling()` 里强制还原 —— 绝不留一条看不见的通知。

**两个坑**

1. 岛挂在 `NotificationShadeWindowView` 上、绘制层级低于通知卡，所以
   **不压制通知行的话，岛上的实时内容会被那张卡盖住**（帮助文案里那条
   "已知限制"说的就是它）。去重不只是为了不重复，也是让内容真正可见。
2. `Icon.loadDrawable` 每次都要解码，1 秒一次纯浪费 → 按 sbn.key 缓存一个 Drawable。

### 9.1 左右滑动切换（v9.31）

岛一次只摆得下一条实时通知，多条并存时用**左右滑动**翻页。

| 项 | 实现 |
|---|---|
| 手势判定 | `IslandView.onTouchEvent`，仅 `state == STATE_LIVE && !expanded` 且单指 |
| 起判条件 | 横向位移 > `touchSlop` **且** > 纵向 1.5 倍（否则让位给纵向展开/收起） |
| 跟手 | `content.translationX = dx * 0.55`，alpha 最多降到 0.45 |
| 触发阈值 | `max(28dp, 岛宽 * 0.18)` —— 窄岛只有两百多 px 时 18% 太小，靠 28dp 兜底 |
| 切换方向 | 左滑 = 下一条，右滑 = 上一条；**循环**（最后一条左滑回到第一条） |
| 动画 | 滑出 110ms → 换内容 → 从另一侧滑入 170ms |
| 数据 | `IslandController.switchLiveItem`，操作 `liveItems` + `liveIndex` |
| 去重跟随 | 切换后重新压制"新显示的那条"的锁屏行，还原上一条 |

**两条必须知道的规则**

1. **索引要保住**：导航距离每几秒就变，扫描会把列表整份换新。若每次无条件回
   `items[0]`，用户滑到第 2 条会被立刻拽回去。所以按 `key` 找回原位置，
   找不到才按顺位收敛（`liveIndex.coerceIn`）。
2. **媒体播放时不让滑**：媒体在播时岛归音乐（STATE_MEDIA），横滑分支不生效；
   此时也**不压制**锁屏通知行 —— 否则会"卡没了、岛也没显示"。

### 9.2 优先级修正（v9.30）

原规则「有媒体会话就媒体占岛」有一个真机 bug：**媒体暂停时会话依然存在**
（Apple Music 暂停后 session 挂着一整天）。结果只要后台留着播放器，
导航/快递**永远上不了岛**。

现规则：**正在播放的媒体 > 实时通知 > 暂停的媒体 > 系统状态**。
`buildRenderPlan` 里用 `liveFirst = liveCandidate != null && (snapshot == null || !snapshot.playing)`
判断，同时把 `mediaShown`（被顶替时为 null）传给 `RenderPlan`，
避免视图层拿到媒体数据把 LIVE 内容覆盖掉。

---

## 十、v9.33 五个反馈问题的根因与修法

### 10.1 「非音乐也有暂停按钮」
`IslandView` 小岛右侧那三个圆钮（上一首/播放/下一首）**从来没有按状态隐藏过** ——
只有 `setBottomLayoutMode` 去动 prev/next，`compactPlay` 一直是 VISIBLE。
于是岛显示导航/充电/耳机时右边还挂着一个播放键，点了也没反应。
→ 新增 `applyCompactControls()`：只有 `STATE_MEDIA` 才显示，`applyState()` 每次兜一次。

### 10.2 「软件里对、系统通知里不一样」
`NavigationLiveManager` 里各写各的：`setContentText` 用 `d.text`（高德横幅原文，
甚至可能是「正在为您步行导航>>」模板），chip 卡片用 `buildSpec()` 规整过的 core/line2。
→ 先算 `val spec = buildSpec(type, d)`，标题/正文/副标题/自绘卡全部取它；
　 副标题（`setSubText`）放 `spec.line2`，与首页卡片副行一字不差。
　 打车/外卖仍用 `d.text`（司机/餐品是实时信息）。

### 10.3 「重启后又把锁屏岛/小组件自动打开」
`BootReceiver` 每次开机强写 `KEY_ENABLED=true` + `WidgetPrefs.enabled=true`。
→ 默认值改**关**；开机只复位「熔断自救」写下的关闭（新增标记 `breaker_off`），
　 用户主动关掉的永不自作主张改回来；设置页动开关/恢复默认时清标记。

### 10.4 「AOD 媒体控件 + 息屏指纹失效」
**指纹那条已确认并修复**，两个原因叠加：
1. `DozeMachine.requestState` 兜底长期吞切换 —— 真机日志实证：
   SystemUI 已跑 87 秒仍在打「CentralSurfaces 尚未就绪」，
   于是 Doze 状态机永远进不了 AOD，界面卡在锁屏那一帧，指纹（AOD 才激活）按不出来。
   → 兜底加两道闸：**启动 60 秒内 + 最多吞 5 次**，之后彻底放行。
2. `FP.ICON.HIDE` 把 `UdfpsKeyguardView` 设 INVISIBLE —— 它不只是画图标，
   还驱动指纹区域的可见性与命中测试，藏了等于把这一层摘掉。
   → 候选类只留 `DeviceEntryIconView`（纯展示），指纹 affordance 一律不碰。

验证：熄屏后 `mWakefulness=Dozing` 正常进入，AOD 上指纹图标可见。

**AOD 上的系统媒体框：不是我们造成的**（三重对照）：
| 操作 | AOD 媒体框 |
|---|---|
| 撤掉我们所有音乐通知（14→2 条） | 仍在 |
| 把岛 `enabled=false` 并重启 SystemUI | 仍在 |
| AOD 状态下 `am force-stop` 本应用 | 仍在 |
| 亮屏后 force-stop 再熄屏 | 消失（那是 Apple Music 自己撤了会话） |

它来自 Apple Music 的媒体会话 + PixelOS 的「锁屏显示媒体控件」
（`settings secure media_controls_lock_screen=1`），与模块无因果关系。
要彻底不显示只有两条路：关系统那个开关，或在 SystemUI 里 hook AOD 的媒体视图（有风险）。
