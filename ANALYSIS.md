# panel_touch — 静态分析记录（PICO OS 5.13.7 / XRShell.apk）

本文件只记录**能在二进制里复核**的事实。任何改动前先看这里，不要靠真机猜。
分析对象：`/system/priv-app/XRShell/XRShell.apk!/lib/arm64-v8a/libxrshell.so`
（BuildId `3347ba0f27704ebc57cb99de96df07ab0a821aac`）。

## 1. 面板对象

`Panel` 结构（由 `PanelManager::createPanel` / `updatePanelAttrs` / `addPanel` 的访问方式反推）：

| offset | 含义 | 证据 |
|---|---|---|
| `+0x00` | sub_type | `updatePanelSubtype` 写 `str w20,[x21]` |
| `+0x04` | ray-enabled 标志（0 = 射线跳过） | `createPanel`：`mvn w8,w22; and w8,w8,#1; strb w8,[x0,#4]` |
| `+0x08` | pose 模式（0=head,1=head_delayed,2/3=controller,4=skip） | `updatePoseTrackingPanel` 跳表 |
| `+0x10` | **panelId / clientId** (int) | `addPanel`：`ldr w1,[x1,#0x10]`；`createPanel`：`stp w25,w24,[x0,#0x10]` |
| `+0x14` | window_type (int) | `updatePanelAttrs` 里 `cmp w8,#0xbba`（3002） |
| `+0x38` | shape（0=quad，非 0=cylinder） | `updatePanelAttrs` 只处理 quad |
| `+0x40..0x4c` | touch rect | `setPanelTouchRange` |
| `+0x58` | **native layer (QuadLayer*/CylinderLayer*)** | `createPanel` 里 `ldr x0,[x20,#0x58]` 后 dynamic_cast |
| `+0x60` | touch bar panel | `createTouchBar` 结果写入 |
| `+0x80` | grey/交互状态 | `createPanel` 写 `strb w8,[x20,#0x80]` |
| `+0x84` | 交互距离阈值 | `createPanel` 写 |
| `+0x8a` | 距离检查开关 | `createPanel` 写 |

`QuadLayer`：

| offset | 含义 | 证据 |
|---|---|---|
| `+0x08` | `XRTransform*` | `QuadLayer::updateTransform`：`str x1,[x0,#8]`；`fillLayerContent` 每帧 `ldr x0,[x19,#8]` |
| `+0x1b0` / `+0x1b4` | 世界宽/高（米） | `updateLayerSize`：`str s0,[x0,#0x1b0]` / `str s1,[x0,#0x1b4]`；`fillLayerContent` 读 `d1=[x19,#0x1b0]` |
| `+0x138` | render scale | `getQuadFinalSize` 乘法链 |

`XRTransform`：`sizeof == 0x210`（`createPanel` 里 `_Znwm(0x210)`）。
拷贝构造 `XRTransform::XRTransform(XRTransform const&)` 会：
- 初始化自己的 children vector（`+0x1e8`，为空），
- 复制 parent 指针（`+0x200`），不注册进 parent 的 children。
因此拷贝出来的 transform 可以安全地调用 `setWorldPosition / setWorldOrientation`，且不会向原场景节点的子节点发事件。

## 2. 创建/销毁调用链（完整，含 Java 侧）

```
[app / 我们的 panel_touch 服务]
  Bundle(type, shape_type, sub_type, parent_id, flags, callback)
    → SystemExt: AppManagerInternal.onTransact(100001)
    → AppManagerInternal.createClientWithParams(bundle)
        CoreBinder.transact(1001)
    → CoreBinder.onTransact(1001)
        clientId = ++mSequence              // 面板 id 由 CoreBinder 分配
        RemoteInterfaceProxy.createClient(clientId, type, shape, parent, flags, sub, binder)
    → RemoteInterfaceProxy.createClient
        mEngine.transact(1, ...)            // XRShellBinder CODE_WIN_CREATE
    → XRShellBinder.onTransact(1)
        EngineManager.createWindow(clientId, type, sub, flags, parent, shape)
        XREngine.createWindow(...) → queueTask(...)
    → [XRShellEngineTh] Java_..._nativeCreatePanel
        XREngine::createPanel(clientId, windowType, ...)
        PanelManager::createPanel(...)       // 0x1e71bc
            LayerProvider::CreateLayer       // 0x1e7798
            Panel+0x58 = layer               // 0x1e77bc（[sp] = &panel->layer）
            PanelManager::addPanel(Panel*)   // 0x1e7834
```

