#!/bin/bash
# ============================================
# 【package.sh】jpackage 打包（创新清单 4.1 / 4.2）
#
# 用法：
#   ./package.sh              打"当前系统"的安装产物（macOS = .app + .dmg）
#   ./package.sh quick        只打 .app（createDistributable，不跑 dmg/msi 那步，快）
#
# 产物位置：build/compose/binaries/main/{app,dmg,msi,deb}/
#   · macOS   → lyrics-tuner.app / lyrics-tuner-1.0.0.dmg
#   · Windows → 在 Windows 机器上跑同样任务得 .msi（jpackage 不跨平台）
#   · Linux   → 在 Linux 机器上跑同样任务得 .deb
#
# 【文件关联（创新 4.2）】打包配置里注册了 .rachel：
#   · Windows/Linux：双击 → jpackage 把路径当命令行参数传进来 → main(args) 认裸路径；
#   · macOS：双击 → Apple 事件 → Main.kt 的 setOpenFileHandler 接住 → 界面层打开。
#
# 【要点】JDK 用 run.sh 同一套查找（JBR 自带 jpackage；JDK 14+ 才有这个工具）。
# ============================================

set -e
cd "$(dirname "$0")"

# ---------- ① 先确保 .icns 是新的（macOS 的 jpackage 图标必须是 icns） ----------
SRC_PNG="src/desktopMain/composeResources/drawable/app_icon_mac.png"
DST_ICNS="resources/macos/app_icon.icns"
if [ "$(uname)" = "Darwin" ] && [ -f "$SRC_PNG" ]; then
    # 图标源比 icns 新（或 icns 还没有）→ 重新生成一次（sips + iconutil 都是 macOS 自带）
    if [ ! -f "$DST_ICNS" ] || [ "$SRC_PNG" -nt "$DST_ICNS" ]; then
        echo "[打包] 重新生成 $DST_ICNS …"
        rm -rf /tmp/app_icon.iconset
        mkdir /tmp/app_icon.iconset
        for s in 16 32 64 128 256 512; do
            sips -z $s $s "$SRC_PNG" --out /tmp/app_icon.iconset/icon_${s}x${s}.png >/dev/null
            d=$((s*2))
            sips -z $d $d "$SRC_PNG" --out /tmp/app_icon.iconset/icon_${s}x${s}@2x.png >/dev/null
        done
        mkdir -p "$(dirname "$DST_ICNS")"
        iconutil -c icns /tmp/app_icon.iconset -o "$DST_ICNS"
    fi
fi

# ---------- ② 打包（走 run.sh 的 JDK/Gradle 查找，原样转发 gradle 任务） ----------
#   createDistributable          = 只打 .app（快，没有 dmg 那一步）
#   packageDistributionForCurrentOS = 完整安装产物（macOS 会跑 hdiutil 做 .dmg，稍慢）
if [ "${1:-}" = "quick" ]; then
    exec ./run.sh createDistributable
else
    exec ./run.sh packageDistributionForCurrentOS
fi
