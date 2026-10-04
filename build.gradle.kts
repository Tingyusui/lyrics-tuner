// ============================================
// 【build.gradle.kts】"这个模块怎么编译：插件、依赖、跑哪个主类"
// 本工程只有一个模块（根工程），所以所有配置都在这一个文件里
// ============================================

// 【import】build 脚本里也能写 import，这一行借"JVM 目标版本"的枚举
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

// 【import】Duration = 测试超时用；必须显式 import —— 直接写 java.time.Duration 会失败，
// 因为脚本里的 `java` 已经被 Gradle 的 Java 插件扩展占用了（踩过的坑）
import java.time.Duration

// 【import】操作系统判断：用来决定"这个系统要哪份 SKIA 原生库"
import org.gradle.internal.os.OperatingSystem

// ============================================
// 【全平台适配①：按当前系统挑 SKIA 原生库】
// Rachel 3.6.1 的 core-desktop 把桌面变体写死成 macOS，所以每个系统都要自己补一份：
//   Windows → skiko-awt-runtime-windows-x64
//   Linux   → skiko-awt-runtime-linux-x64
//   macOS   → -macos-arm64(Apple Silicon) / -macos-x64(Intel)
// 只加"当前构建机"对应的那一个：把三份都塞进包里会让发布包白白大出几十 MB。
// ============================================
val buildOs = OperatingSystem.current()
val buildArch = System.getProperty("os.arch").lowercase()
val skikoNative = when {
    buildOs.isWindows -> libs.skiko.windows.x64
    buildOs.isLinux -> libs.skiko.linux.x64
    buildOs.isMacOsX && buildArch.contains("aarch64") -> libs.skiko.macos.arm64   // Apple Silicon
    buildOs.isMacOsX -> libs.skiko.macos.x64                                      // Intel Mac
    else -> libs.skiko.linux.x64                                                  // 兜底（其他 Unix）
}

// ============================================
// 【全平台适配②：JVM 参数一律"算出来"，不写死绝对路径】
// 下面这些参数以前写死了开发机的 /home/atlantis/...，换台机器/换个系统就全错。
// 现在由 Gradle 按当前工程目录算，而且只在确实存在时才加（普通机器用系统默认值就行）。
// ============================================
val projectRoot = layout.projectDirectory.asFile              // 工程根目录（lyrics-tuner/）
// 【SKIA 原生库缓存】找两个地方：工程内 和 它的上一层（本开发机的缓存放在工作区里）
// 找不到就不加这个参数 —— 普通电脑上 Skiko 会自己解压到 ~/.skiko，不需要指定
val skikoCacheDir = listOf(projectRoot.resolve(".skiko-cache"), projectRoot.parentFile.resolve(".skiko-cache"))
    .firstOrNull { it.isDirectory }
val prefsDir = projectRoot.resolve(".prefs")                 // MIDI 偏好目录（java.util.prefs）
val skikoArgs = buildList {
    if (skikoCacheDir != null) add("-Dskiko.library.path=${skikoCacheDir.absolutePath}")
    add("--enable-native-access=ALL-UNNAMED")                 // JDK 25 的 FFI 显式授权
    // 【钢琴轨离线渲染】Gervill 的"拉模式"接口（AudioSynthesizer.openStream）在 JDK 内部包
    // com.sun.media.sound 里，默认不导出 —— 不加这个参数，反射调用会抛 IllegalAccessException，
    // 于是钢琴只能继续走"实时 MIDI"（同步精度差）。加上它才能把钢琴离线渲成 PCM、和伴奏混成一路。
    // 代码里做了能力探测：拿不到就自动回退实时 MIDI，功能不会残。
    add("--add-exports=java.desktop/com.sun.media.sound=ALL-UNNAMED")
    if (prefsDir.isDirectory || prefsDir.mkdirs()) add("-Djava.util.prefs.userRoot=${prefsDir.absolutePath}")
    // 【渲染后端】这台开发机是无显卡虚拟机，Skia 的 OpenGL 上下文偶尔创建失败 →
    // Linux 上默认软件渲染最稳；Windows/macOS 用系统默认（真机有硬件加速更好）。
    // 想强制指定：./run.sh -Pskiko.renderApi=SOFTWARE_FAST
    // 【真原生装饰的实验开关】-Ptuner.nativeDecoration=true → 传给 JVM（macOS 分支实验用，见 app/NativeWindow.kt）
    if (findProperty("tuner.nativeDecoration") == "true") add("-Dtuner.nativeDecoration=true")
    // 【液态玻璃的总强度旋钮】-Ptuner.glass=0.5（更透）/1.5（更实）；不给就用默认浓度。
    // 玻璃浓淡是"口味"问题，交给用户一个数调，比来回改代码快（见 ui/MacMaterials.kt 的 strength）。
    findProperty("tuner.glass")?.let { add("-Dtuner.glass=$it") }
    val renderApi = (findProperty("skiko.renderApi") as String?)
        ?: if (buildOs.isLinux) "SOFTWARE_FAST" else null
    if (renderApi != null) add("-Dskiko.renderApi=$renderApi")
}

