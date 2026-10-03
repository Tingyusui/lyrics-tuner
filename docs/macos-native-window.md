# macOS 原生窗口装饰：调研与可行性验证

> 结论（2026-10-04 实测）：**拿得到真正的原生红黄绿，而且不用改上游框架。**
> 路径是"自己建窗口"，见下面第二节；已在分支 `feat/macos-native-ui` 上做成可开关的 PoC，
> 硬证据是启动日志里 `window.isUndecorated = false`。

## 一、问题是什么

Rachel 3.6.1 的窗口是**无边框 + 透明**的：`PlatformApplication.desktop.kt` 里

```kotlin
Window(… undecorated = true, transparent = true …)   // 写死，下游改不了
```

上游 main 换成了新 API，但语义没变：

```kotlin
Window(… decoration = WindowDecoration.Undecorated(), …)   // 依然是 Undecorated
```

后果：macOS 上**拿不到**系统标题栏那三个圆点（以及一切系统级窗口行为：Mission Control
窗口预览、⌥+绿点缩放、贴边分屏、系统 hover 动画）。`ui/MacTopBar.kt` 是自绘的一套"像的"，
尺寸/颜色/间距/悬停/失焦都照 macOS 规格并有测试守着，但它终究不是系统的。

## 二、能走通的路：自己建窗口（不改上游）

框架的 `run()` 不可覆写，但它其实只做三件事：

| 它做的事 | 我们能拿到吗 |
|---|---|
| 建窗口（`undosorated = true`） | 我们自己建一个就行（`WindowDecoration.SystemDefault`） |
| 把内容包进 `ComposedLayout`（Rachel 整套主题） | **public**，可以直接调 |
| 初始化 `LazyReference` / `StartupPool` | `internal`，够不着 —— 但主源码里没人读全局 `app`，所以不影响 |

所以 `app/NativeWindow.kt` 这么做：**自己 new 一个 `TunerApplication` 实例**（构造器是 public），
自己建 `Window(decoration = WindowDecoration.SystemDefault)`，内容调
`app.ComposedLayout { TunerScreen() }`。因为窗口内容由我们写，**不调用**框架的 `TopBar`，
所以不会出现"原生栏 + 自绘栏"两层标题栏。

启用方式（默认关闭，避免影响日常开发）：

```bash
./run.sh -Ptuner.nativeDecoration=true      # 只有 macOS 会走这条路
```

## 三、实测证据（本机 macOS，2026-10-04）

```
[启动] 走【真原生装饰】实验路径（WindowDecoration.SystemDefault）
[启动] 真原生装饰：window.isUndecorated = false（false 才说明系统标题栏在）
```

`isUndecorated = false` = AWT/Compose 建出来的确实是**有装饰**的窗口，即系统标题栏
（含红黄绿）真的在。走框架那条路时这里是 `true`。程序正常启动、界面照常渲染。

## 四、代价与差距清单（要合进 master 之前必须逐条处理）

1. **框架的窗口周边功能都不在这条路上**：托盘 `Tray`、深链 `DeepLink`、圆角/边框绘制、
   `DragArea`（自绘栏的拖拽/双击最大化）、`Fixup` 的两处平台修补
   （Windows 最大化边界、最小尺寸）。原生装饰下"拖拽窗口"由系统负责，反而更对；其余要么自己补，要么接受欠缺。
2. **关闭流程**：PoC 用 `exitApplication`；框架那条路还会 `destroyPoolBefore()` 收尾。
3. **布局高度**：系统标题栏会占掉约 28pt，界面整体下移 —— 离屏渲染的版式断言（1920×1080）不受影响，
   但真机上要给四条轨道重新分配高度（钢琴窗两个八度的可见性要复验）。
4. **实验 API**：`WindowDecoration` 目前在 CMP 1.11 标着 experimental（所以代码里要 `@OptIn`），
   将来签名可能变。
5. **另一个选择是让上游开放一行**：把 `decoration` 从写死改成 `protected open val decoration:
   WindowDecoration = WindowDecoration.Undecorated()`，下游 override 成 `SystemDefault` 即可 ——
   改动最小、最"正统"，但要等上游发版；而我们自己建窗口这条**今天就能用**。

## 五、和自绘那套的关系

- 默认（不加开关）：走框架窗口 + 自绘 `MacTopBar`（本分支现状，`MacTopBarTest` 守着）。
- 加 `-Ptuner.nativeDecoration=true`：走系统原生标题栏，自绘那套完全不参与。
- master：两者都不用，三平台统一框架默认栏（用户 2026-10-04 决定）。
