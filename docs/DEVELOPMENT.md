# OneShade 开发文档

本文介绍构建、Hook、布局、动画和触摸路由。测试步骤见 [TESTING.md](TESTING.md)，签名与发布见 [LSPOSED.md](LSPOSED.md)。运行时实现位于 `app/src/main/java/io/github/ffdvdgd/oneshade/DualShadeHook.java` 与 `SystemUiCompat.java`。

## 1. 目标与不做的事情

目标是在解锁、横屏、通知与 QS 分离模式下，让两个现有原生面板同时出现：左侧是真实通知，右侧是原生控制中心。QS 指 Quick Settings，即快捷设置。

- 不绘制替代通知、不复制通知数据、不使用悬浮窗或通知监听服务。
- 不修改系统 APK、数据库、锁屏认证、通知隐私设置或其他模块配置。
- 不创建常驻服务；模块代码由 LSPosed 加载到 SystemUI 进程。
- 不承诺所有 ColorOS / Oplus 机型与固件均可用；已移除机型白名单并采用通用运行时匹配，但未验证设备仅按现状（as is）提供。
- 不强制所有动画逐帧相同，不修改原生弹簧参数。

## 2. 工程与构建

| 路径 | 职责 |
| --- | --- |
| `app/src/main/java/.../DualShadeHook.java` | 运行时 Hook、状态同步、布局及触摸路由 |
| `app/src/main/java/.../SystemUiCompat.java` | R8 名称／参数重排匹配、字段／方法动态解析与降级辅助 |
| `app/src/main/resources/META-INF/xposed/java_init.list` | 现代 API 入口类声明 |
| `app/src/main/resources/META-INF/xposed/module.prop` | 最低／目标 API 102 与 `staticScope=true` |
| `app/src/main/resources/META-INF/xposed/scope.list` | 静态作用域，仅 `com.android.systemui` |
| `app/src/main/AndroidManifest.xml` / `res/values/strings.xml` | 应用名称与模块描述，不再声明旧 API 元数据 |
| `app/src/debug/` | debug 专用通知测试 Activity 与权限声明 |
| `scripts/recover-device.sh` | 指定设备卸载本模块并重启 SystemUI |
| `.github/workflows/build.yml` | debug / release 构建及 lint，不签名、不部署 |

构建配置：Gradle 8.13、Android Gradle Plugin 8.13.2、Java 源码级别 17、minSdk 35、compile / target SDK 36。推荐使用 JDK 21。`io.github.libxposed:api:102.0.0` 使用 `compileOnly`，运行时由框架提供。

```sh
export ANDROID_HOME='/你的/Android/SDK'
export PATH="$ANDROID_HOME/cmdline-tools/latest/bin:$ANDROID_HOME/platform-tools:$ANDROID_HOME/build-tools/36.0.0:$PATH"
sdkmanager 'platforms;android-36' 'build-tools;36.0.0'
./gradlew :app:assembleDebug :app:assembleRelease :app:lintDebug :app:lintRelease --console=plain
```

Windows 使用 `gradlew.bat`。首次构建需要访问 Google Maven、Maven Central 及 Gradle 分发服务；CI 同时校验 Wrapper、构建两个变体并运行 lint。

| 产物 | 用途 |
| --- | --- |
| `app/build/outputs/apk/debug/app-debug.apk` | 本地 debug 签名，包含测试 Activity |
| `app/build/outputs/apk/release/app-release-unsigned.apk` | 无测试组件、未签名，不能直接安装 |
| GitHub Release 的 `OneShade-v*.apk` | 维护者正式签名，可安装 |
| `app/build/reports/lint-results-*.html` | 两个变体的静态检查报告 |

安装调试包后需要重载 SystemUI；模块不支持热替换。debug 与正式包签名可能不同，不能直接覆盖安装。CI 只做构建和静态检查，不替代实机测试。

## 3. 加载与兼容边界

入口继承 `XposedModule`，在 `onPackageReady` 使用最终应用 ClassLoader，仅检查包名 `com.android.systemui`，不检查 `Build.MODEL`、固件或 SystemUI 的精确版本。先按能力探测核心 Oplus 分离模式类与触摸处理器；缺失时直接记录日志并保持静默，不安装任何 Hook。注册 Hook 后，在页控制器的 `onInit` **完成之后**动态解析控制器、视图与方法句柄，创建 `DualShade` 并记录实际设备型号、API 与 SystemUI 版本。