关键点：

- `Panel+0x10 = w25 = arg1 = clientId`（prologue：`mov w25,w1`；`stp w25,w24,[x0,#0x10]`），
  `Panel+0x14 = windowType`。
- `addPanel` 在**唯一成功路径**上被调用；跳过它的分支（0x1e751c/0x1e7548/0x1e7584 → 0x1e78b8）
  只发生在 `x28 == 0`（场景节点/引擎未就绪）时，先 `__android_log_print` 再直接 return，
  不会创建任何面板。
- `createWindow` 通过 `queueTask` 投递到 `XRShellEngineTh`，所以 `addPanel` 一定在渲染线程；
  与 `fillLayerContent` 同线程。
- `acquireSurface`（100010）→ `CoreBinder 1002` → `requestSurface` → `XRShellBinder 3`
  → `EngineManager.createWindowSurface` → `XREngine::createPanelSurface` →
  `PanelManager::createPanelSurface(panelId, w, h, scale)`，只做 surface，不建面板。

结论：**raw panel（WinBridge 的 client=9/10 这种）也一定会经过 `addPanel`**；
之前看不到 client 5 的 addPanel 记录，是因为面板在读取之前已经被销毁，不是 hook 点遗漏。
`createPanelSurface` 的 fallback 配对现在只是防御性代码，正常路径不会用到。
## 2bis. 销毁链

```
100004 → AppManagerInternal.destroyClient
  → CoreBinder.transact(1006)
  → RemoteInterfaceProxy.destroyClient(windowId)
  → XRShellBinder 5 (CODE_WIN_DESTROY)
  → EngineManager.destroyWindow → XREngine::destroyPanel
  → PanelManager::destroyPanel(int)
```
`removePanel(int)` 另有 reparent/焦点切换等内部路径，两个都 hook 以解绑。

## 3. 每帧渲染

`QuadLayer::fillLayerContent()`（0x1d6d68，virtual）在提交层之前被调用：
- 先读 `[layer+0x8]` 拿 transform，读 `[layer+0x1b0/0x1b4]` 拿世界尺寸；
- 因此在这里、调用原函数之前写 pose/size，本帧立即生效，且只在渲染线程，无数据竞争。

`XRTransform::setWorldPosition(vec3)` / `setWorldOrientation(quat)`：
- 从当前 world matrix 分解出其余分量，重组 TRS，再更新 local matrix；
- 末尾调用 `onTransformChanged`（遍历自己的 children，空表 → 无副作用）；
- 这正是 `PanelManager::updatePoseTrackingPanel` 对 head-tracked 面板每帧做的事。

`PanelManager::updatePoseTrackingPanel` 只对 mode 0–3 生效，**mode 4（自定义 name、无 scene node）直接跳过**，不会覆盖我们的 transform。

## 4. 模块采用的 hook 方式

所有调用点在 `libxrshell.so` 里都走 **PLT**（objdump 逐条确认），因此优先替换
GOT 里的 8 字节指针（原子写），而不是改代码：

| 符号 | 调用点证据 | 方式 |
|---|---|---|
| `LayerProvider::CreateLayer` | `createPanel` @1e7798 `bl <...@plt>` | GOT |
| `PanelManager::addPanel` | `createPanel` @1e7834、`createTouchBar` @1e859c、`createAppScreen` @1ee160 | GOT |
| `PanelManager::createPanelSurface` | `XREngine::createPanelSurface` @1dc4d4 `b <...@plt>` | GOT |
| `PanelManager::removePanel` | `createPanel`/`destroyPanel`/`panelSetFocus` 多处 `bl` | GOT |
| `PanelManager::destroyPanel` | `XREngine::destroyPanel` @1dc6c4 `b <...@plt>` | GOT |
| `QuadLayer::fillLayerContent` | 虚函数，无 GOT 槽 | 4 字节原子 `B` + ±128 MB 内 trampoline |

