# PICO Panel Touch

在 PICO 4（PICO OS 5.13.7）和 PICO 4 Ultra（PICO OS 5.15.4，A921B / sparrow）上通过 XRShell / SystemExt 自建可交互的 **6DoF 面板**：
面板可抓握、移动、倾斜、旋转、缩放，支持系统手追直触 / 多指触控、系统手模与面板的正确前后遮挡，
并复用系统 IME 作为独立可调整的键盘面板；资源库（`com.pvr.appmanager`）应用长按菜单提供
**“平板模式启动”**，点击即可把应用开进新面板。

> 静态分析细节见 `ANALYSIS.md`，真机回归清单见 `TESTPLAN.md`。
>
> Release 安装包：`panel_touch_v0.1.0.zip`（Magisk/Zygisk 模块）+ `PanelTouch.apk`
> （LSPosed 控制面模块，scope：`com.picovr.systemext`、`android`、`com.pvr.appmanager`）。

### 兼容性

- PICO 4（PICO OS 5.13.7）：沿用原有布局与 hook 点。
- PICO 4 Ultra（PICO OS 5.15.4）：payload 在 `libxrshell.so` 加载后自动识别新版结构布局（`Panel` id/layer、`QuadLayer` 世界尺寸、`XRTransform` 0x228、手追骨骼数组与 `Hand` 类型字段），并改用 `Scene::drawModels` / `Scene::renderBeforModel`、`CreateLayer(..., int, int)` 与 `PanelManager::setPanelVisible(int, bool, int)`。静态差异见 `ANALYSIS.md` 第 8 节。已在 PICO 4 Ultra（A921B）真机验证：`pt_debug.txt` 显示 `hooked=0x1ffb`、`frame` 持续增长，资源库“平板模式启动”可创建面板并启动应用。

## 1. 总体架构

```
com.picoxr.xrshell (libxrshell.so, 渲染/手追进程)
  └─ libpanelhook.so (Zygisk 注入 + System.load 加载)
       ├─ hook Scene::draw / GL 状态：在引擎投影层里绘制面板 quad + Chrome
       │    （与系统手模共享 FBO / 深度缓冲，实现手在板前可见、手在板后被遮挡）
       ├─ hook HandInputSource::updatePose / Hand::update：读取系统手追关节
       ├─ 读取 pt_touch.bin / pt_state.bin / pt_ui.bin / pt_frame_*.bin
       └─ 写 pt_debug.txt（诊断）

com.picovr.systemext (uid 1000, LSPosed 模块 PanelTouch.apk)
  └─ PanelService（文件队列 pt_cmd / pt_result 驱动）
       ├─ 通过 CoreBinder / XRShellBinder 创建 raw panel + XRShell layer
       ├─ PanelCompositor：VirtualDisplay -> SurfaceTexture -> EGL FBO -> glReadPixels
       │                    -> pt_frame_<id>.bin（Java 进程负责生产每个面板的帧）
       ├─ VirtualDisplay + Activity 启动（doLaunch / doOpenApp）
       ├─ 读取 pt_touch.bin，向对应 displayId 注入 MotionEvent
       ├─ 读取 pt_state.bin，做手势状态机 / Chrome 按钮 / 长按 / 调整模式
       ├─ 写 pt_ui.bin（hover / press / progress / flags）
       ├─ 系统 IME 面板复用（hook InputMethodWindow / RootAppContainer）
       └─ 通过反射调用 DataModule.updateDisplayIdByClientId 注册 displayId

com.pvr.appmanager (资源库, LSPosed scope)
  └─ AppManagerLaunchHook
       ├─ hook MoreMenusHelper.getAllMenus：给本地应用长按菜单追加 MenuBean
       └─ hook MoreMenusHelper.showMoreMenu：把该项文本设为“平板模式启动”并替换点击回调
            └─ 通过 pt_cmd 队列发送 `openapp <pkg>`，成功后把资源库 moveTaskToBack
```

其它模块：
- `PanelCompositor`：每个面板/IME host 面板一个独立 GL 线程，把 VirtualDisplay 的
  SurfaceTexture 帧拷到 `pt_frame_<panelId>.bin`。
