# 极调

![License: GPLv3](https://img.shields.io/badge/License-GPLv3-blue.svg) ![Platform: Android](https://img.shields.io/badge/Platform-Android-green.svg) ![Kotlin](https://img.shields.io/badge/Kotlin-Compose-7F52FF.svg) ![Version: 0.3.53](https://img.shields.io/badge/Version-0.3.53-orange.svg)

> 一款极其简单的调度管理器。**只补 GPU 调度，不补 CPU 调度。**

别人二改的调度 CPU 不错，但没 GPU，这个时候极调的作用就出来了：调度没带 GPU，极调接管，按应用切 GPU 档；调度带了 GPU（CS、YC、谁都一样），极调避让，只切档，不跟它打架。

无广告、无内购、无账号。需要 root（Magisk / KernelSU / APatch 都行），最低安卓 9。

---

## 界面一览

<p align="center">
  <img src="docs/screenshots/shot-yc-home.jpg" width="260" alt="YC（uperf）在跑，极调接管 GPU" />
  <img src="docs/screenshots/shot-yc-switches.jpg" width="260" alt="YC 在跑，开关一览" />
  <img src="docs/screenshots/shot-cs-home.jpg" width="260" alt="CS 在跑，极调接管 GPU" />
  <img src="docs/screenshots/shot-settings.jpg" width="260" alt="设置与小极主题" />
</p>

## 它干什么

1. **识别** — 谁在跑看实物：CS（CpuTurboScheduler）和 YC（uperf）两个后端，模块在场、进程存活、配置形状三重证据对上才算在跑；只剩残留目录不算装了。一个管理器、两个后端互斥，认接口不认版本。装卸归 Magisk 那类管理器，极调只认实物、不管装卸。
2. **接管** — 调度配置没带 GPU 调度，极调接管 GPU：没配规则也管。GPU 不绑 CPU 档，按占用率独立给档，归一化占用四档保底（40/60/75/90%），升快降慢带迟滞，热了分级压上限，红线全放手。高通走 kgsl、联发科走 gpufreqv2 / 老 gpufreq / Mali，频率按机器自己的频率表百分比取档，不写死 MHz。
3. **避让** — 调度带了 GPU 就避让：静态看配置有没有 GPU 写入，动态回读发现别人在反复改节点，自动让开并提示。
4. **监测横条** — 顶部置顶一长条：FPS、CPU 温度占用频率、逐核 0–7 编号频率、GPU 温度占用频率、内存，小字体五颜六色一眼扫完。点击穿透默认开，半透明可调，消失自动重建。
5. **按应用规则** — CPU 档按应用切（均衡/性能/省电），GPU 手动规则覆盖自动；关屏切省电。
6. **七套小极主题** — 极系列看板娘小极，换主题就是换一套颜色的风衣，壁纸配色头像一起换；GPU 档位还有六档 Q 版小极形象跟着变。
7. **日志与一键反馈** — 导出日志、预览确认、点发送才联网，包名自动打码。
8. **更新提醒** — 启动时静默查一眼 GitHub 发布页，真有新版才在设置「关于 · 极系列」提一句，点提示跳浏览器下载；不弹窗、不自动下载，某个版本可点「忽略这个版本」不再提醒。

## 说明

- 澎湃 HyperOS 开无障碍前，先到 设置→应用→极调→右上角⋮→允许受限制的设置 打开，不然开关是灰的。应用里有直达按钮。
- 极调是极系列的一员：[极播](https://github.com/xiyanwanjiaa/jibo-player)（本地播放器）、[极播 TV 版](https://github.com/xiyanwanjiaa/jibo-tv)、[极清](https://github.com/xiyanwanjiaa/jiqing)（Windows 磁盘清理）、[小极人设页](https://xiyanwanjiaa.github.io/jiqing/xiaoji.html)。
- 构建方法见 [BUILDING.md](BUILDING.md)。

## 鸣谢

- **MoWei** — CpuTurboScheduler（CS）作者。极调识别的第一个后端，CPU 调度这块一直是他打的底子。
- **yc9559** — uperf（YC）作者。极调识别的第二个后端，档位和配置形状都按官方全集核过。
- **CuprumTurbo（CT）** — CuprumTurbo 作者。GPU 怎么管、常驻守护怎么干活，极调学了不少他的思路。

极调只补他们没补的 GPU 那块，不抢 CPU 调度的活。学的是方法，代码是自己写的。

戏言玩家 与 Muse 好大儿 共同制作。GPLv3 开源。