离线校验：解析 `libxrshell.so` 的 `.rela.plt`，前五个符号均存在 JUMP_SLOT，
`fillLayerContent` 不存在（符合虚函数预期）。任一 GOT 槽找不到时退回 16 字节
inline hook，并在 log 里注明。

`fillLayerContent` 的首条指令是 `sub sp,sp,#0xa0`（非 PC 相对），可以安全搬进
trampoline；入口只写一条 4 字节 `B`，在 arm64 上是单次原子存储，不会出现
“半条跳转”导致渲染线程取指崩溃。

## 5. 安全设计

- `sys.boot_completed != 1` 时**不 hook**（避免开机阶段 xrshell 崩溃导致卡开机动画）。
- 崩溃自锁 `pt_guard`：hook 前写 boot_id，稳定 20 s 后删除；同一次开机的下一次启动若发现残留则保持惰性。
- 不在渲染线程做文件 I/O；debug 文件由 worker 线程 1 Hz 写。
- 不遍历 `PanelManager` 的 `std::vector`（binder 线程会并发改它，之前崩过一次）。
- `persist.pt.enable=0` 可在 zygote 侧完全跳过注入。

## 6. 已静态定死 / 仍需运行时确认

已由静态分析确定，不再作为“待验证”项：

1. raw panel（`flags` 任意）都走 `PanelManager::createPanel` → `addPanel`，`Panel+0x10 == clientId`。
2. `addPanel` 时 `Panel+0x58` 已经是 layer（0x1e77bc 先写，0x1e7834 才 addPanel）。
3. `createPanelSurface` 只补 surface，不会创建面板。
4. `fillLayerContent` 每帧从 `layer+0x8` 取 transform、从 `layer+0x1b0/0x1b4` 取世界尺寸。
5. `XRTransform` 拷贝构造会保留 parent（+0x200），children（+0x1e8）为空，不会向原场景节点回传事件。

仍需运行时确认（只能真机，但都属于“效果”而非“结构”）：

1. `pt_debug.txt` 的 `events:` 出现 `1:<id>/L<layer>`，且与 `service call panel_touch 3` 的 id 一致。
2. 对活着的面板写 pose 后 `slotN applied=1`、`own != 0`，画面倾斜/位移/尺寸变化符合预期。
3. destroy 后出现 `3:<id>`，不再写该 layer。
4. 应用能被 `launch` 到 PUBLIC 虚拟显示（若 WMS 仍拒绝，则要加 system_server 侧清 PRIVATE 的 hook）。
5. 开机与运行期间 xrshell 无崩溃/ANR，`pt_guard` 不残留。

任何一项失败，先更新本文件再改代码。

## 7. 真机结果（2026-12-14，PICO 4 / 5.13.7）

P1 通过：

- `pt_debug.txt`：`hooked=0x7b`（6 个 hook 全部装上，GOT + 4 字节分支）。
- WinBridge raw panel：`events` 出现 `1:9/L...`、`1:10/L...`，**证明 addPanel 覆盖 raw panel**，
  与静态结论一致；`slot2 id=9 layer=L... own=0x... applied=1`。
- pose：yaw 25°/0.30 m → 截图确认倾斜 + 缩小；再改 identity/0.40 m/左上前方 → 截图确认
  姿态与尺寸都随 slot 实时变化。
- destroy：HIDE 后 WinBridge 销毁 client 9/10，`events` 出现 `3:9`、`3:10`，
  layers 列表移除 9/10，`slot2 layer=0x0`，画面消失。
- 稳定性：测试期间 xrshell 持续运行（>3 min），无 `FATAL`/`SIGSEGV`/`ANR`。

发现并修复一个 bug：guard 清除条件写成了 `!stable`，导致 `stable` 只加到 1，`pt_guard`
永远不删；下次同开机重启会误判“上次崩溃”而保持惰性。已改为 `stable < 20`，重新编译。