- `bin/pt`：adb 控制 CLI（通过文件队列与 SystemExt 通信）。
- `testapp`（`com.misaka.touchtest`）多指触控可视化；`imeapp`（`com.misaka.imetest`）IME 输入测试。

## 2. 渲染与遮挡原理

- 系统手模由 XRShell 在 `Scene::draw` 的投影层中渲染，使用 `matWorld(u_Model) * boneMatrix * Position`。
- `payload/panelhook.c` 在 `Scene::draw` 内（手模绘制前后合适的 GL 时机）绘制：
  1. 面板内容 quad：纹理来自 `pt_frame_<id>.bin`（RGBA，顶部 64B 头，布局见下）；
  2. Chrome（上下 bar / 调整边框 / 锁定徽标 / 按钮 / 图标 / 长按进度环 / hover 高亮）。
- 面板 quad 与系统手模共用同一个 FBO 和深度缓冲，并开启深度测试，因此：
  - 手在面板前方：手模正常盖在面板上；
  - 手在面板后方：被面板遮挡；
  - 半透明手模 / 面板透明处按混合规则正确显示面板画面。
- 关键 GL 修复：`hook_scene_draw` 期间强制开启 `GL_BLEND`（忽略 `glDisable(GL_BLEND)`），
  RGB 混合因子 `SRC_ALPHA / ONE_MINUS_SRC_ALPHA`，alpha 因子 `ONE / ONE`；
  `draw_panels_gl` 保存并恢复完整 GL 状态，避免污染引擎渲染。
- `pt_frame_<id>.bin` 由 `PanelCompositor` 通过 `SurfaceTexture + EGL pbuffer + FBO + glReadPixels` 生成：
  每帧更新纹理 -> 画到 FBO -> 读回 RGBA -> 写文件。Java 生产者与 native 消费者通过文件共享；
  payload 检测文件头/序列号变化后上传纹理（带缓存）。

## 3. 面板创建与虚拟显示

### 3.1 raw panel

- 在 SystemExt 通过 XRShellBinder `CODE_CREATE(100001)` 创建 raw panel（`type=4013` 支持普通 2D 应用），
  `flags=1`（FLAG_NO_TOUCHABLE，禁用系统射线命中），`sub_type=10`，`compose_with_display=false`。
- `CODE_ACQUIRE_SURFACE(100010)` 拿到 XRShell layer surface，同时创建 `PanelCompositor` 和
  `VirtualDisplay`；`VirtualDisplay` 的输出 surface 是 compositor 的 `SurfaceTexture` inputSurface，
  而不是直接给 XRShell layer；compositor 再把帧送到 `pt_frame_<id>.bin`，由 payload 在投影层绘制。
- 通过反射构造并注册 `SurfacePanel` 到 `DataModule.addSurfacePanel` / `updateVisible`，
  并调用 `nativeViewportPose` / `setRawVisible` 使面板进入可见场景。
- displayId 注册：调用 SystemExt 的 `DataModule.updateDisplayIdByClientId` 把虚拟显示加入
  `app_display_id_list`（直接改 settings 会被 DataModule 覆盖）；销毁时
  `removeDisplayIdByClientId`。

### 3.2 VirtualDisplay flags（重要）

最终使用：

```java
private static final int VD_FLAGS = 0x8044; // 32836
// VIRTUAL_DISPLAY_FLAG_SECURE(4) | SUPPORTS_TOUCH(64) | PICO 2D_APP(0x8000)
```

与系统 `AppContainer.VIRTUAL_DISPLAY_FLAGS = 32836` 完全一致。
**不要使用 `0x8045`（额外带 PUBLIC 位 1）**：
带 PUBLIC 时系统不会给虚拟显示加 `FLAG_PRIVATE / FLAG_NEVER_BLANK / FLAG_OWN_CONTENT_ONLY`，
当应用未启动、正在启动或崩溃退出（虚拟显示没有活动内容）时，SurfaceFlinger 会把
`mCurrentLayerStack` 切到 `0`，面板里就会显示主显示器的左右眼画面（甚至递归显示面板自身）。
改为 `0x8044` 后，空显示保持黑色 / 上一帧，不再出现左右眼画面。

### 3.3 定位与世界锚定

