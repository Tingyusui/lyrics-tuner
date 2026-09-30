@echo off
REM ============================================
REM 【run.bat】一键运行歌词打轴器（Windows）
REM
REM 用法（在 cmd 或 PowerShell 里，进到本目录后）：
REM   run.bat                    跑窗口程序
REM   run.bat desktopTest        只跑单元测试，不启动窗口
REM   run.bat clean              任意 gradle 任务都会原样转发
REM
REM 【和 run.sh 一样的原则】不写死任何一台机器的路径：
REM   ① JDK   ：优先 JAVA_HOME；没有就找工程内的 tools\jbr；再不行找 PATH 上的 java
REM   ② Gradle：优先工程/工作区里【已解压好的】tools\gradle-9.4.0（完全不联网）；
REM      没有但有 tools\gradle-9.4.0-bin.zip 就【自动解压】再用（PowerShell 的 Expand-Archive）；
REM      再没有才退到 PATH 上的 gradle，最后才是 gradlew.bat（那个要联网下 137MB）
REM   ③ 缓存目录：只有已经存在才指过去（普通电脑用系统默认）
REM ============================================
setlocal
cd /d "%~dp0"
set "PROJECT_DIR=%CD%"

REM ---------- ① 找 JDK ----------
if not defined JAVA_HOME goto :find_jdk
if not exist "%JAVA_HOME%\bin\java.exe" goto :find_jdk
goto :jdk_ok
:find_jdk
if exist "%PROJECT_DIR%\tools\jbr\bin\java.exe" (
    set "JAVA_HOME=%PROJECT_DIR%\tools\jbr"
    goto :jdk_ok
)
for /f "delims=" %%i in ('where java 2^>nul') do (
    REM where 给的是 ...\bin\java.exe，去掉末尾的 \bin\java.exe 就是 JAVA_HOME
    set "JAVA_BIN=%%i"
    goto :derive_jdk
)
echo [run] 找不到 JDK：请设置 JAVA_HOME（需要 JDK 21 以上）
exit /b 1
:derive_jdk
for %%j in ("%JAVA_BIN%") do set "JAVA_HOME=%%~dpj.."
:jdk_ok
echo [run] JAVA_HOME=%JAVA_HOME%

REM ---------- ② 找 Gradle ----------
if exist "%PROJECT_DIR%\tools\gradle-9.4.0\bin\gradle.bat" (
    set "GRADLE=%PROJECT_DIR%\tools\gradle-9.4.0\bin\gradle.bat"
    goto :gradle_ok
)
REM 【离线自愈】没有解压好的 Gradle、但有本地 zip → 用 PowerShell 就地解压（不联网）。
REM 这一步是为用户报过的 "Could not install Gradle distribution … Read timed out" 准备的：
REM 本地明明有 zip，却卡在从网上下 137MB。
call :unzip_gradle "%PROJECT_DIR%\tools"
if defined GRADLE goto :gradle_ok
call :unzip_gradle "%PROJECT_DIR%\..\tools"
if defined GRADLE goto :gradle_ok
for /f "delims=" %%i in ('where gradle 2^>nul') do (
    set "GRADLE=%%i"
    goto :gradle_ok
)
if exist "%PROJECT_DIR%\gradlew.bat" (
    set "GRADLE=%PROJECT_DIR%\gradlew.bat"
    echo [run] 警告：只能退到 Gradle Wrapper，它会去 services.gradle.org 下 137MB，没网必失败。
    echo       离线办法：把 gradle-9.4.0-bin.zip 放到 tools\ 下，再跑一次本脚本。
    goto :gradle_ok
)
echo [run] 找不到 Gradle：装一个（https://gradle.org）或把 gradle-9.4.0-bin.zip 放到 tools\ 下
exit /b 1

REM 子过程：如果 %1\gradle-9.4.0-bin.zip 存在就解压到 %1，成功则设好 GRADLE
:unzip_gradle
if not exist "%~1\gradle-9.4.0-bin.zip" exit /b 0
if exist "%~1\gradle-9.4.0\bin\gradle.bat" exit /b 0
echo [run] 发现本地压缩包 %~1\gradle-9.4.0-bin.zip，就地解压（不联网）…
powershell -NoProfile -Command "Expand-Archive -Force -LiteralPath '%~1\gradle-9.4.0-bin.zip' -DestinationPath '%~1'" 2>nul
if exist "%~1\gradle-9.4.0\bin\gradle.bat" set "GRADLE=%~1\gradle-9.4.0\bin\gradle.bat"
exit /b 0

:gradle_ok
echo [run] GRADLE=%GRADLE%

REM ---------- ③ 缓存目录：存在才指过去 ----------
if exist "%PROJECT_DIR%\..\tools\gradle-home" set "GRADLE_USER_HOME=%PROJECT_DIR%\..\tools\gradle-home"

REM ---------- 任务选择 ----------
if "%~1"=="" (
    "%GRADLE%" :run
) else (
    REM 第一个参数是选项（-开头）就还是跑窗口，否则当成任务名原样转发
    echo %~1 | findstr /b "\-" >nul
    if errorlevel 1 (
        "%GRADLE%" %*
    ) else (
        "%GRADLE%" :run %*
    )
)
endlocal