下一步：Java 控制面（`PanelTouch.apk` + LSPosed 作用域 `com.picovr.systemext`）的
create/launch/pose 全链路测试。

## 8. 控制面（adb 接口）实现与实测

### 8.1 为什么不是 binder service

在 `com.picovr.systemext` 里 `ServiceManager.addService("panel_touch")` 抛
`SecurityException`（system_app 的 SELinux 不允许 service_manager add）。
改成文件命令队列，root/adb 可写可读，不需要改 SELinux：

```
/data/user/0/com.picoxr.xrshell/files/pt_cmd       "seq cmd args..."
/data/user/0/com.picoxr.xrshell/files/pt_result    "seq ok|err payload"
```

CLI：`/data/adb/modules/panel_touch/bin/pt`

```
pt create 4013 1280 800 200 main     -> ok <id>
pt launch <id> com.netease.cloudmusic
pt pose   <id> x y z qx qy qz qw
pt size   <id> w h
pt visible <id> 0|1
pt list / pt status / pt destroy <id>
```

SystemExt 里 200 ms 轮询 `pt_cmd`，执行后写 `pt_result`；pose/size 写
`pt_state.bin`（payload mmap）。

### 8.2 自建面板渲染缺的两步（静态定位，已补）

1. **Java SurfacePanel 注册**：`100003 visible`（displayId<0）只更新
   `DataModule.getSurfacePanel(clientId)`，对象不存在时是 no-op；
   `SurfacePanel.updateVisible()` 才会走 `AppManagerInternal.updateVisibility`
   → 引擎 `setPanelVisible`。所以创建后必须：
   ```
   SurfacePanel.obtain(bundle{client_id, callback, type, package_name, component_name})
   DataModule.getInstance().addSurfacePanel(sp)
   sp.updateVisible(true)
   ```
2. **`1011 updateWindowAttrs(updateType=2)`**：把面板放进可见场景/视口，
   否则 layer 存在但从不提交，`fillLayerContent` 不跑，pose 永远不生效。

### 8.3 payload 增加 onFrame 兜底

`XREngine::onFrame`（PLT → GOT hook）每帧 `apply_all()`，给“当前被剔除/
尚未提交”的面板写入 target pose，下一帧就能进入视野；`fillLayerContent`
仍负责提交前的最终写入。mask 变成 `0xfb`（新增 0x80）。

### 8.4 实测结果

- `pt create 4013 1280x800` → `id=3 display=10`，日志 `SurfacePanel registered id=3`。
- `pt launch` → 网易云音乐显示在面板里；`pt pose/size` → 面板 0.35×0.219 m、
  identity 朝向、位于正前方，截图确认。
- 第二个同类型 4013 面板 `id=4 display=11`，独立 transform，两个面板
  `applied=1 own!=0`，可分别倾斜/缩放（每面板一份 XRTransform）。
- `pt destroy` → `events 3:<id>`、layers 移除、slot en=0 layer=0，画面消失。
- 全程 xrshell 未崩溃/ANR。

### 8.5 已知注意点

- 面板刚创建、应用还没画第一帧时，layer 可能不被提交；pose 会在第一次提交时
  由 `fillLayerContent` 应用。实际产品里面板总是承载应用，可接受。
- `persist.pt.lib` 只用于开发热替换；开机时 `/data/user/0` 可能未就绪，
  生产环境保持为空，走 `/system/lib64/libpanelhook.so`。

## 9. 姿态方向与距离修正（用户反馈）

现象：identity 四元数时面板上下颠倒，0.90 m 太远够不到。

原因与修复：

- 引擎的 scene node 自带一个 180° 修正（quad 的 +Z 朝向与 panel 坐标约定相反），
  直接 `setWorldOrientation(identity)` 会把这个修正一并覆盖掉。
  现在在每个 slot 第一次应用时，先用 `XRTransform::getWorldOrientation()`
  读取面板**自然世界朝向** `q_base`，最终朝向为 `q_final = q_base * q_slot`；
  slot 的 identity 就等于“保持原样、正立”。