- 面板创建时先写 `mode=0`（head-relative，前方 0.55m、略低于视线、宽 0.32m，按像素宽高比算高），
  同时 `anchorPending=true`；touch loop 在拿到当前真实世界位姿后转为 `mode=2`
  （绝对世界位置 + quat 作为 visual world delta），此后面板不再跟随头动。
- `pt anchor <id>` 可重新居中并世界锚定；`pt follow <id>` 可切回跟随头部。
- `pt reset` / 长按重置：恢复默认 0.32m 宽与默认姿态并重新世界锚定。

## 4. 手追与触控

### 4.1 数据来源

- payload 解析 `HandInputSource::getBoneWorldPose(uint32_t)`（符号
  `_ZNK15HandInputSource16getBoneWorldPoseEj`），对左右手各取 5 个指尖关节
  （`{5, 10, 15, 20, 25}`，拇指到小指）、上一节指骨关节和手掌关节，写入 `pt_touch.bin` 的
  `world[10][7]` 与 `joints` 区域。
- `Hand::update` 的 Model matrix 也被 hook 记录作诊断（`persist.pt.hand_mat` 默认 `0` 关闭），
  用于排查视觉手模与原始关节的坐标关系；当前最终方案不启用该矩阵变换。
- 手追关节本身在指尖内部，直接取关节会显得“指尖外推/提前触发”。最终默认沿末节指骨
  （prev -> tip 方向）做**反向回退**：

```c
g_tip_ext   = -0.025f; // 沿指尖朝向反方向回退 2.5cm
g_tip_engage = 0.002f; // 进入深度阈值 2mm
g_tip_hold   = 0.010f; // 保持深度阈值 10mm
```

运行时每 400ms 读取系统属性热更新（方便调试）：
`persist.pt.tip_ext`（范围 -0.06..0.03）、`persist.pt.tip_engage`（>=0.002）、
`persist.pt.tip_hold`（>=engage+0.004）、`persist.pt.tip_back_far`（0.02..0.40）、
`persist.pt.tip_rearm`（>=engage+0.004，<=0.15）、`persist.pt.tip_lost_ms`（0..500）。
设备当前值：`tip_ext=-0.025 / tip_engage=0.002 / tip_hold=0.012 / tip_back_far=0.10 /
tip_rearm=0.015 / tip_lost_ms=10`。

### 4.2 面板局部定位与穿面按住状态机

- 对每个面板 slot（按 `pt_state.bin` 的 panel id 与 `pt_touch.bin` 中 `panel_dq/panel_pos` 对齐）：
  把指尖世界坐标变换到面板局部坐标 `(dx, dy, dz)`；`dz` 为到面板平面的法向距离（+ 在前方），
  `u = dx/w + 0.5`，`v = 0.5 - dy/hh`。
- 接触不是平面附近的薄片，而是一个**前后贯通的接触柱体**（每个指尖独立状态机）：
  - **开始按下**：仅允许从前方触发。指尖在前方 `dz > tip_rearm` 时置为 armed；之后
    进入面板 xy 范围且 `dz <= tip_engage` 时触发 `DOWN`（也接受一帧内从 `dz > engage`
    穿越到 `dz <= engage` 的快速接近，避免高速漏触）。从后方（`dz < 0`）不会触发新的按下。
  - **保持按住**：一旦按下，只要指尖仍在面板 xy 范围（外扩 4mm）且
    `-tip_back_far <= dz <= tip_hold` 就一直保持 `down=1`。手指穿过面板进入后方
    （`dz < 0`）**不会**产生 `UP`，而是继续保持按住；在后方移动时按面板局部 `x/y`
    持续发送 `ACTION_MOVE`，即拖动。
  - **抬起/释放**：以下任一条件结束本次按下：从前方离开 `dz > tip_hold`；穿到深处
    `dz < -tip_back_far`；离开面板 xy 范围；或跟踪丢失超过 `tip_lost_ms`（默认 10ms）。
  - **重新预备（re-arm）**：正常从前方抬起时立即允许下一次从前方按下；在后方释放、
    侧面释放或跟踪丢失释放后，必须重新回到前方 `dz > tip_rearm` 才能再次触发，
    防止“穿入→从后方回穿→抬手”被判定成两次点击。
  - **短暂跟踪丢失**：跟踪帧短暂无效（≤ `tip_lost_ms`，默认 10ms）时保持上一次发布的
    `pt_tip` 不变（`seq` 不递增），指针不抬起；恢复后继续同一指针。超过宽限才释放并置为
    需要重新 re-arm。
  - **多面板粘滞**：按下后该指尖绑定当前 `panel_id`，不会因为相邻/重叠面板距离更近而跳到
    另一个面板；直到释放后才能选择其他面板。
