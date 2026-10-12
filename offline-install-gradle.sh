#!/bin/bash
# ============================================
# 【offline-install-gradle.sh】离线装好 Gradle Wrapper 的发行版（没网也能构建）
#
# 【解决什么问题】用户实测报错：
#     Could not install Gradle distribution from
#     'https://services.gradle.org/distributions/gradle-9.4.0-bin.zip'
#     Reason: java.net.SocketTimeoutException: Read timed out
# 这是 Gradle Wrapper（`./gradlew` / IDEA 的 Gradle 同步）第一次运行时去网上下 137MB
# 的 Gradle 发行版，网络受限就卡死。**本地其实已经有这个压缩包了**，
# 只是 Wrapper 不知道 —— 这个脚本就是把它"登记"到 Wrapper 的缓存里，从此一次网络都不碰。
#
# 【用法】
#   ./offline-install-gradle.sh                自动找 tools/gradle-9.4.0-bin.zip 装好
#   ./offline-install-gradle.sh <zip 路径>      指定别的 zip（换版本时用）
#
# 【装到哪里】Gradle Wrapper 认这两个缓存目录（两个都装，覆盖面最广）：
#   ① <工作区>/tools/gradle-home/wrapper/dists/…   （本工程 run.sh 用的 GRADLE_USER_HOME）
#   ② $HOME/.gradle/wrapper/dists/…                （./gradlew 与 IDEA 的默认位置）
# 目录里的三样东西缺一不可：
#   gradle-9.4.0-bin.zip        压缩包本体
#   gradle-9.4.0/               解压出来的发行版（bin/gradle 就在这）
#   gradle-9.4.0-bin.zip.ok     标记文件：Wrapper 看到它才认为"已装好、不用下载"
#
# 【为什么目录名是那串怪字符】它是 distributionUrl 的 MD5（base36 编码）：
#   md5("https://services.gradle.org/distributions/gradle-9.4.0-bin.zip") → lcvyxq3t37f6mx9miaydrrgs
# URL 一改（换版本、换镜像）哈希就变，所以这里**用 Java 现算**，绝不写死。
# ============================================

set -e
cd "$(dirname "$0")"                             # 切到脚本所在目录（= 工程根）
PROJECT_DIR="$(pwd)"
WORKSPACE_DIR="$(cd "$PROJECT_DIR/.." && pwd)"

# ---------- ① 找 JDK（算哈希要 Java，解压也优先用它自带的 jar） ----------
if [ -z "$JAVA_HOME" ] || [ ! -x "$JAVA_HOME/bin/java" ]; then
    for candidate in "$PROJECT_DIR/tools/jbr" "$HOME/.local/opt/"*/jbr; do
        if [ -x "$candidate/bin/java" ]; then export JAVA_HOME="$candidate"; break; fi
    done
fi
if [ -z "$JAVA_HOME" ] || [ ! -x "$JAVA_HOME/bin/java" ]; then
    JAVA_BIN="$(command -v java || true)"        # 最后退到 PATH 上的 java
    if [ -n "$JAVA_BIN" ]; then export JAVA_HOME="$(cd "$(dirname "$JAVA_BIN")/.." && pwd)"; fi
fi
if [ -z "$JAVA_HOME" ] || [ ! -x "$JAVA_HOME/bin/java" ]; then
    echo "找不到 JDK（需要 JDK 21 以上，设一下 JAVA_HOME）" >&2
    exit 1
fi
echo "[离线安装] JAVA_HOME=$JAVA_HOME"

# ---------- ② 找 zip（参数优先，其次 tools/ 里找） ----------
ZIP="${1:-}"
if [ -z "$ZIP" ]; then
    for candidate in "$PROJECT_DIR/tools/gradle-9.4.0-bin.zip" \
                     "$WORKSPACE_DIR/tools/gradle-9.4.0-bin.zip"; do
        if [ -f "$candidate" ]; then ZIP="$candidate"; break; fi
    done
fi
if [ -z "$ZIP" ] || [ ! -f "$ZIP" ]; then
    echo "找不到 gradle-9.4.0-bin.zip。" >&2
    echo "用法：$0 [zip 路径]（不给参数就在 tools/ 里找）" >&2
    exit 1
fi
ZIP="$(cd "$(dirname "$ZIP")" && pwd)/$(basename "$ZIP")"   # 转成绝对路径（后面要 cd 到别处解压）
ZIP_NAME="$(basename "$ZIP")"                   # gradle-9.4.0-bin.zip
DIST_NAME="${ZIP_NAME%.zip}"                    # gradle-9.4.0-bin（缓存里的一级目录名）
VERSION_DIR="${DIST_NAME%-bin}"                 # gradle-9.4.0（解压出来的目录名）
URL="https://services.gradle.org/distributions/$ZIP_NAME"   # 与 gradle-wrapper.properties 一致
echo "[离线安装] zip=$ZIP"
echo "[离线安装] 发行版=$VERSION_DIR"