- 默认测试距离改为 0.55 m、尺寸 0.32×0.20 m，正前方略低于视线，手可直接触到。

真机确认：面板正立、0.55 m 处约 30° 视角，yaw 25° 倾斜正常。

注意：`q_slot` 现在是相对 `q_base` 的增量，yaw 方向可能因 base 的 180° 修正而反向；
抓握旋转映射时按实际方向取反即可。


## 10. ???????????/?????v0.2 ?????

> ?????ABI?CLI ?????? `README.md`??????????/?????????????????

### 10.1 ?????????????/??

- ???????`world = matWorld(u_Model) * boneMatrix * Position`?? XRShell ? `Scene::draw`
  ??????
- ????????? quad ? Chrome ??? `Scene::draw` ??????????????? FBO ?
  ??????? `GL_DEPTH_TEST`???????????????????????????????
  ?????
- ??/?? GL ???
  - `hook_scene_draw` ???? `GL_BLEND` ???`hook_gl_disable` ? `Scene::draw` ????? blended ????
  - ???? `SRC_ALPHA / ONE_MINUS_SRC_ALPHA`?alpha ?? `ONE / ONE`?
  - `draw_panels_gl` ????????????? GL ???blend/depth/cull/scissor/VAO/VBO/program ???
- ??????`PanelCompositor`?SystemExt ???? `SurfaceTexture + EGL pbuffer + FBO + glReadPixels`
  ? `VirtualDisplay` ???? `pt_frame_<panelId>.bin`?64B header `PTFR` + RGBA??payload ?????
  ? 3D quad ??????????/??/?????????????????????

### 10.2 ????????????

- ?? `_ZNK15HandInputSource16getBoneWorldPoseEj` ???? OpenXR joint pose??? pos[3]@0?
  quat wxyz@0xC????? side 16/32??????? `{5,10,15,20,25}`?
- `Hand::update`?`_ZN4Hand6updateEPN7xevol3d5async16xClasicTimeClockEb`?? grip pose + hand scale +
  `Hand+0x94` ?? ModelMat?`Hand+0x18..0x58`???? joint ??????????????? hook
  `Hand::update` ?? ModelMat ?????`persist.pt.hand_mat` ?? 0 ?????
- ???????
  - ?? 2.5cm?`g_tip_ext=-0.025`?????? prev->tip ??????????????????
  - ??/?????????`g_tip_engage=0.002m`?`g_tip_hold=0.010m`??????? 0.012??
  - ?? `persist.pt.tip_ext / tip_engage / tip_hold` ? 400ms ????clamp?
    ext [-0.06, 0.03]?engage >=0.002?hold >= engage+0.004?
- ?????payload ??????????????????????????????
  `pt_touch.bin` ? `pt_tip`?32B?seqlock??SystemExt ???? `panel_id` ??????
  `MotionEvent.obtain(...)` + `setDisplayId(panel.displayId)` ? `InputManager.injectInputEvent` ??
  DOWN/POINTER_DOWN/MOVE/UP/POINTER_UP?

### 10.3 PICO ???? flags?????????

- SystemExt `AppContainer` ???`VIRTUAL_DISPLAY_FLAGS = 32836 = 0x8044`
  = `PICO_2D_APP(0x8000) | SUPPORTS_TOUCH(0x40) | SECURE(0x4)`?
- `VirtualDisplayAdapter.VirtualDisplayDevice.getDisplayDeviceInfoLocked()`?
  `if ((mFlags & 1) == 0) displayDeviceInfo.flags |= 48;`?????
  `FLAG_PRIVATE / FLAG_NEVER_BLANK / FLAG_OWN_CONTENT_ONLY`??? dumpsys ???? flag??
- ???? `0x8045`??? `PUBLIC=1`????? `OWN_CONTENT_ONLY/PRIVATE`????????????
  ?????? / ?? / ? force-stop???`DisplayDevice.mCurrentLayerStack` ??? `0`?
  `mCurrentLayerStackRect=Rect(0,0-4320,2160)`?`mCurrentDisplayRect=Rect(0,80-1280,720)`?
  ?? SurfaceTexture ?????? layer stack 0 ??????? VR ???????????????