// 【插件】三件套：
// kotlinMultiplatform = 这是 KMP 工程（代码按 commonMain/desktopMain 分目录）
// composeMultiplatform = 启用 Compose UI（@Composable 那一套）
// composeCompiler = Compose 编译器插件（把 @Composable 编译成能重画的代码）
plugins {
    alias(libs.plugins.kotlinMultiplatform)
    alias(libs.plugins.composeMultiplatform)
    alias(libs.plugins.composeCompiler)
}

// 【KMP 目标】声明这个工程要编译到哪些平台
kotlin {
    // jvm("desktop") = 编译到 JVM，目标名叫 "desktop"
    // （所以源码放 src/desktopMain，测试任务叫 :desktopTest）
    jvm("desktop") {
        compilerOptions {
            // 生成的字节码版本：JVM 25（跟 IDEA 自带的 JDK 25 匹配）
            jvmTarget.set(JvmTarget.JVM_25)
        }
    }

    // 【依赖】按源码集给
    sourceSets {
        // desktopMain = 桌面端专属代码的依赖
        val desktopMain by getting
        desktopMain.dependencies {
            // Rachel 框架：app(应用基类) + core(协程/Json) + ui(组件) + theme(主题)
            implementation(libs.rachel.app)
            implementation(libs.rachel.core)
            implementation(libs.rachel.ui)
            implementation(libs.rachel.theme)
            implementation(libs.rachel.screen)

            // SKIA 原生运行时：按当前系统挑一份（Windows/Linux/macOS-Intel/macOS-ARM）
            // 原因见文件开头那段"全平台适配①"
            runtimeOnly(skikoNative)

            // FLAC 解码：Java Sound SPI，加上它 AudioSystem 就认得 .flac
            implementation(libs.jflac)
            // 【mac 分支专属】JNA：调 AppKit 原生视图做真正的液态玻璃（vibrancy）
            // （放在 desktopMain：整包只有桌面端用；Windows/Linux 上代码路径不会走，但 jar 在 classpath 上）
            implementation(libs.jna)

            // JSON 解析：解析茶舍音游谱面数据（RhymeLyricsConfig）。
            // 只用 JsonElement 运行时 API（Json.parseToJsonElement），不写 @Serializable ——
            // 那需要 kotlin-serialization 编译器插件，本工程离线环境里没有它的缓存。
            implementation(libs.kotlinx.serialization.json)

            // 【Compose 资源】应用图标（src/desktopMain/composeResources/drawable/app_icon.png）
            // 要走 Res.drawable.app_icon 访问器，就必须显式依赖这个库 ——
            // 光有 Rachel 的依赖不够：它自己的资源访问器是它自己模块里编译的，
            // 本模块编译期拿不到（Gradle 的 implementation 不对外暴露）。
            // 版本跟 Compose 插件走（compose.components.resources），离线缓存里已有。
            implementation(compose.components.resources)
        }

        // desktopTest = 纯逻辑单元测试（不需要音频设备、不开窗口）
        val desktopTest by getting
        desktopTest.dependencies {
            // kotlin-test：Kotlin 官方测试断言库（assertEquals/fail 这些）
            implementation(kotlin("test"))
        }
        // 【测试任务 JVM 参数】注意：compose.desktop 里的 jvmArgs 只对 :run 生效，
        // 跑测试是另一个 JVM，得单独补上。漏了 prefs 那一条，MIDI 集成测试会直接
        // 抛 SecurityException（这正是本机踩过的坑）。
        tasks.named<Test>("desktopTest") {
            // 和 :run 用同一套参数（全是按当前工程目录算出来的，没有绝对路径）
            // 注意：compose.desktop 的 jvmArgs 只对 :run 生效，测试是另一个 JVM，必须单独给
            skikoArgs.forEach { jvmArgs(it) }
            // 【堆上限 3G】离屏渲染测试同时持有：全曲 PCM（14MB）+ 谱图（28153 列 × 96 格 ≈ 11MB）
            // + 密集字帧（导入真实 QRC 后近 300 个 Compose 节点）+ 两张渲染帧缓冲。
            // 不给足堆会在 `clickSeeksThroughDenseCharFrames` 这种"密集字帧 + 离屏渲染"的用例上
            // OOM（实测报 Java heap space @ androidx.compose.ui.node.NodeChain.updateFrom）。
            // 3G 对 15G 内存的开发机很宽松；普通机器跑测试也不至于吃不消。
            maxHeapSize = "3g"
            // 测试里要解码真实 FLAC + 等播放时钟推进，默认超时可能偏紧，给足 20 分钟。
            // 【为什么从 5 分钟放宽】2026-10-04 实测：全量跑（183 用例）会被这个 5 分钟掐断 ——
            // Gradle 只报了"143 个用例完成"就收尾，**排在后面的三个测试类（TunerCoreTest /
            // UiRenderTest / VocalIsolateTest，共 34 条）根本没跑**，而人看到的只是"任务失败"。
            // 静默漏跑比跑得慢危险得多，所以这里放宽（那一批之所以变慢，是因为 MOD 测试
            // 现在真的会去找 ~/Mods 并解码 67MB 的 24bit/48kHz 原曲 —— 以前它们静默跳过）。
            // 卡死风险另有兜底：jflac 那条路有 120 秒的子进程超时 + afconvert/ffmpeg 两级前置。
            // （Duration 是 Gradle 脚本里可用的类型，不用写全限定名）
            timeout.set(Duration.ofMinutes(20))
            // 让测试输出（println）直接打到控制台，方便看诊断信息
            testLogging {
                events("passed", "failed", "skipped")
                showStandardStreams = true
            }
        }
    }
}