初始化前 `shade` 为 `null`，联动 Hook 不启动双栏。方法匹配支持 R8 合并／改名产生的 `$N` 数字后缀（同时排除 `$default`、`$lambda$N` 等合成桥接）以及参数顺序与重载变化：核心 Hook（`onInit`、两路展开进度、互斥收起保护、触摸路由）缺失时立即报错并撤销全部已注册 Hook；可选优化或具备回退路径的 Hook（如上滑提前收起、独立 QS fling、重复状态图标隐藏等）缺失时记录警告并自动降级，避免不必要地阻断其他设备。字段与调用句柄在 `DualShade` 构造阶段解析并缓存，不引入旧 Xposed API 兼容桥。

`module.prop` 声明最低／目标 API 102 和 `staticScope=true`，`scope.list` 仅包含 `com.android.systemui`。框架不允许扩展作用域，用户仍需启用模块和系统界面。

`DualShade.active()` 动态要求：

1. 当前实例没有被错误处理禁用。
2. 当前资源配置是横屏。
3. 锁屏未显示（优先匹配 pager 的 `isKeyguardVisible` / `isKeyguardVisible$N`，缺失时依次回退到 `NotificationPanelViewController` 的 `isKeyguardShowing` / `isOnKeyguard`、`mBarState != 0` 与 `KeyguardManager.isKeyguardLocked()`）。
4. 分离模式已开启（优先读取 `separateNotificationAndQSState`，缺失时按包含 `getEnableSeparateNotificationAndQS` / `isEnableSeparateNotificationAndQS` 的字段或直接方法解析，兼容 `StateFlow`/`LiveData` 与直接返回 `boolean`）。