- ?? `0x8044` ?????????????????????????????????
  `tv.danmaku.bilibilihd` / ??? `mCurrentLayerStack=29`???? displayId???????

### 10.4 ?? IME ?????InputMethodWindow?

- SystemExt ? IME ?????`InputMethodWindow.createVirtualDisplay("NS_INPUT_METHOD",
  1045, 460, 200, 33101, false)`?? `mVirtualDisplay` ?? `RootAppContainer.mInputMethod` ??
- ??????
  - hook `RootAppContainer.handleInputMethodStatusChangedLocked(int)` after?
  - `RootAppContainer` ? `mInputMethod`?InputMethodWindow???????? `mVirtualDisplay`?
  - ??? `PanelCompositor` ? `inputSurface` ??? `mVirtualDisplay` ? surface???/??
    VirtualDisplay ??? IME ?? 1045?460@200dpi ????
  - ? `panels` ??? panel id=1 ? `imeHost=true` ?? host ?????? chrome / ?? / ?????
  - ????? `mInputMethodFocusApp=null`?`mParentClientId=targetPanel.id`???
    `AppManagerInternal.reparent(imeClientId, targetPanelId)`?`updateVisible(true)`?
  - ??/???`updateVisible(false)`?`hideSystemImePanelDirect()`?`dropImePanel()`?drop/recreate host
    compositor???????????? IME?
  - `DataModule.updateDisplayIdByClientId` / `removeDisplayIdByClientId` ??
    `app_display_id_list`?IME display ??? display ??????
- ???????????????????????????????????????

### 10.5 ??????PICO ??? KeyEvent displayId

- ??? `new KeyEvent(...)` + ?? `setDisplayId` ?? `injectInputEvent` ?? `true` ???????
- ??/?????
  - `ExtPhoneWindowManagerImpl.handleKey` ?? `KEYCODE_BACK (4)`?
    ```java
    if (handkeycode == 4) {
        if (event.getDeviceId() < 100000 && !injectBackKeyDirectly()) {
            return false;
        }
        this.hmdback_KeyAction.handleEvent(event);
        return (this.hmdback_KeyAction.defined == 1 || this.hmdback_KeyAction.enable == 0) ? false : true;
    }
    ```
    ? `processKey` ? `!result && keyCode==4` ?? `-1`????????????? `deviceId=-1`
    ????????? PICO ?? deviceId >= 100000?
  - `WindowManagerExt` ?????deviceId=100001 ? `handleKey result=true` ??????????
  - `KeyEvent` ? 12 ???? `obtain(long,long,int,int,int,int,int,int,int,int,int,String)`
    ?2 long + 9 int + String?????? int ? displayId?? 11 ?????displayId ?? -1??
    ??? 12 ????????? displayId?
  - `PhoneWindowManager.interceptKeyBeforeDispatching` ???? top-focused display ?
    `eventDisplayId != mTopFocusedDisplayId` ?????? `MSG_MOVE_DISPLAY_TO_TOP` ??????
    ?? `Dropping key targeting non-focused display #...`???????????? focused display?
- ?? `makeBackKey`?`KeyEvent.obtain(now, now+30, action, KEYCODE_BACK, 0, 0, 100001, 0, 0,
  SOURCE_KEYBOARD, displayId, null)`?down/up ?? `injectInputEvent(ev, 0)`?
  ???? Activity ????Bilibili VideoDetailsActivity ??????

### 10.6 ????com.pvr.appmanager????? hook

- ????????????? `com.pvr.appmanager.utils.menu.MoreMenusHelper`?
  - `getAllMenus(Object appData, int pos, Predicate isSpecifyType)` ?? `List<MenuBean>`?
  - `createMenu(MenuType, boolean, T, int)` ?? `MenuBean(key, value=StringRes, color, appData, pos)`?
  - `showMoreMenu(...)` inflate `popup_menu_layout`???? MenuBean ? `generateView()`?
    ?? `OSUITextView`?`setTag(menuBean)`?`setText(context.getText(menuBean.getValue()))`?
    `setOnClickListener(listener)`??? `PopupWindow`?
