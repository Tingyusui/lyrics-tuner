#!/bin/bash
# ============================================
# 【run.sh】一键运行歌词打轴器（macOS / Linux 通用）
#
# 用法：
#   ./run.sh                    跑窗口程序（默认任务 :run）
#   ./run.sh desktopTest        只跑单元测试，不启动窗口
#   ./run.sh <任意 gradle 任务>  原样转发给 gradle
#   ./run.sh -Pskiko.renderApi=OPENGL   试试硬件加速渲染
#
# 【全平台适配要点】这个脚本不写死任何一台机器的路径：
#   ① JDK   ：优先用 JAVA_HOME；没有就找工程内的 tools/jbr、macOS 的 java_home、最后找 PATH
#   ② Gradle：优先用工程内/工作区里【已经解压好的】tools/gradle-9.4.0（一次网络都不碰）；
#      没有解压好的但有 tools/gradle-9.4.0-bin.zip 就【自己解压】再用；
#      再没有才退到 PATH 上的 gradle，最后才是 ./gradlew（那个要走网络下 137MB）
#   ③ 缓存目录（GRADLE_USER_HOME / XDG_DATA_HOME）：只有目录已经存在才指过去，
#      否则用系统默认（普通电脑上不需要把它们塞进工程目录）
#   ④ DISPLAY / XAUTHORITY：只在"本来没设、而且本机那份配置存在"时才补，
#      绝不覆盖你自己桌面环境的设置
# Windows 用 run.bat（同样会自动找 JDK 和 Gradle）
# ============================================

set -e
cd "$(dirname "$0")"                       # 切到脚本所在目录（= 工程根），保证相对路径都对
PROJECT_DIR="$(pwd)"
WORKSPACE_DIR="$(cd "$PROJECT_DIR/.." && pwd)"   # 上一层（开发机的工作区：tools/ 和缓存目录都在这）

# ---------- ① 找 JDK ----------
if [ -z "$JAVA_HOME" ] || [ ! -x "$JAVA_HOME/bin/java" ]; then
    if [ -x "$PROJECT_DIR/tools/jbr/bin/java" ]; then
        export JAVA_HOME="$PROJECT_DIR/tools/jbr"                 # 工程里自带的 JBR（一起打包进来的）
    elif [ -x "/usr/libexec/java_home" ]; then
        export JAVA_HOME="$(/usr/libexec/java_home 2>/dev/null || true)"   # macOS 的标准做法
    else
        # IntelliJ 自带的 JBR（本开发机就是这种）：按通配找，不写死 IDEA 的版本号
        for candidate in "$HOME/.local/opt/"*/jbr "$HOME/.local/share/JetBrains/Toolbox/apps/"*/*/*/jbr; do
            if [ -x "$candidate/bin/java" ]; then
                export JAVA_HOME="$candidate"
                break
            fi
        done
    fi
fi

if [ -z "$JAVA_HOME" ] || [ ! -x "$JAVA_HOME/bin/java" ]; then
    JAVA_BIN="$(command -v java || true)"                         # 最后退到 PATH 上的 java
    if [ -n "$JAVA_BIN" ]; then
        export JAVA_HOME="$(cd "$(dirname "$JAVA_BIN")/.." && pwd)"
    else
        echo "找不到 JDK：请设置 JAVA_HOME（需要 JDK 21 以上）" >&2
        exit 1
    fi
fi
echo "[run] JAVA_HOME=$JAVA_HOME"

# ---------- ② 找 Gradle ----------
# 【解压本地 zip 的小工具】三平台都可能缺 unzip，所以优先用 JDK 自带的 jar，
# 再退到 unzip；两个都没有就返回失败（调用处会给出中文提示）。
unzip_local() {   # 用法：unzip_local <zip 文件> <解压到哪个目录>
    local zip="$1" dest="$2"
    if [ -x "$JAVA_HOME/bin/jar" ]; then
        (cd "$dest" && "$JAVA_HOME/bin/jar" xf "$zip") && return 0
    fi
    if command -v unzip >/dev/null 2>&1; then
        unzip -q -o "$zip" -d "$dest" && return 0
    fi
    return 1
}