- 每个指尖写 `pt_tip`（32B：down, panel_id, u, v, lx, ly, lz, dz, valid）并用 seqlock 保护；
  `pt_touch.bin` 还保留 `world[10][7]` 供调试/indicator。

### 4.3 触控注入

- SystemExt 的 touch loop 读取 `pt_touch.bin`，对每个面板维护 `TouchSession` / `Pointer`：
  指尖从悬浮到按下 -> `ACTION_DOWN`，新手指按下 -> `ACTION_POINTER_DOWN`，
  移动 -> `ACTION_MOVE`，抬起 -> `ACTION_UP / ACTION_POINTER_UP`。
- 通过隐藏 API `InputManager.injectInputEvent(MotionEvent, 0)` 注入，MotionEvent 使用
  `MotionEvent.obtain(downTime, eventTime, action, pointerCount, props, coords, ..., SOURCE_TOUCHSCREEN, 0)`
  然后 `MotionEvent.setDisplayId(panel.displayId)`；坐标从归一化 `(u,v)` 映射到面板像素
  `(u * width, v * height)`。
- 面板顶部/底部 bar 区域、调整模式边框区、按钮区会按位置过滤/置为 `blockTip`，不向应用透传。
- 抢占/生命周期取消：单指应用触控被 Chrome 按钮、移动、调整或锁抢占时发送 `ACTION_CANCEL`
  （避免 `ACTION_UP` 造成 ghost click）；开始移动/调整前取消该面板所有应用触控并重置 TipState，
  移动/调整期间屏蔽双手触控；锁定/关闭面板同样取消会话。
- 看门狗：如果 `pt_touch.bin` 的 `frame` 超过 250ms 没有更新而仍有按下指针，自动向所有
  会话发送 `ACTION_CANCEL` 并清空 TipState，避免 xrshell/payload 异常时应用卡在按下状态。
- **点击/滑动区分（tap slop）**：手追抖动 + `tip_ext` 沿指骨外推在按下/弯曲手指时会带来几毫米的
  投影坐标扫动，旧逻辑只要移动 ≥0.5px 就发 `ACTION_MOVE`，容易被应用判定为滑动/滚动。现在每个
  指尖：
  - 记录 `DOWN` 时的锚点 `(anchorPx, anchorPy)`，对按下坐标做轻量自适应低通滤波；
  - 从锚点位移达到物理阈值 `persist.pt.tap_slop_mm`（默认 6mm，按面板世界尺寸换算成像素）之前
    完全不发 `ACTION_MOVE`，`UP` 仍留在 DOWN 锚点，因此是一次干净点击/长按；
  - 超过阈值后进入拖动状态，之后以约 `max(1px, slop*0.06)` 的像素步长持续发 `ACTION_MOVE`，
    拖动手感连续；滤波系数对小位移强、对大位移迅速跟随（0.25..0.9）。
  - 可通过 `setprop persist.pt.tap_slop_mm 4..10` 热调（每秒读取，1..20mm 范围）。

## 5. Chrome 与交互规格

### 5.1 布局（Java 与 payload 常量镜像）

```
顶部 bar（右侧按钮簇，从左到右）：
  [调整/缩放] [重置] [返回] [关闭] [锁定]
底部 bar：
  [全宽拖动条 + 居中握柄]
调整模式：
  顶部/底部 bar 隐藏，仅保留高亮的“调整”按钮（位于顶部其原位置）
  显示四周高亮边框
锁定：
  收起为右上角小锁徽标
```