- ?? hook ???
  - `getAllMenus` after?? `AppData` ?? key=`pt_panel_launch`?value=`android.R.string.ok`?
    color=??????pos=? pos??????????? id??? `generateView` ?
    Resources.NotFoundException?
  - `showMoreMenu` after?? `PopupWindow.getContentView()` ??? `tag` ? `MenuBean` ?
    `getKey()=="pt_panel_launch"` ? View?`setText("??????")`?Unicode ????????
    ??? `OnClickListener`?
  - ?? -> `dismiss` -> ?? pt ???? `openapp <pkg>`????? + rename ?? root ????
    EACCES?-> ??? `Activity.moveTaskToBack(true)`?
- ???? APK ? LSPosed scope ?? `com.pvr.appmanager`?scope ???
  `/data/adb/lspd/config/modules_config.db` ? `scope(mid, app_pkg_name, user_id)`?
- **????**???? DB ?????? kill `lspd`???? zygote/system_server ??????
  ?????????? `/proc/uptime`???? system ????????????????

### 10.7 ???? media.swcodec ???? Bilibili ????/??

- ???Bilibili ????????? `VideoDetailsActivity` ??/???????????
  `logcat` ? `Activity stop timeout`?Bilibili ??????
  ```
  main Blocked waiting to lock Class<vq2.d> held by pool-2-thread-18
    -> MediaCodecList.initCodecList -> getCodecCount -> IjkCodecHelper.getBestCodec
  DefaultDispatcher-worker-2 waiting in binder BpMediaPlayerService::getCodecList()
  ```
- `mediaserver` ????? `Codec2Client` ??
  `android.hardware.media.c2@1.0::IComponentStore/software`?????
  `Waited one second for ... IComponentStore/software`?`lshal` ?? OMX ????? media.c2?
- ???????? LSPosed scope ?? `lspd` ???????`media.swcodec`?pid ??? boot?
  ??? hwservicemanager ?? Codec2 software store?? `mediaserver` ??????????
- ??????????root ??
  `setprop ctl.restart media.swcodec`??? `lshal` ??
  `android.hardware.media.c2@1.0::IComponentStore/software`?mediaserver ?????
  Bilibili ???????`MediaCodec: kWhatCodecPerformanceNotify, fps: 30`??
- ???????????/????????????????????????????

### 10.8 Chrome ?????

- ?? bar ???????????`??/?? (4)`?`?? (6)`?`?? (1)`?`?? (2)`?`?? (3)`?
  ???? 1s???? `uProgress`??? 4 ?? `pt_ui.bin` ?? `pressBtn/progress`?
- ?? bar???????????????????????
- ???????/?? bar ??????????????????????? 1s ???
  ?? 10mm ?????transforming ?????????????
- ????? bar ?????? 34mm ???????? 1s ???
- Java `PanelService` ? payload `draw_chrome_for_panel` ?????????
  ?`CH_GAP=0.012`, `CH_BAR_H=0.030`, `CH_BTN_W=0.032`, `CH_EDGE=0.004`, `CH_BTN_GAP=0.004`,
  `CH_BORDER=0.010`, `CH_BADGE_W=0.034`??payload ??? `buttonAt` ??????????
  Java ???????`buttonAt`/`inDragZone`/`inBorderRing`??

### 10.9 ????????

- `/data/local/tmp/deploy_safe.sh`?? cp ?????? `mv` ??
  `/data/user/0/com.picoxr.xrshell/files/libpanelhook.so` ?
  `/data/adb/modules/panel_touch/system/lib64/libpanelhook.so`?chmod 0644??? `pt_guard`?
  ???????? `.so` ??? xrshell SIGSEGV?
- `/data/local/tmp/restart_both.sh`?
  ```sh
  rm -f /data/user/0/com.picoxr.xrshell/files/pt_guard
  kill -9 $(pidof com.picovr.systemext) 2>/dev/null
  kill -9 $(pidof com.picoxr.xrshell) 2>/dev/null
  ```
  ????????????????? 9 ?????