Android 15（API 35，ColorOS 15 引入分离模式）是安装下限。其他设备与新固件按现状提供，私有 API 变化通过通用探测与降级尽量兼容；已测基准环境见[验证记录](TESTING.md#验证记录)。

## 4. 控制器、视图与调用关系

```diagram
┌────────────────────────────┐
│ Oplus pager / touch / fling│
└─────────────┬──────────────┘
              ▼
┌────────────────────────────┐
│ DualShadeHook / DualShade  │
│ conditions, routing, start │
└───────┬───────────┬────────┘
        ▼           ▼
┌──────────────┐ ┌───────────────────────┐
│ Notification │ │ OplusSeparateQSManager│
│ controller   │ │ native plugin / QS    │
└───────┬──────┘ └───────────┬───────────┘
        ▼                   ▼
┌──────────────┐ ┌───────────────────────┐
│ Native rows /│ │ Native tiles / sliders│
│ list springs │ │ and native springs    │
└──────────────┘ └───────────────────────┘
```

源类及核心对象：

- `com.oplus.systemui.separate.OplusPanelViewPagerController`：拥有两页根视图、通知控制器、QS manager、分离模式状态及触摸处理器。
- `com.android.systemui.shade.NotificationPanelViewController`：通知展开、收起、fling 和可见性生命周期。
- `com.oplus.systemui.separate.OplusSeparateQSManager`：控制原生 QS 插件的展开、收起和触摸分发。
- `com.oplus.systemui.plugins.qs.animator.QSPanelAnimatorManager`：接收 QS 原始触摸目标及 fling，不由模块重写弹簧输出。
- `notification_container_parent`：需要移动的通知内容容器。
- `notification_stack_scroller`：原生通知列表，用于通知行命中。
- `personal_tiles_container`：右栏静态起点，决定左侧可用空间。
- `simple_qs_footer/quick_qs_status_icons`：延迟加载的重复左侧图标组。
- `simple_qs_footer/simple_qs_fake_status_layout` 与 `simple_qs_fixed_fake_status_layout`：通知侧冗余假状态栏帧，双栏期间隐藏以免与控制中心无缝状态栏冲突或随通知左移。
- `qs_quick_entrance_container/qs_date_container` 与 `qs_status_bar_container_layout/qs_carrier_text`：右侧重复时钟／日期星期与重复运营商文字，双栏期间以 `INVISIBLE` 隐藏。

## 5. Hook 表

下列名称为 Oplus / AOSP SystemUI 私有 API；运行时通过 `SystemUiCompat` 自动兼容 `$N` 数字后缀、父类继承与 R8 参数重排，并按必需／可降级分层处理。

| 所属类／方法 | 阶段 | 用途与兼容策略 |
| --- | --- | --- |
| pager `onInit` | after | 必需；捕获完成初始化的对象，重初始化前先清理旧实例并记录实际 SystemUI 版本 |
| pager `updateQSExpandFraction` / `updateNotifyExpandFraction` | before + after | 必需；按 `float` 参数位置匹配，在原始回调内抑制互斥收起，之后保存进度并联动 |
| notification `fling` | before | 按参数签名自动识别 `expand` 布尔参数（兼容标准 AOSP 与 R8 重排）；初始双通道跟手下拉抬手时按控制中心展开／取消判定统一方向；缺失时回退到 `notifyNTEndMotionEvent` / `collapse` |
| QS animator `onFling` | before | 按 `boolean` 参数位置匹配；初始双通道跟手下拉期间记录控制中心的展开／取消判定，常规关闭或非触摸展开时触发联动；类或方法缺失时回退到 `notifySeparateQSEndMotionEvent` 与 `collapseQSPanel` |
| QS animator `onTouchMove` | before | 可选优化；仅在同时匹配 `getDefaultSettingEngine()` 时启用，异常时仅关闭提前联动 |
| pager `notifySeparateQSEndMotionEvent` / `notifyNTEndMotionEvent` | before + after | 展开结束时抑制第二套互斥收起策略；未挂上独立 fling Hook 时兼作收起回退触发 |
| notification `collapseNotifPanelWithoutAnimate` / QS manager `collapseQSPanel` | before | 至少匹配其一；在展开回调深度大于 0、双通道初始下拉或展开同步期间按返回类型安全返回默认值阻止互斥收起 |
| pager `getDownOnQsArea` | before | 可选；适用状态下初次左右下拉均先走原生控制中心入口，由控制中心未平移的 `separateqs_fake_status_layout` 接管状态栏无缝过渡 |
| QS `SeparateQSHost.getNtIsFullCollapsed` | before | 按原内部类名→所有内部类→QS 自身／字段类型→顶层类依次探测；双栏可见或双通道初始下拉期间返回 `true`，避免通知状态阻断控制中心拖拽、状态栏无缝动画与磁贴点击 |
| notification `updateVisibility`（含 `$N`） | after | 自动匹配任意 `$N` 后缀及父类声明；刷新共存布局或恢复原布局 |
| pager `updateNotificationPanelAlpha` | before | 自动定位 `float` alpha 参数位置；双栏及双通道初始下拉期间避免页控制器隐藏通知页 |
| `OplusPanelViewPager.dispatchTouchEvent` | before | 优先使用当前面板自身声明的 `(MotionEvent) -> boolean`，在原生选页和横滑检测之前分发双栏手势 |
| pager `TouchHandler.onInterceptTouchEvent` / `onTouchEvent` | before | 仅在面板没有独立分发入口时使用；按原内部类名→内部类扫描→字段类型扫描定位。两种入口均不可用时停用模块 |

“before / after”指 interceptor 中 `chain.proceed()` 前后的逻辑。展开回调深度使用 `try/finally` 成对增减；跳过原方法直接返回，修改参数则复制参数数组后 `chain.proceed(args)`。

## 6. 状态与原生动画

以下字段只存于 SystemUI 内存，不写磁盘：

| 字段 | 含义 |
| --- | --- |
| `notifyFraction` / `qsFraction` | 两栏独立的原生展开进度，不用于逐帧驱动另一栏 |
| `dualVisible` | 当前需要双栏共存 |
| `closing` | 已启动联动收起，避免反复启动同一关闭动画 |
| `syncing` | 调用另一栏原生入口时的重入保护 |
| `expansionCallbackDepth` | 只在原始展开／展开方向手势结束回调内屏蔽互斥收起 |
| `leader` | 最近联动或触摸的栏；退出适用状态时决定关闭哪一栏，不是帧进度来源 |
| `routingTouch` | 在 ACTION_DOWN 决定是否接管此次手势，避免中途截断初始展开 |
| `touchOnQs` / `dispatchingQs` | 固定展开后手势的目标及控制上滑提前收起触发范围 |
| `openingDualTouch` / `openingQsFling*` | 标记收起态顶部下拉的双通道同步分发状态，并在抬手时按控制中心判定对齐两侧 fling 方向 |

展开的调用顺序：

1. 顶部任一侧下拉走原生控制中心入口（`getDownOnQsArea` 返回 `true`），由控制中心原生 `separateqs_fake_status_layout` 处理顶部状态栏无缝过渡。
2. 当两栏处于收起态收到 `ACTION_DOWN` 时，在控制中心原生接收触摸事件的同时，将克隆后的同一组原生 `MotionEvent` 流同步分发给 `notificationPanelView`，使左右两栏与背景模糊均原生跟手移动，不在首像素抢跑 `expand(true)`。
3. 抬手（`ACTION_UP` / `ACTION_CANCEL`）时，记录控制中心 `QSPanelAnimatorManager.onFling` 的展开／取消判定，并在 `NotificationPanelViewController.fling` 中对齐方向；若某侧未产生触摸 fling（如极短手势或非触摸触发的桌面下滑），自动回退到原生 `expand(true)` / `collapse(...)` 同步。
4. 两套原生动画各自更新，模块只处理共存、位置、重复元素隐藏与触摸路由。

关闭时，通知 `fling` 或 QS `onFling` 给出 expand=false。模块调用另一栏的通知 `collapse(false, 1f, cause)` 或 `collapseQSPanel(true, true, false, null)`。前者的 false 是“不延迟”，不是“禁用动画”；后者第一个 true 是使用动画。

空白上滑还要提前处理：QS 已在拖动阶段收起，若等 ACTION_UP 才联动通知，就会明显滞后。因此只在 `dispatchingQs` 期间读取 `onTouchMove` 的**输入目标**；开放手势条件下目标低于 `getDefaultSettingEngine()` 时启动一次通知原生收起。这里没有取 QS 动画输出作为通知动画输入。

通知 `expand(true)` 在全局布局前会发出零高度更新，`mInstantExpanding` 对应的通知零进度不会被当成普通关闭处理。两个原生进度都不大于 0 时才清除共存和 closing 标记。

**同步的是启动意图，不是相同曲线、时长或逐帧进度。** 不使用自定义 `ValueAnimator`，不手动调用弹簧 `skipToEnd`、`trySetCurrValue`，不强制卡片／开关始终可见。顶部页之间的横向切换位置和页透明度仍受共存 Hook 约束；各栏内部的原生位移、缩放、透明度、错峰显示和回弹由厂商代码负责。

## 7. 布局与重复 UI

`layoutLeft(view)` 将静态 `getLeft()` 与祖先滚动偏移累加到 pager 坐标，不使用含动画变换的屏幕坐标（当目标视图不在 pager 子树内时以窗口根对齐）。右栏边界优先读取 `personal_tiles_container` 的布局起点加左 padding；若该 ID 不存在，依次回退到常见 QS 容器 ID、基于 `qsPanelView` 右侧可见块的几何扫描以及屏幕中线。

实际布局计算只使用右栏边界、原生通知列表宽度与静态布局起点：当 `notification_stack_scroller` 宽度小于整屏时直接以其实际卡片宽度居中并对左边界做 `>= 0` 裁剪（兼容窄横屏）；若列表本身为整屏容器则回退为按 `content` 整体平移：

```java
float rightBound = rightColumnLeft();
float translationX;
if (stack.getWidth() > 0 && stack.getWidth() < pagerView.getWidth() * 0.9f) {
    float targetStackLeft = Math.max(0f, (rightBound - stack.getWidth()) * 0.5f);
    translationX = targetStackLeft - layoutLeft(stack);
} else {
    float targetLeft = (rightBound - content.getWidth()) * 0.5f;
    translationX = targetLeft - layoutLeft(content);
}
content.setTranslationX(translationX);
```

容器宽度、通知数据和垂直排列不变。普通关闭仍保留居中位置，避免末帧恢复原 X 带来横向跳动；只有退出适用状态或错误禁用时调用 `restore()`。

通知侧简单标题区与控制中心顶部容器在 `onInit` 后才膨胀，因此重复元素均延迟查找并记录原始可见性／位移，双栏期间以 `View.INVISIBLE` 隐藏（不改变原有布局尺寸与无缝动画对齐目标）：

- 左侧通知区：隐藏 `simple_qs_footer/quick_qs_status_icons`（保留左侧时钟、日期、运营商和通知设置按钮），屏蔽 `simple_qs_fake_status_layout` / `simple_qs_fixed_fake_status_layout`（含通用 `*FakeFrame` 回退）的冗余假状态栏子视图，并对 `keyguard_header` 做反向 `translationX` 补偿。
- 右侧控制中心：隐藏 `qs_date_container` / `oplus_qs_clock` / `oplus_qs_date`（含通用 `QSClock` / `QSDate` 回退）的重复时钟与日期星期，以及 `qs_status_bar_container_layout` 内的 `qs_carrier_text`（含单子容器与 `CarrierText` 回退），保留编辑／设置／更多按钮与右上角状态图标。

`restore()` 恢复通知容器与 `keyguard_header` 原 X 位移以及所有隐藏视图的原始可见性。

## 8. 触摸命中与生命周期

两个页根视图覆盖整屏，即使空白也会抢事件。ColorOS 17 的 `TouchHandler` 会选择目标页并将事件送入 `OplusAxisSwipeDetector`。模块在当前 `OplusPanelViewPager` 入口接管双栏手势，让横滑只作用于按下时命中的内容。两种入口只安装一种，启动日志中的 `touch=` 记录实际入口。

收起态的初始顶部下拉通过双通道同步分发让两侧原生跟手展开；双栏已经出现后的新 `ACTION_DOWN` 才启用模块的左右分栏触摸路由。

- 右栏或两侧空白：交给 QS manager 的原生 `dispatchTouchEvent`，复用轻点、上滑关闭和原生开关处理。
- 实际通知行：由原生 stack 的 `getChildAtPosition` 判断，保留点击、划除和滚动。
- 可操作的通知标题／页脚：递归检查可见、启用、点击或长按能力及全局可见矩形。
- 通知触摸：复制 MotionEvent，将屏幕坐标减去内容容器的实际屏幕位置，分发给通知容器，最后 recycle 副本。
- 同一个手势流固定目标；ACTION_UP / ACTION_CANCEL 清理接管标记。

这也绕过通知页原有的居中 QS 命中区，而不是修改通知行内部监听器。`getNtIsFullCollapsed` 豁免覆盖双栏共存及双通道初始下拉阶段，使控制中心的无缝状态栏过渡与磁贴点击不受通知展开状态干扰。

## 9. 故障处理与适配新固件

`fail(error)` 写 Android Log 和框架日志，清空 `shade`，撤销所有本模块 Hook，禁用当前实例并恢复可恢复的布局属性。现代 Hook 使用 protective 异常模式，不把模块的反射错误当作正常原生执行结果。这不能保证所有系统故障都可恢复，Root / ADB 恢复路径仍有必要。

适配新固件时：

1. 记录型号、API、完整固件、SystemUI 版本和 LSPosed 版本，保留 USB 与恢复入口。
2. 从自己设备提取并在本地分析 SystemUI 及其 QS 插件；不要上传厂商 APK 或反编译源码。
3. 逐项核对类、字段、资源、方法签名和每个布尔参数的语义，包含两处手势结束互斥策略。
4. 检查原生动画入口、布局回调、页共存策略、触摸坐标和锁屏边界；通过实际 API 兼容性适配，而不是新增固件白名单。
5. 用[测试矩阵](TESTING.md#测试矩阵)覆盖左右入口、关闭路径、通知交互和不适用状态。
6. 记录未验证项与失败项，更新兼容表后再发布。

不要为消除视觉延迟，将“已经插值的进度”喂给另一条原生弹簧；这会形成二次滤波。不要用全局禁用动画、强制卡片可见或整体 alpha 来掩盖不同动画阶段。

## 来源与许可

调研过 LuckyTool 和 [Oxygen Customizer](https://github.com/DHD2280/Oxygen-Customizer)，后者的 Oplus Hook 方式提供参考。本项目以设备实际私有 API 为准，没有直接移植其完整模块；本仓库不分发厂商实现代码。

本项目采用 [MIT License](../LICENSE)，Copyright (c) 2026 FFDVDGD；使用或再分发时须保留许可证要求的版权与许可声明。

Gradle Wrapper 的脚本与 JAR 保留原有 Apache-2.0 声明，libxposed API 仅为 `compileOnly` 依赖、不打包进 APK。MIT 不替代第三方组件的原有许可，也不授予厂商 APK 或反编译实现代码的分发权。