常量：`CH_GAP=0.012m`、`CH_BAR_H=0.030m`、`CH_BTN_W=0.032m`、`CH_EDGE=0.004m`、
`CH_BTN_GAP=0.004m`、`CH_BORDER=0.010m`、`CH_BADGE_W=0.034m`。
按钮码：`0 none / 1 back / 2 close / 3 lock / 4 adjust / 5 drag / 6 reset`。
`pt_ui.bin` flags：`bit0 locked / bit1 adjust / bit2 moving / bit3 transforming`；
每个 slot 字段：`panel_id, flags, hoverBtn, pressBtn, progress`。

### 5.2 按钮行为

- **全部顶栏按钮（调整/重置/返回/关闭/锁定）**都需要**长按 1 秒**触发，带进度环；
  进度在 `pt_ui.bin.progress` 里传给 payload 绘制圆弧。
- 调整（缩放）：长按 1s 进入调整模式；调整模式中再次长按 1s 退出并恢复内容触控。
- 重置：恢复默认尺寸/姿态并世界锚定。
- 返回：向该面板的 displayId 注入 `KEYCODE_BACK`（见 §8）。
- 关闭：结束该面板启动过的所有 App 包（`forceStopPackage`），清理 IME/overlay/displayId/state，
  销毁面板；若资源库仍在后台则回首页。
- 锁定：收起为右上角小锁徽标；锁定时长按徽标 1s 解锁。
- 拖动条：底部全宽区域，单手捏合拖动移动面板。

### 5.3 手势

- **移动**：单手在底部拖动条内捏合（拇指+食指距离阈值，保持深度范围 -18cm..25cm），
  用两指中点位移平移面板世界位置。
- **调整模式进入后**：禁用应用内容触控；双手同时捏合：
  - 四角区域（角 ±45mm）内双手捏合：缩放 + 平移（按宽度比例，`MIN_PANEL_W=0.18m`、
    `MAX_PANEL_W=0.80m`）；
  - 非四角边框环（外扩 35mm、内 10mm，深度 -15cm..20cm）内双手捏合：
    3D 旋转（两手指向量最短弧 quaternion + 手掌扭转）+ 平移（两手中点）。
- 调整结束/退出后恢复内容区触控。
- 重置默认宽度 0.32m，高度按面板像素宽高比计算。

## 6. 键盘 / 系统 IME 面板

- 复用系统 `InputMethodWindow` 的 virtual display（名字 `NS_INPUT_METHOD`，约 1045×460@200dpi）。
- SystemExt 在 hook `RootAppContainer.handleInputMethodStatusChangedLocked` 之后驱动：
  找出 IME 的 `InputMethodWindow`，hook/replace 其 `mVirtualDisplay` 的 surface 为新建
  `PanelCompositor` 的 inputSurface；同时在 `panels` 中注册一个 panel id=1 的普通自绘 host 面板
  （`Panel.imeHost=true`），因此键盘也有完整上下 bar / 拖动 / 调整（缩放、平移、旋转）/ 重置 / 锁定
  与手追触控注入。
- 键盘默认放在目标面板下方：宽 0.46m，高按 460/1045 比例，`offY=-(target.worldH/2 + kbH/2 + 0.094)`、
  z+0.015。
- 注册/清理：
  - 通过 `DataModule.updateDisplayIdByClientId` 把键盘 displayId 也加入 `app_display_id_list`；
  - 显示时 `reparent(imeClientId, targetPanelId)`、`updateVisible(true)`；
  - 目标面板销毁 / 关闭 / 应用退出时 `hideSystemImePanelDirect()` + `dropImePanel()`，
    并清理 host compositor。
- IME 与应用面板共享同一套渲染/遮挡路径：手在键盘前时系统手模显示在键盘前。

## 7. 资源库“平板模式启动”

- 资源库 = `com.pvr.appmanager`。LSPosed scope：`com.picovr.systemext`、`android`、
  `com.pvr.appmanager`。