// 【桌面应用】compose.desktop 插件提供的运行配置块
compose.desktop {
    application {
        // 程序入口：tuner 包下的 MainKt（Kotlin 顶层 main() 编译出的类名）
        mainClass = "tuner.MainKt"

        // SKIA 原生库路径 / MIDI 的 prefs 目录 / 渲染后端：全部由上面那段 skikoArgs 统一给
        // （按当前工程目录算出来的，Windows/macOS 上同样有效）
        jvmArgs += skikoArgs
    }
}

// ============================================
// 【Compose 资源】应用图标等资源（图片放 src/desktopMain/composeResources/drawable/）
// 插件会自动生成访问器 Res.drawable.xxx / Res.readBytes("drawable/xxx.png")。
//
// ★ 为什么要显式钉住包名：默认包名是跟着【工程名】走的（lyrics-tuner → 自动生成的那串），
//   哪天改工程名、或把工程挪到别的目录，import 就全断（而且报错信息很难看出是这个原因）。
//   钉成 tuner.resources 之后，main/测试里 import tuner.resources.Res 永远不变。
// ★ publicResClass = true：Res 类必须是 public，否则 desktopMain 之外的代码（比如测试）用不了它。
// ★ generateResClass = always：默认的 auto 在本工程里【判定为不生成】（实测 Res 类没生成，
//   于是 import tuner.resources.Res 全部报 Unresolved reference）。auto 的判定条件不透明，
//   而我们要的就是"永远给我生成 Res 类"——显式写 always，行为可预期，也不再受插件内部规则变化影响。
// ============================================
compose.resources {
    publicResClass = true
    packageOfResClass = "tuner.resources"
    generateResClass = always
}
