# OneShade

**通知在左，控制中心在右。**

[![Build](https://github.com/FFDVDGD/OneShade/actions/workflows/build.yml/badge.svg)](https://github.com/FFDVDGD/OneShade/actions/workflows/build.yml)
[![Release](https://img.shields.io/github/v/release/FFDVDGD/OneShade)](https://github.com/FFDVDGD/OneShade/releases/latest)
[![License: MIT](https://img.shields.io/badge/License-MIT-blue.svg)](LICENSE)

OneShade 是面向 ColorOS 的 LSPosed 模块，让支持通知与控制中心分离模式的设备在横屏时同时显示两栏，保留系统原生交互与动画。

![原生双栏效果，个人信息已遮挡](docs/images/dual-shade.png)

## 功能

- 从顶部任一侧下拉，同时展开两栏。
- 通知在左侧居中，支持点击、划除、展开和滚动。
- 保留原生控制中心按钮、滑块及两栏跟手动画，隐藏右侧重复时钟／日期／运营商与左侧重复状态图标。
- 点击或上滑两侧空白处关闭；竖屏和锁屏保持原生界面。

## 使用要求

- ColorOS（Android 15 及以上），并开启通知与控制中心分离模式。
- 已 Root，并安装支持 **Xposed API 102** 的 LSPosed。

仅在 OPD2413（ColorOS 16.1 / Android 16）上完成实机验证。模块已移除强制机型校验，并在运行时按实际系统界面结构动态匹配接口；其他机型与固件按现状（as is）提供，不保证可用性。遇到不兼容的 SystemUI 时，模块会自动停用并回退原生行为。

## 下载与安装

1. 从[官方分发仓库](https://github.com/Xposed-Modules-Repo/io.github.ffdvdgd.oneshade/releases/latest)或[源码仓库](https://github.com/FFDVDGD/OneShade/releases/latest)下载并安装 APK。
2. 在 LSPosed 启用“平板双栏控制中心”，确认作用域中的“系统界面”已启用。
3. 保存当前操作后重启系统界面，或重启设备。
4. 开启系统的通知／控制中心分离模式，横屏后从顶部下拉。

模块没有桌面图标，不需要额外授予通知读取或悬浮窗权限。

**从 0.4.1 或更早版本升级：** 0.5.0 已更改包名，请先停用并卸载旧模块 `io.github.opd2413.ctrlcenter`，再安装新包；不能覆盖升级。

## 注意事项

- 极快速收起后立即下拉，可能无法展开；两栏原生动画的结束时刻可能不同。
- 修改系统界面存在兼容风险。安装前保留已授权 USB ADB 和可用的 Root 恢复方式。
- 出现异常时，先在 LSPosed 停用模块并重启系统界面；无法操作时参见[故障排查与恢复](docs/TESTING.md#故障排查与恢复)。

## 反馈与文档

通过 [Issues](https://github.com/FFDVDGD/OneShade/issues) 反馈问题，请附设备型号、系统／框架／模块版本和复现步骤；日志与截图请先脱敏。

- [更新记录](CHANGELOG.md)
- [开发文档](docs/DEVELOPMENT.md)
- [测试与故障排查](docs/TESTING.md)
- [签名与发布维护](docs/LSPOSED.md)

## 许可

[MIT License](LICENSE)。第三方组件保留各自许可，详见[开发文档](docs/DEVELOPMENT.md#来源与许可)。