- `AppManagerLaunchHook`（运行在资源库进程）：
  1. hook `com.pvr.appmanager.utils.menu.MoreMenusHelper.getAllMenus(...)`（after）：
     若 `appData` 是 `com.pvr.appmanager.entity.AppData` 且能取到包名，返回的
     `List<MenuBean>` 追加一项，key = `pt_panel_launch`，占位文本 `android.R.string.ok`，
     颜色取现有菜单项颜色，pos 沿用原菜单位置；
  2. hook `showMoreMenu(...)`（after）：获取返回的 `PopupWindow.contentView`，递归查找
     tag 为 `MenuBean` 且 key==`pt_panel_launch` 的 View；设置文本为 `平板模式启动`
     （源码使用 Unicode 转义 `\u5e73\u677f\u6a21\u5f0f\u542f\u52a8` 防止编码损坏），
     并替换为自定义 `OnClickListener`；
  3. 点击后 `dismiss` 弹窗，在后台线程通过文件队列发送命令 `openapp <pkg>`：
     - 队列目录 `/data/user/0/com.picoxr.xrshell/files`（uid 1000 system，资源库同 uid）；
     - **不要直接 open 已有队列文件写**：adb `pt` CLI 以 root 运行创建的 `pt_seq/pt_cmd`
       可能是 `root:root 0644`，system uid 直接写会 EACCES。AppManager hook 采用
       “写临时文件 `pt_seq_menu.tmp` / `pt_cmd_menu.tmp` 再 rename 覆盖”；
       同时把现有队列文件 chown 为 `system:system`；
  4. SystemExt 的 `PanelService.dispatch` 增加 `openapp <pkg>` -> `doOpenApp(pkg)`：
     - 若已有同 `lastPkg` 面板则复用（必要时 visible）；
     - 否则 `doCreate(4013, 1280, 800, 200, pkg)` + `doLaunch(id, pkg)`；
  5. 成功后主线程 `Activity.moveTaskToBack(true)` 让资源库退回后台、露出 VR 首页/面板。

## 8. 返回键注入（KEYCODE_BACK）

- 实现：`PanelService.injectBack(p)` -> `makeBackKey(now, action, displayId)` ->
  `InputManager.injectInputEvent(down/up, 0)`。
- 使用隐藏的 12 参 `KeyEvent.obtain(long downTime, long eventTime, int action, int code,
  int repeat, int metaState, int deviceId, int scancode, int flags, int source,
  int displayId, String characters)`，参数：
  - `source = InputDevice.SOURCE_KEYBOARD`
  - `displayId = panel.displayId`
  - `deviceId = 100001`
- 为什么必须这样：
  1. PICO 的 `ExtPhoneWindowManagerImpl.handleKey` 对 `KEYCODE_BACK (4)`：
     `if (event.getDeviceId() < 100000 && !injectBackKeyDirectly()) return false;`
     -> `processKey` 对 keyCode 4 返回 `-1`，事件被丢弃。必须让 deviceId 模拟 PICO 手柄
     （>=100000，取 100001），`handleKey` 才会走正常返回链路；
  2. 单纯 public `KeyEvent` 构造函数不带真实 displayId；隐藏 `obtain` 才能显式携带
     `displayId`；
  3. PICO 的 `PhoneWindowManager.interceptKeyBeforeDispatching` 对非当前 top-focused display
     有 `Dropping key targeting non-focused display #...` 逻辑（并会触发
     MSG_MOVE_DISPLAY_TO_TOP）；多面板时确保要操作的面板为当前 focus display，或先聚焦。
- 真机验证：`pt back <id>` 可让普通 Activity 退出、让 Bilibili VideoDetailsActivity 返回首页。

## 9. 文件 ABI（共享目录 `/data/user/0/com.picoxr.xrshell/files`）

- `pt_cmd` / `pt_result` / `pt_seq`：adb CLI 与资源库 hook 到 SystemExt 的命令队列；
  命令格式：`<seq> <cmd> [args...]`，回复：`<seq> ok|err ...`。
- `pt_state.bin`（432B，v3）：16B header（magic `0x50545054` "PTPT"、version=3、seq@8、epoch@12）
  + 8 slots × 52B：
  `+0 enable(int)`, `+4 panel_id(int)`, `+8 epoch(int)`, `+12 pos[3]`, `+24 quat[4]`,
  `+40 worldW`, `+44 worldH`, `+48 mode(int)`。
  mode：`0` head-relative、`1` world base、`2` absolute world + visual delta、`4` native passthrough。
- `pt_touch.bin`（7548B，v2）：`tip[10]@32`（每个 32B），`world[10][7]@352`，
  `panel_dq[8][4]@632`，`panel_pos[8][3]@760`，`slot_panel_id[8]@860`，`joints@892`。