# ---------- ③ 算缓存目录名：MD5(URL) → base36 ----------
# 【为什么用 Java 而不是 md5sum】md5sum 只给十六进制摘要，还要再做一次 128 位整数除法
# 才能转 base36；bash 的算术是 64 位的，做不了。Java 的 BigInteger 一行就够，
# 而且 JDK 是本工程本来就要求的依赖 —— 不引入新工具。
TMP_DIR="$(mktemp -d 2>/dev/null || echo "$PROJECT_DIR/build/tmp-hash")"
mkdir -p "$TMP_DIR"
cat > "$TMP_DIR/GradleHash.java" <<'JAVA'
import java.math.BigInteger;
import java.security.MessageDigest;
import java.nio.charset.StandardCharsets;

/** 把 Gradle 发行版 URL 变成 Wrapper 缓存目录名（和 PathAssembler.getHash 的算法一致） */
public class GradleHash {
    public static void main(String[] args) throws Exception {
        byte[] digest = MessageDigest.getInstance("MD5").digest(args[0].getBytes(StandardCharsets.UTF_8));
        System.out.print(new BigInteger(1, digest).toString(36));   // base36，无前导零
    }
}
JAVA
HASH="$("$JAVA_HOME/bin/java" "$TMP_DIR/GradleHash.java" "$URL")"   # 单文件源码启动器（JDK 11+）
rm -rf "$TMP_DIR"
if [ -z "$HASH" ]; then
    echo "算不出 Wrapper 缓存目录名（Java 单文件运行失败）" >&2
    exit 1
fi
echo "[离线安装] 缓存目录名=$HASH  （= base36(MD5(\"$URL\"))）"

# ---------- ④ 解压：优先 JDK 自带的 jar，其次 unzip ----------
# 【为什么不直接用 unzip】Windows 上没有 unzip，macOS 上默认也没有；
# 而 JDK 的 jar 三平台都随 JDK 提供，所以它当第一选择。
unzip_to() {   # 用法：unzip_to <zip 文件> <解压到哪个目录>
    local zip="$1" dest="$2"
    if [ -x "$JAVA_HOME/bin/jar" ]; then
        (cd "$dest" && "$JAVA_HOME/bin/jar" xf "$zip") && return 0
    fi
    if command -v unzip >/dev/null 2>&1; then
        unzip -q -o "$zip" -d "$dest" && return 0
    fi
    return 1
}

# ---------- ⑤ 往一个缓存根目录里"登记"一份 ----------
install_into() {   # 用法：install_into <GRADLE_USER_HOME 那个目录>
    local base="$1"
    local dist_dir="$base/wrapper/dists/$DIST_NAME/$HASH"
    # 已经装好（发行版在 + 标记文件在）→ 什么都不做（脚本可以反复跑）
    if [ -x "$dist_dir/$VERSION_DIR/bin/gradle" ] && [ -f "$dist_dir/$ZIP_NAME.ok" ]; then
        echo "[离线安装] 已就绪，跳过：$dist_dir"
        return 0
    fi
    echo "[离线安装] 安装到：$dist_dir"
    mkdir -p "$dist_dir"
    rm -f "$dist_dir/$ZIP_NAME.part"            # 清掉上次"下到一半"的残渣（.lck 留着无妨）
    cp -f "$ZIP" "$dist_dir/$ZIP_NAME"
    if ! unzip_to "$dist_dir/$ZIP_NAME" "$dist_dir"; then
        echo "  解压失败：请手动把 $ZIP_NAME 解压到 $dist_dir" >&2
        return 1
    fi
    touch "$dist_dir/$ZIP_NAME.ok"              # ★ 这个标记文件就是"别下载了"的开关
    echo "  好了：$dist_dir/$VERSION_DIR"
}

install_into "$WORKSPACE_DIR/tools/gradle-home"    # ① 本工程 run.sh 用的缓存（工作区内）
install_into "$HOME/.gradle"                       # ② ./gradlew 与 IDEA 的默认缓存

echo
echo "[离线安装] 完成，下面这些命令从此都不联网："
echo "    cd $PROJECT_DIR && ./run.sh                     # 启动窗口（推荐）"
echo "    cd $PROJECT_DIR && ./run.sh compileKotlinDesktop  # 只编译，验证改动"
echo "    cd $PROJECT_DIR && ./gradlew --offline :run      # 也可以，Wrapper 已登记好"
