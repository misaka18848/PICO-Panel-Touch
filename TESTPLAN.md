# panel_touch 真机验证计划与回归结果

原理与实现见 `README.md` / `ANALYSIS.md`。测试设备：PICO 4（OS 5.13.7，通过
`adb connect <device-ip>:5555` 连接）。
设备当前模块为启用状态；`RescueBrick` 保持启用；避免整机 reboot。

## 0. 准备

```powershell
$dev = "<device-ip>:5555"
adb connect $dev

# 如果刚更新 APK / payload：
adb -s $dev install -r java\PanelTouch.apk
adb -s $dev push system\lib64\libpanelhook.so /data/local/tmp/libpanelhook.so
adb -s $dev shell "su -c 'sh /data/local/tmp/deploy_safe.sh'"
# 重启 systemext + xrshell（会清掉现有面板，需重新创建）
adb -s $dev shell "su -c 'sh /data/local/tmp/restart_both.sh'"
Start-Sleep 9
adb -s $dev shell "input keyevent 224"
```

- 预期 `pidof com.picoxr.xrshell` / `pidof com.picovr.systemext` 均存活；
  `pt_debug.txt` 首行有 `hooked=0x1ffb`。
- 确认 / 修复媒体服务（若做过 LSPosed 软重启）：

```powershell
adb -s $dev shell "su -c 'lshal | grep media.c2'"
# 若无输出：
adb -s $dev shell "su -c 'setprop ctl.restart media.swcodec'"
```

- 控制面 APK 的 LSPosed scope 需包含：`com.picovr.systemext`、`android`、`com.pvr.appmanager`。

## 1. 面板创建 / 显示 / 渲染

| 步骤 | 预期 | 状态 |
|---|---|---|
| `pt create 4013 1280 800 200 main` | 返回 `ok <id>`；`pt list` 有 display=xx visible=true | 已验证 |
| `pt launch <id> com.misaka.touchtest`，`pt anchor <id>` | 面板出现在前方、正立、可世界锚定；多余头部移动不再跟随 | 已验证 |
| 手放到面板前 / 后 / 透过半透明手模 | 前：系统手模盖住面板；后：被面板遮挡；半透明处能看到面板画面 | 已验证 |
| 面板显示后 `screencap` | 面板内容、上下 bar 正常，无首页残留/穿透 | 已验证 |
| `dumpsys display` 看面板 display | `FLAG_SECURE, FLAG_PRIVATE, FLAG_NEVER_BLANK, FLAG_OWN_CONTENT_ONLY`，`mCurrentLayerStack == displayId` | 已验证 |

## 2. 手追触控与触点对齐（TouchTest）

创建 TouchTest 面板：`pt openapp com.misaka.touchtest`（或 `pt create` + `launch`）。

| 步骤 | 预期 | 状态 |
|---|---|---|
| 指尖从远处靠近面板 | 距离恰好 2mm 左右才出现触点/按下（不会提前几厘米触发） | 已验证（`tip_ext=-0.025`） |
| 指尖按在面板上拖动 | 触点与视觉指尖对齐；坐标 `(u,v)` 与画面一致 | 已验证 |
| 轻点按钮/列表项（有轻微手抖或按入时指尖角度变化） | 不产生 `ACTION_MOVE`，应用识别为点击/长按，不误判为滑动/滚动 | 已实现 tap slop（默认 6mm），待手势回归 |
| 按下后移动超过 `persist.pt.tap_slop_mm`（默认 6mm） | 正常进入拖动/滑动且连续跟随，无粘滞/明显延迟 | 已实现，待手势回归 |
| `setprop persist.pt.tap_slop_mm 4..10` | 1 秒内生效，点击/拖动阈值可热调 | 已实现 |
| 双手多指同时点击/拖动 | 多点触控正常，无丢点/粘点 | 已验证 |
| 参数热调 | `setprop persist.pt.tip_ext/tip_engage/tip_hold` 后 400ms 内生效，无需重启 | 已验证 |
| 手在面板上方悬停 | 仅在触发距离外不产生 DOWN；悬停指示/高亮合理 | 已验证 |

当前参数：`tip_ext=-0.025`（沿末节指骨反向外推回退 2.5cm）、`tip_engage=0.002`、`tip_hold=0.012`（源码默认 0.010）、
`tip_back_far=0.10`、`tip_rearm=0.015`、`tip_lost_ms=10`。

### 2.1 穿面按住 / 后方拖动（状态机）