- `pt_ui.bin`（272B）：magic `PTUI` + header 16B + 8 slots × 32B：
  `panel_id, flags, hoverBtn, pressBtn, progress`。
- `pt_frame_<panelId>.bin`：64B header（magic `PTFR`，`w,h` 等）+ RGBA 像素（1280×800×4 + 64）。
- `pt_debug.txt`：payload 诊断（layers/slots/touch 原始与局部坐标等）。
- `pt_guard`：xrshell payload 启动防重入标志；重启脚本会先删除它，避免“previous hook attempt ... staying inert”。

## 10. adb CLI（`bin/pt`）

通过 `su -c '/data/adb/modules/panel_touch/bin/pt <cmd>'` 调用（脚本会透传任意命令）：

| 命令 | 说明 |
|---|---|
| `create <type> <w> <h> <dpi> <name>` | 创建面板（普通 2D 用 type=4013），返回 `ok <id>` |
| `destroy <id>` | 销毁面板（不强制杀应用） |
| `list` | 列出面板 + pt_state.bin |
| `pose <id> x y z qx qy qz qw` | 设置世界位姿（mode=1） |
| `follow <id>` / `anchor <id>` | 切回跟随头部 / 重新世界锚定（mode=0 -> anchorPending） |
| `size <id> w h` | 修改世界尺寸 |
| `visible <id> 0\|1` | 显示/隐藏 |
| `launch <id> <pkg>` | 在面板 display 上启动包 |
| `openapp <pkg>` | 若已有该包面板复用，否则创建 4013 1280×800@200 面板并启动 |
| `tap <id> <x> <y>` | 向面板像素坐标注入一次点击（调试用） |
| `back <id>` | 注入返回键（见 §8） |
| `close <id>` | 关闭面板并强制停止该面板启动过的所有包 |
| `lock <id> 0\|1` / `adjust <id> 0\|1` | 锁定 / 切换调整模式 |
| `status` | PanelService 状态 |

## 11. 构建与部署

```powershell
# native payload + zygisk injector + ptctl（输出到 dist/panel_touch_v0.1.0.zip）
& .\build.ps1 -Pack
# 控制面 APK（LSPosed 模块）
& .\java\build.ps1
# 测试 App（可选）
& .\imeapp\build.ps1
& .\testapp\build.ps1
```

设备（`adb connect <device-ip>:5555`）：

- 安装 `java\PanelTouch.apk`（LSPosed scope 需包含 `com.picovr.systemext`、`android`、
  `com.pvr.appmanager`；scope 存于 `/data/adb/lspd/config/modules_config.db` 的 `scope` 表）。
- payload 热更新使用 `/data/local/tmp/deploy_safe.sh`：先写临时文件再原子 `mv` 覆盖
  `/data/user/0/com.picoxr.xrshell/files/libpanelhook.so` 与模块目录 `system/lib64/libpanelhook.so`
  （**不要直接 cp 覆盖正在运行的 .so，会 SIGSEGV**）。
- 重启进程：`/data/local/tmp/restart_both.sh`（先删 `pt_guard`，再 kill `com.picovr.systemext`
  和 `com.picoxr.xrshell`，两者由系统自动拉起；避免整机 reboot 触发 RescueBrick 误判）。
- 部署完检查：`pt list`、`pt_debug.txt`、`logcat -s PTPanelJava`。
- **`persist.pt.lib` 重启注意**：该属性只用于不重启热替换 payload。xrshell 开机很早启动，
  此时 `/data/user/0/...` 可能尚未就绪或 SELinux 拒绝读取，`/data/local/tmp` 也会被
  `system_app_data_file` 拒绝，表现为开机后 `pt_debug.txt` 仍是旧 pid、xrshell maps 里没有
  `libpanelhook.so`、资源库能创建面板但不显示。稳定配置应保持
  `setprop persist.pt.lib /system/lib64/libpanelhook.so`（或空，使用模块挂载的 `/system`
  payload）。新版 zygisk 注入器在 override `dlopen` 失败时也会自动 fallback 到
  `/system/lib64/libpanelhook.so`；热更新 payload 后若设置过 `/data/user/...` override，
  务必确认开机/重启后 `pt_debug.txt` 首行的 pid 与 `pidof com.picoxr.xrshell` 一致。

