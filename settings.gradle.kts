// ============================================
// 【settings.gradle.kts】"这个工程叫什么、去哪里下载依赖"
// Gradle 启动时第一个读的文件，先于 build.gradle.kts
// ============================================

// 【插件仓库】工程里用的 Gradle 插件（Kotlin、Compose 这些）从这三个仓库下载
pluginManagement {
    repositories {
        mavenCentral()          // Maven 中央仓库：最大最全的 Java/Kotlin 构件库
        google()                // Google 的 Android 构件库
        gradlePluginPortal()    // Gradle 官方插件门户
        // ⚠️ 【别在这里加国内镜像仓库】2026-09-24 实测踩坑：本机/CI 是【离线】环境，
        //    依赖全部来自 Gradle 缓存；一旦改动仓库清单，Gradle 会认为缓存条目需要重新解析
        //    → 联网失败 → 连 androidx / love.yinlin 全部变成 Unresolved reference。
        //    要加速首次构建（有网的环境），临时把镜像加在 mavenCentral() 之前即可，例如：
        //      maven("https://maven.aliyun.com/repository/public")     // 阿里云，实测可用
        //    （中科大没有可用的 Maven/Gradle 镜像：mirrors.ustc.edu.cn 下 gradle/ 与 maven 目录整目录 404）
    }
}

// 【依赖仓库】工程代码里 import 的库从哪里下载
// PREFER_SETTINGS = 统一听 settings 的（避免各模块各配一套仓库）
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.PREFER_SETTINGS)
    repositories {
        mavenCentral()
        google()
        // 同上：需要国内加速时在 mavenCentral() 之前临时加镜像（离线环境别改清单）
    }
}

// 【工程名】整个工程唯一的名字，也是 Gradle 里根工程的代号
rootProject.name = "lyrics-tuner"