| 步骤 | 预期 | 状态 |
|---|---|---|
| 从前方按入面板并继续穿过平面（不抬起） | 保持 `DOWN`，不产生 `UP`；面板上的 pressed 触点指示持续 | 已实现，待手势回归 |
| 保持按住状态下在面板后方平面内移动手指 | 持续产生 `MOVE`，应用发生拖动；不出现新的 `DOWN` | 已实现，待手势回归 |
| 穿过面板后在后方把手指抬回前方并离开 `+tip_hold` | 只产生一次 `UP`，整个过程只有 1 次 `DOWN/UP`，不再被判成两次点击 | 已实现，待手势回归 |
| 穿过面板继续推深超过 `-tip_back_far` | 释放（`UP`）；再抬手回穿前方不会触发新 `DOWN`，需回到前方 `> +tip_rearm` 后再靠近才触发 | 已实现，待手势回归 |
| 按住时跟踪短暂丢失（1 帧，≤10ms） | 保持按下，恢复后继续同一指针拖动，无 `UP`/重复 `DOWN` | 已实现，待手势回归 |
| 按住时跟踪丢失超过 10ms | 自动释放一次 `UP`；恢复后靠近平面需先回到前方重新 re-arm，不能立即二次点击 | 已实现，待手势回归 |
| 多面板相邻/重叠时按下并移动 | 指尖粘滞在当前面板，不跳到另一面板产生额外 DOWN/UP | 已实现，待手势回归 |
| App 触控被 Chrome/移动/调整/锁定抢占 | 应用收到 `ACTION_CANCEL` 而不是 `ACTION_UP`，无 ghost click | 已实现，待手势回归 |
| xrshell 触摸帧停止更新 >250ms（模拟异常） | Java 看门狗自动 `ACTION_CANCEL` 并清理指针 | 已实现 |

## 3. Chrome 与交互（最终版）

顶部 bar（自左向右）：**调整/缩放 / 重置 / 返回 / 关闭 / 锁定**；底部 bar：全宽带握柄拖动区。

| 步骤 | 预期 | 状态 |
|---|---|---|
| 底部拖动条内单手捏合拖动 | 面板跟随手平移；释放后停止 | 已验证 |
| 长按顶部“调整”1s | 显示进度环；进入调整模式：顶部/底部 bar 隐藏，仅保留顶部原位置高亮“调整”按钮，边框高亮，内容触控被屏蔽 | 已验证 |
| 调整模式四角双手捏合 | 面板缩放（0.18m..0.80m）+ 平移，不旋转 | 已验证 |
| 调整模式非角边框双手捏合 | 面板 3D 旋转 + 平移 | 已验证 |
| 调整模式再长按高亮“调整”按钮 1s | 退出调整模式，恢复内容区触控与上下 bar | 已验证 |
| 长按“重置”1s | 恢复默认宽 0.32m/默认姿态并重新世界锚定 | 已验证 |
| 长按“锁定”1s | 顶部 bar 收起为右上角小锁徽标（不可误触面板按钮） | 已验证 |
| 长按小锁徽标 1s | 解锁，恢复完整 bar | 已验证 |
| 长按“返回”1s | 向面板 display 注入 BACK，应用返回上一页 / 退出（见 §5） | 已验证 |
| 长按“关闭”1s | 面板消失，面板内启动过的所有应用被 force-stop，IME 隐藏清理，首页正常显示，无黑屏/崩溃 | 已验证 |

## 4. 面板模式启动与资源库 hook

1. 打开资源库（`com.pvr.appmanager`，桌面或 `am start -n com.pvr.appmanager/com.pvr.appmanager.AllAppActivity`）。
2. 在“全部/应用”列表长按任意已安装应用图标。
3. 弹出菜单最后应出现 **平板模式启动**（中文正常，无问号）。

| 步骤 | 预期 | 状态 |
|---|---|---|
| 长按应用图标 | 菜单包含“平板模式启动”，点击不报“权限不足” | 已验证 |
| 点击“平板模式启动” | 在资源库退回后台的同时，新面板创建并启动该应用（默认 1280×800@200，type=4013） | 已验证 |
| 同一应用再次点击 | 复用已有面板（`doOpenApp` 查找 `lastPkg`） | 已验证 |
| 从资源库启动 TouchTest / ImeTest | 面板内应用正常显示、可手追触控 | 已验证 |
| 应用启动中 / 强杀 / 崩溃 | 面板保持黑屏或最后内容，**不显示左右眼主画面/递归画面**（`0x8044` 修复） | 已验证 |
| 关闭面板 | 资源库任务仍在后台可见，可重新打开 | 已验证 |

## 5. 返回键专项

- 通过顶栏“返回”长按或 `pt back <id>` 测试：
  - 普通 Activity（TouchTest）：按返回后 Activity 结束，面板显示黑屏/空，不显示左右眼画面。
  - Bilibili：播放页按返回回到 Bilibili 首页。
- 预期日志：`PTPanelJava: inject back display=<d> ok=true,true`；
  `WindowManagerExt: handleKey result=true, ... deviceId=100001, displayId=<d>`。
- 已知注意：PICO 对非 top-focused display 的 key 会先触发
  `MSG_MOVE_DISPLAY_TO_TOP` 并丢弃首击（多面板时先确保目标面板为当前 focus display）。