### 开发/调试属性

| 属性 | 默认 | 说明 |
|---|---|---|
| `persist.pt.enable` | `1` | zygisk 是否注入 payload |
| `persist.pt.lib` | 空（用 `/system/...`） | 开发热替换 payload 路径；开机稳定配置用 `/system/lib64/libpanelhook.so` |
| `persist.pt.tip_ext` | `-0.025` | 指尖沿末节指骨反向外推量（m），-0.06..0.03 |
| `persist.pt.tip_engage` | `0.002` | 触发深度阈值（m） |
| `persist.pt.tip_hold` | `0.010`（设备当前 0.012） | 前方保持/抬起深度阈值（m） |
| `persist.pt.tip_back_far` | `0.10` | 穿入后方允许保持按住的深度上限（m），超过即释放 |
| `persist.pt.tip_rearm` | `0.015` | 后方/丢失释放后重新回到前方多深才允许再次按下（m） |
| `persist.pt.tip_lost_ms` | `10` | 跟踪短暂丢失保持按住的宽限时间（ms） |
| `persist.pt.tap_slop_mm` | `6.0` | 点击/滑动判定的物理移动阈值（mm，1..20，热调） |
| `persist.pt.hand_mat` | `0` | 是否用 Hand::update ModelMat 变换原始关节（诊断用） |

## 12. 重要踩坑记录

1. **不要随意 kill LSPosed 的 `lspd` 守护进程**：在真机上强杀 `lspd` 会导致
   zygote / system_server 软重启（首页黑屏转圈）。新增模块 scope 后若必须操作 DB，需谨慎并
   预期一次软重启。
2. **软重启后 `media.swcodec` 可能未注册**：表现为 Bilibili 点开视频后页面卡死/黑屏/被系统结束，
   `logcat` 中 `mediaserver` 反复
   `Waited one second for android.hardware.media.c2@1.0::IComponentStore/software`，
   `lshal | grep media.c2` 为空；Bilibili 线程栈卡在 `MediaCodecList.initCodecList` 锁等待。
   无需重启整机，执行 `su -c 'setprop ctl.restart media.swcodec'`，等其重新注册后视频立即恢复
   （实测 MediaCodec 30fps）。
3. **空虚拟显示镜像主画面**：`0x8045`（PUBLIC）导致应用启动中/崩溃后显示左右眼递归画面；
   改为 `0x8044`（与系统 AppContainer 相同）后为黑屏/保持最后内容。
4. **返回键被 PICO 策略丢弃**：见 §8，必须 `deviceId >= 100000` 且带正确 `displayId`。
5. **资源库队列 EACCES**：`pt_seq/pt_cmd` 由 root 创建时，资源库（system uid）无法直接写；
   采用临时文件 + rename 覆盖，并 chown 现有队列文件。
6. **源码中文字面量**：跨 PowerShell/Python 写入时易被编码损坏成 `??????`；Java 中中文常量统一用
   `\uXXXX` 转义（例如 `平板模式启动`、失败 Toast）。
7. **iOS/资源库 long-press 菜单**：`MenuBean` 的 `value` 必须是有效字符串资源 id（`generateView`
   会 `context.getText(value)`）；先用 `android.R.string.ok` 占位，再在 `showMoreMenu` after 中
   找到 tag 是 `MenuBean` 的 View 改文本与点击监听。
8. **关闭面板**：必须清理 IME host、隐藏系统 IME、取消 DataModule display 注册、
   强杀该面板启动过的所有包（`launchedPkgs` 集合）、销毁 overlay/VD/compositor，否则旧任务残留会
   让首页变黑或看起来像 shell 崩溃。
9. **RescueBrick**：保持启用；不要频繁重启整机。

## 13. 许可

GPL-3.0（依赖的 LSPosed API 为 GPL-3.0；Zygisk API 头文件来自 Magisk）。
见 [`LICENSE`](LICENSE) 和 [`THIRD_PARTY_NOTICES.md`](THIRD_PARTY_NOTICES.md)。
源码仓库不包含原厂 PICO 系统二进制；请使用自己的设备按构建/部署说明编译安装。