- `/data/local/tmp/start_lspd.sh`??????? lspd ?????????????????????
- ???????`RescueBrick` ?????`pico4_120hz`?`pico_panel_nohit` ????

## 8. PICO OS 5.15.4 差异（PICO 4 Ultra / A921B, sparrow）

分析对象：`/system/priv-app/XRShell/XRShell.apk!/lib/arm64-v8a/libxrshell.so`，
BuildId `0288a7f5c1c1d12e106df9919fa2a77195968893`。以下均可在二进制中复核：

| 项 | 5.13.7 | 5.15.4 |
|---|---|---|
| `Panel` id | `+0x10` | `+0x14`（`addPanel` 的 `ldr w1,[x1,#20]`） |
| `Panel` native layer | `+0x58` | `+0x68`（`createPanel` `str x0,[x21,#104]`，`renderFrame` `ldr x0,[x23,#104]`） |
| `QuadLayer` world w/h | `+0x1b0/+0x1b4` | `+0x2f8/+0x2fc`（`updateLayerSize` / `getQuadFinalSize`） |
| `QuadLayer` transform | `+0x08` | `+0x08`（不变） |
| `XRTransform` sizeof | `0x210` | `0x228`（copy ctor / `_Znwm(0x228)`） |
| `XRTransform` parent | `+0x200` | `+0x218`；copy ctor 会把副本加入父节点 children |
| `HandInputSource` bone array | `+0x788` | `+0x7a0`（`getBoneWorldPose`） |
| `Hand` type | `+0x8c` | `+0xbc`（`Hand::update` `ldr w8,[x19,#188]`） |
| `CreateLayer` | `_ZN13LayerProvider11CreateLayerE11XrLayerType18XrLayerSubtypePicojP11XRTransform` | `_ZN13LayerProvider11CreateLayerE11XrLayerType18XrLayerSubtypePicojP11XRTransformii`（末尾多两个 int） |
| `setPanelVisible` | `_ZN12PanelManager15setPanelVisibleEib` | `_ZN12PanelManager15setPanelVisibleEibi`、`...Eibiifi` |
| 模型渲染 | `_ZN5Scene4drawEv` | 拆分为 `startDraw` / `drawLowLevelContent` / `drawHighLevelContent` / `drawModels` / `endDraw`；深度清理由 `drawModels` 开头完成，`renderBeforModel` 紧随其后，在其前注入面板才能与手模共享深度缓冲 |

payload 通过 `Scene::drawModels` / `renderBeforModel` 等新符号是否存在自动切到 5.15.4 布局，
旧版符号保留为回退。`XRTransform` 拷贝构造在 5.15.4 会把自己挂到源 parent 的 children，
`ensure_own_transform` 拷贝后调用 `removeTransform(parent, copy)` 并恢复 parent 指针，
保持与 5.13.7 副本一致的行为。

Java 侧：`com.bytedance.nativeshell.appmanager.*`（`AppManagerService`、`DataModule`、
`SurfacePanel`、`RootAppContainer`、`InputMethodWindow`）方法/字段均保留；
`com.pvr.appmanager.utils.menu.MoreMenusHelper.getAllMenus` 在 5.15.4 变为 Kotlin
suspend 方法（返回 `Object` 可能为 `COROUTINE_SUSPENDED`），`AppManagerLaunchHook`
增加在 `showMoreMenu` 的菜单 `List` 参数上兜底注入“平板模式启动”项。

真机验证（PICO 4 Ultra / PICO OS 5.15.4，A921B）：
- `pt_debug.txt`：`hooked=0x1ffb`（CreateLayer v2、addPanel、removePanel、destroyPanel、createPanelSurface、fillLayerContent、onFrame、setPanelVisible(int,bool,int)、HandInputSource::updatePose/getIsHighConfidence、Scene::drawModels + renderBeforModel 等全部命中），`frame` 持续增长，`addPanel` 正常缓存 layer。
- 资源库“平板模式启动”发送 `openapp com.omarea.vtools`，PanelService 返回 `ok 8`，创建虚拟屏 `PT_com.omarea.vtools_8` 并启动应用，面板正常绘制。