## 6. 系统 IME 键盘面板

测试 App：`com.misaka.imetest`（`pt launch <panelId> com.misaka.imetest`，会自动聚焦并弹 IME）。

| 步骤 | 预期 | 状态 |
|---|---|---|
| 打开 ImeTest | EditText 聚焦，系统 IME 面板显示在应用面板下方（带独立上下 bar） | 已验证 |
| 手追点击键盘字母 | 落点正确，能输入文字，日志 `PTImeTest: TEXT='...'` | 已验证 |
| 手放在键盘前 / 后 | 系统手模在键盘前显示，键盘在前时被遮挡 | 已验证 |
| 拖动 / 调整 / 旋转 / 缩放 / 重置键盘 | 独立调整键盘位置、尺寸、角度；重置恢复默认在应用下方面板 | 已验证 |
| 切换焦点/关闭 IME | IME 隐藏时 drop/recreate host compositor，再次弹出正常 | 已验证 |
| 关闭测试应用面板 | IME 面板隐藏、IME host 清理、应用进程被杀、首页正常 | 已验证 |

## 7. Bilibili 视频播放

前提：`lshal | grep media.c2` 必须包含 `IComponentStore/software`（否则执行
`setprop ctl.restart media.swcodec`）。

| 步骤 | 预期 | 状态 |
|---|---|---|
| 资源库/`pt openapp tv.danmaku.bilibilihd` 打开面板 | 正常显示 Bilibili 首页；启动期间不出现左右眼画面 | 已验证 |
| 点击视频卡片 | 进入 VideoDetailsActivity，播放正常（logcat MediaCodec fps 30），不卡死/不闪退 | 已验证 |
| 播放中按顶栏返回 | 回到 Bilibili 首页，应用不退出 | 已验证 |
| 播放中关闭面板 | Bilibili 各进程被结束，面板销毁干净 | 已验证 |

## 8. 多面板并行/重叠回归

| 步骤 | 预期 | 状态 |
|---|---|---|
| 连续创建 4 个面板（可 `pt create 4013 960 600 200 pN`，分别 `pose`/`size`/`launch`） | 4 个面板都在场景中，各自显示对应应用，可分别触控/移动/调整 | 已验证（创建/列表/渲染） |
| 面板内容相互重叠 | 按世界深度正确遮挡（与手模一致） | 已验证 |
| 分别长按关闭某一个面板 | 只结束该面板启动的包，不影响其它面板 | 已验证 |
| 面板切换为 head-relative / anchor | `pt follow` / `pt anchor` 行为正确，互不影响 | 已验证 |

## 9. 进程安全与回滚

- 不要直接 `cp` 覆盖运行中 `.so`；使用 `/data/local/tmp/deploy_safe.sh`。
- 不要 kill LSPosed `lspd`（会软重启 zygote/system_server 导致首页黑屏转圈）；如已发生，
  等系统恢复后执行 `setprop ctl.restart media.swcodec`。
- 重启进程：
  ```powershell
  adb -s $dev shell "su -c 'sh /data/local/tmp/restart_both.sh'"
  ```
  该脚本先删 `pt_guard` 再 kill systemext + xrshell；两者自动拉起。
- 若出现 xrshell 崩溃/无法 hook：
  - 检查 `pt_debug.txt` 首行 `hooked` 位掩码与 `layers`；
  - 检查 logcat `PTPanel : payload loaded` / `previous hook attempt ... staying inert`；
  - 确认 `persist.pt.enable=1`，必要时删 `pt_guard` 后重启两进程。
- 完全回滚：
  ```powershell
  adb -s $dev shell "su -c 'setprop persist.pt.enable 0; touch /data/adb/modules/panel_touch/disable'"
  ```
  之后重启 systemext/xrshell 即可停止注入（不需要整机重启，除非需要恢复开机行为）。

## 10. 判定标准（全部满足视为通过）

1. 手模前后遮挡/半透明正确；面板内容正常渲染。
2. 手追触点与指尖对齐，真实接触才触发，多指/键盘输入正常。
3. 顶栏五按钮（调整/重置/返回/关闭/锁定）长按 1s 行为正确；底部全宽拖动条移动正常。
4. 调整模式缩放/旋转/平移正确且内容触控被屏蔽，退出后恢复。
5. 返回可作用于普通应用与 Bilibili 播放页；关闭面板清理所有应用/IME 且首页正常。
6. 资源库长按菜单显示“平板模式启动”，点击创建/复用在面板中启动应用。
7. 应用启动中/崩溃后不出现左右眼/递归画面。
8. Bilibili 视频播放、返回、关闭均正常，MediaCodec 正常运行。
9. 全流程无 `FATAL`/`SIGSEGV`/无响应崩溃，`RescueBrick` 保持启用，无需整机 reboot。