# 【离线自愈】没有解压好的 Gradle、但有本地 zip（tools/gradle-9.4.0-bin.zip）→ 就地解压一份。
# 这一步存在的意义：用户报过 "Could not install Gradle distribution … Read timed out" ——
# 构建工具为了下载 137MB 的 Gradle 卡在网络上，而本地其实已经有一个 zip 了。
# 解压到【工作区/工程的 tools/】里（不碰系统目录），下次直接命中上一条分支，不会重复解压。
ensure_gradle_from_zip() {   # 返回 0 = 已经准备好（$GRADLE 已设好）
    local base zipdir
    for base in "$PROJECT_DIR" "$WORKSPACE_DIR"; do
        for zipdir in "$base/tools"; do
            if [ -f "$zipdir/gradle-9.4.0-bin.zip" ]; then
                echo "[run] 发现本地压缩包 $zipdir/gradle-9.4.0-bin.zip，就地解压（不联网）…"
                if unzip_local "$zipdir/gradle-9.4.0-bin.zip" "$zipdir" && [ -x "$zipdir/gradle-9.4.0/bin/gradle" ]; then
                    GRADLE="$zipdir/gradle-9.4.0/bin/gradle"
                    return 0
                fi
                echo "[run] 自动解压失败：手动解压 $zipdir/gradle-9.4.0-bin.zip 到 $zipdir 即可" >&2
            fi
        done
    done
    return 1
}

if [ -x "$PROJECT_DIR/tools/gradle-9.4.0/bin/gradle" ]; then      # ① 工程目录里自带的
    GRADLE="$PROJECT_DIR/tools/gradle-9.4.0/bin/gradle"
elif [ -x "$WORKSPACE_DIR/tools/gradle-9.4.0/bin/gradle" ]; then  # ② 工作区里自带的（本开发机就是这种）
    GRADLE="$WORKSPACE_DIR/tools/gradle-9.4.0/bin/gradle"
elif ensure_gradle_from_zip; then                                 # ③ 本地有 zip → 自己解压（离线）
    :                                                             #   （$GRADLE 已在函数里设好）
elif command -v gradle >/dev/null 2>&1; then                      # ④ PATH 上的 Gradle
    GRADLE="$(command -v gradle)"
elif [ -x "$PROJECT_DIR/gradlew" ]; then                          # ⑤ Gradle Wrapper（首次要联网下 137MB）
    GRADLE="$PROJECT_DIR/gradlew"
    echo "[run] ⚠ 只能退到 Gradle Wrapper：它会去 services.gradle.org 下 137MB，没网必失败。" >&2
    echo "      离线办法：把 gradle-9.4.0-bin.zip 放到 tools/ 下，再跑一次本脚本。" >&2
else
    echo "找不到 Gradle：装一个（https://gradle.org）、或把 gradle-9.4.0-bin.zip 放到 tools/ 下" >&2
    exit 1
fi
echo "[run] GRADLE=$GRADLE"

# ---------- ③ 缓存目录：存在才指过去（普通机器用系统默认） ----------
if [ -d "$WORKSPACE_DIR/tools/gradle-home" ]; then
    export GRADLE_USER_HOME="$WORKSPACE_DIR/tools/gradle-home"     # Gradle 依赖缓存（本机 ~/.gradle 没权限）
fi
if [ -d "$WORKSPACE_DIR/.xdg-data" ]; then
    # Kotlin 守护进程默认写 ~/.local/share/kotlin/daemon；本机只允许写工作区，重定向一下
    export XDG_DATA_HOME="$WORKSPACE_DIR/.xdg-data"
fi

# ---------- ④ 图形环境：只补不覆盖 ----------
if [ -z "$DISPLAY" ] && [ -z "$WAYLAND_DISPLAY" ] && [ -e /run/user/1000/gdm/Xauthority ]; then
    export DISPLAY=:1                                             # 本开发机的 X 服务器
    export XAUTHORITY=/run/user/1000/gdm/Xauthority
fi

# ---------- 任务选择 ----------
# 第一个参数如果以 '-' 开头就是 gradle 选项（如 --quiet），否则当成任务名。
# 这一步很关键：早期版本写死 `:run "$@"`，结果 `./run.sh desktopTest` 变成
# `gradle :run desktopTest`，既启动了窗口（阻塞不退）又跑了测试，非常迷惑。
if [ $# -eq 0 ]; then
    exec "$GRADLE" :run
elif [[ "$1" == -* ]]; then
    exec "$GRADLE" :run "$@"
else
    exec "$GRADLE" "$@"
fi
