@echo off
rem 切换到 GBK 代码页，保证中文提示在 cmd 窗口正常显示
chcp 936 >nul
rem 开启命令扩展，并让变量只在本次脚本内生效
setlocal EnableExtensions

rem 脚本所在目录（末尾自带反斜杠），后续路径都基于它拼接
set "ROOT=%~dp0"
rem 后端工程目录：pom.xml 所在位置
set "SERVER_DIR=%ROOT%ai-resume-system\server"
rem 数据库脚本目录：schema.sql 与 data.sql
set "DB_DIR=%ROOT%ai-resume-system\db"
rem MySQL 账号：默认 root，可用 ai-key.local.bat 覆盖
set "DB_USER=root"
rem 业务库名：与 db 脚本中的库名一致
set "DB_NAME=ai_resume"
rem 应用端口：与 application.yml 中的 server.port 对应
set "APP_PORT=8080"
rem 首页地址：启动完成后用于打开浏览器
set "APP_URL=http://localhost:%APP_PORT%/"

rem 以下变量先清空，避免继承系统里不匹配的环境变量造成误判
set "JAVA_HOME="
rem Maven 安装目录，由后面的探测流程填充
set "MAVEN_HOME="
rem MySQL 客户端可执行文件路径，由探测流程填充
set "MYSQL="
rem 数据库口令：为空时按无口令方式连接
set "DB_PASS="
rem JDK 版本号，探测成功后用于回显
set "JAVA_VER=?"

rem 窗口标题：便于在任务栏识别
title AI 简历优化系统 - 一键启动
rem 清屏，让提示从第一行开始
cls
rem 打印一次总览：标题、地址、后台入口
echo ============================================================
echo    AI 简历优化系统 - 一键启动
echo    学生端：%APP_URL%
echo    管理端：%APP_URL%admin/dashboard.html
echo ============================================================
echo.

rem ================= 0/5 加载本地配置（不进入仓库）=================
rem 密钥、口令与可选的工具链路径从 ai-key.local.bat 读取（该文件已被 .gitignore 忽略）
rem AI 密钥：仅本机使用，不写入仓库
set "AI_API_KEY="
rem AI 网关地址：为空时由 application.yml 的默认值兜底
set "AI_ENDPOINT="
rem AI 模型标识：为空时使用默认模型
set "AI_MODEL="
rem 本机密钥文件存在则加载：其中含 AI 密钥、数据库口令与工具链路径
if exist "%ROOT%ai-key.local.bat" call "%ROOT%ai-key.local.bat"
rem 兼容旧命名：把 DB_PASSWORD 转成脚本内部使用的 DB_PASS
if defined DB_PASSWORD set "DB_PASS=%DB_PASSWORD%"

rem ================= 1/5 工具链检查（自动探测，不依赖写死路径）=================
rem 探测 JDK：要求 17 及以上
call :resolve_java
rem 没找到 JDK 直接报错退出，否则后续构建必然失败
if not defined JAVA_HOME goto :err_java
rem 探测 Maven
call :resolve_maven
rem 没找到 Maven 直接报错退出
if not defined MAVEN_HOME goto :err_maven
rem 探测 MySQL 命令行客户端
call :resolve_mysql
rem 没找到 mysql.exe 则无法初始化数据库，直接报错
if not defined MYSQL goto :err_mysql
rem 校验工程目录结构：pom.xml 存在才算路径正确
if not exist "%SERVER_DIR%\pom.xml" goto :err_dir

rem 把 JDK 与 Maven 的 bin 目录加到 PATH 最前面，优先使用探测到的版本
set "PATH=%JAVA_HOME%\bin;%MAVEN_HOME%\bin;%PATH%"
rem 强制 Maven 用 UTF-8 编码，避免中文注释与资源文件乱码
set "MAVEN_OPTS=%MAVEN_OPTS% -Dfile.encoding=UTF-8"
rem 回显各项探测结果，便于使用者确认用到的具体版本与路径
echo [1/5] Java  %JAVA_VER%
echo       JAVA_HOME   %JAVA_HOME%
echo       MAVEN_HOME  %MAVEN_HOME%
echo       MySQL       %MYSQL%

rem ================= 2/5 AI 密钥状态 =================
rem 没有密钥则跳过 AI 分支
if not defined AI_API_KEY goto :no_key
rem 有密钥：提示已接入，并回显网关地址与模型
echo [2/5] 已加载本地 AI 密钥：%AI_ENDPOINT%
echo       分析模型 %AI_MODEL%
rem 继续做端口检查
goto :check_port
rem 无密钥分支的标签
:no_key
rem 提示将以规则模式运行（分析功能仍可用，只是不调用大模型）
echo [2/5] 未配置 AI 密钥，将自动回落规则模式

rem ================= 3/5 端口检查 =================
rem 端口检查的入口标签（无密钥分支会跳到这里）
:check_port
rem 调用子过程，查出占用端口的进程号
call :get_port_pid
rem 没有进程号说明端口空闲
if not defined PID goto :port_free
rem 端口被占用：提示占用进程号并询问如何处理
echo [3/5] %APP_PORT% 端口已被占用，PID=%PID%，服务可能已在运行
rem 交互式询问：15 秒内无输入默认选择 Y（停止旧进程后启动）
"%SystemRoot%\System32\choice.exe" /C YN /N /T 15 /D Y /M "      停止旧进程并重新启动吗？Y=重启 N=只打开页面 : "
rem 选择 N 则只打开页面，不动进程
if errorlevel 2 goto :open_only
rem 选择 Y：先终止占用端口的旧进程
echo       正在停止 PID %PID% ...
rem taskkill 强制结束，输出丢弃以免干扰界面
taskkill /F /PID %PID% >nul 2>&1
rem 等 2 秒让端口真正释放，再继续
"%SystemRoot%\System32\timeout.exe" /t 2 /nobreak >nul
rem 继续做数据库检查
goto :db_check
rem 端口空闲分支的标签
:port_free
rem 提示端口可用
echo [3/5] %APP_PORT% 端口空闲

rem ================= 4/5 数据库检查 =================
rem 数据库检查的入口标签（端口分支都会跳到这里）
:db_check
rem 先按无口令方式构造连接参数
set "MYSQL_AUTH=-u%DB_USER%"
rem 有口令时追加 -p，注意 -p 与口令之间不能有空格
if defined DB_PASS set "MYSQL_AUTH=%MYSQL_AUTH% -p%DB_PASS%"
rem 用 select 1 探测服务是否可用，输出丢弃只看返回码
"%MYSQL%" %MYSQL_AUTH% -e "select 1" >nul 2>&1
rem 连不上库（服务未启动或口令错误）转错误处理
if errorlevel 1 goto :err_db_server
rem 表数量初始化为 0，下面通过查询覆盖
set "TABLES=0"
rem 统计该库已存在的表数量，结果写入临时文件
"%MYSQL%" %MYSQL_AUTH% -N -B -e "select count(*) from information_schema.tables where table_schema='%DB_NAME%'" >"%TEMP%\ai_tables.txt" 2>nul
rem 读取临时文件到变量，避免直接解析命令输出
if exist "%TEMP%\ai_tables.txt" set /p TABLES=<"%TEMP%\ai_tables.txt"
rem 删除临时文件，用完即清
del "%TEMP%\ai_tables.txt" >nul 2>&1
rem 表数不为 0 说明已初始化过，直接进入启动阶段
if not "%TABLES%"=="0" goto :db_ok
rem 库不存在或为空：提示正在初始化
echo [4/5] 数据库 %DB_NAME% 不存在或为空，正在初始化...
rem 调用子过程执行建表与种子数据导入
call :init_db
rem 初始化失败转错误处理
if errorlevel 1 goto :err_init
rem 提示初始化完成（11 张表 + 演示数据）
echo       初始化完成：11 张表 + 演示数据
rem 跳转到启动阶段
goto :start_app
rem 已初始化分支的标签
:db_ok
rem 回显当前表数量，便于确认库状态
echo [4/5] 数据库 %DB_NAME% 已就绪，共 %TABLES% 张表

rem ================= 5/5 启动服务 =================
rem 启动阶段的入口标签
:start_app
rem 提示首次构建耗时：需要下载依赖并编译
echo [5/5] 正在启动服务，首次构建约需 1 到 2 分钟...
rem 说明启动方式：ai profile；无密钥会自动降级为规则模式
echo       运行模式：AI（profile=ai，未配置密钥时自动降级规则模式），端口 %APP_PORT%
rem 提示日志中出现 Started 即表示启动完成
echo       日志出现 Started ResumeApplication 后会自动打开浏览器
echo.
rem 后台隐藏启动一个 PowerShell 轮询：首页返回 200 就自动打开浏览器（最多等 240 秒）
start "" /min powershell -NoProfile -ExecutionPolicy Bypass -WindowStyle Hidden -Command "for($i=0;$i -lt 240;$i++){try{$r=Invoke-WebRequest -Uri '%APP_URL%' -UseBasicParsing -TimeoutSec 2;if($r.StatusCode -eq 200){Start-Process '%APP_URL%';break}}catch{};Start-Sleep -Seconds 1}"

rem 激活 ai profile：启用 AI 模式，密钥从环境变量读取
set "SPRING_PROFILES_ACTIVE=ai"
rem 显式打开 AI 开关，避免配置文件被改后不生效
set "AI_ENABLED=true"
rem 服务端口：与前面的 APP_PORT 保持一致
set "SERVER_PORT=%APP_PORT%"
rem 以下三个变量由 Spring Boot 直接读取，无需改动任何配置文件
rem 以环境变量形式传给 Spring Boot，避免明文口令出现在任何配置文件里
rem 数据库账号：传给 Spring 的数据源配置
set "DB_USERNAME=%DB_USER%"
rem 数据库口令：同上，仅本次进程有效
set "DB_PASSWORD=%DB_PASS%"

rem 进入后端工程目录，mvn 需要在此目录找到 pom.xml
pushd "%SERVER_DIR%"
rem 前台启动应用：控制台保留日志，按 Ctrl+C 可停止；日志控制台编码设为 GBK
call "%MAVEN_HOME%\bin\mvn.cmd" spring-boot:run "-Dspring-boot.run.arguments=--server.port=%APP_PORT% --spring.profiles.active=ai --logging.charset.console=GBK"
rem 记录 Maven 的退出码，用于最后判断启动是否成功
set "MVN_RC=%ERRORLEVEL%"
rem 返回原目录，不影响脚本后续逻辑
popd

rem 启动结束后的收尾提示
echo.
rem 非 0 退出码说明启动失败，提示查看上方日志
if not "%MVN_RC%"=="0" echo [提示] 构建或启动失败（退出码 %MVN_RC%），请查看上方 Maven 输出。
rem 提示如何停止服务，以及如何再次启动
echo 服务已退出。关闭本窗口即可；如需再次启动，请重新双击本脚本。
rem 暂停等待用户按键，避免窗口一闪而过看不到错误
pause
rem 以 Maven 的退出码结束脚本，便于外部调用判断结果
exit /b %MVN_RC%

rem ================= 只打开页面 =================
rem 该分支的标签
:open_only
rem 回显将要打开的地址
echo       直接打开页面：%APP_URL%
rem 用默认浏览器打开首页
start "" "%APP_URL%"
rem 等 2 秒，让浏览器有时间启动
"%SystemRoot%\System32\timeout.exe" /t 2 /nobreak >nul
rem 正常退出，不返回错误码
exit /b 0

rem ================= 子过程：初始化数据库 =================
rem 该子过程的标签
:init_db
rem 进入数据库脚本目录
pushd "%DB_DIR%"
rem 执行建表脚本：显式指定 utf8mb4，避免中文数据乱码
"%MYSQL%" %MYSQL_AUTH% --default-character-set=utf8mb4 < schema.sql
rem 建表失败跳到统一失败出口
if errorlevel 1 goto :init_fail
rem 导入演示数据
"%MYSQL%" %MYSQL_AUTH% --default-character-set=utf8mb4 < data.sql
rem 导入失败同样跳到失败出口
if errorlevel 1 goto :init_fail
rem 回到原目录
popd
rem 成功返回 0
exit /b 0
rem 失败出口的标签
:init_fail
rem 失败时也要回到原目录，避免污染调用方的当前目录
popd
rem 返回 1，由调用处判断
exit /b 1

rem ================= 子过程：取端口监听进程 =================
rem 该子过程的标签
:get_port_pid
rem 先清空，避免残留上次的结果
set "PID="
rem 从 netstat 输出里取第 5 列（PID），只匹配 LISTENING 且端口精确匹配
for /f "tokens=5" %%p in ('netstat -ano ^| findstr /C:"LISTENING" ^| findstr /C:":%APP_PORT% "') do set "PID=%%p"
rem 返回调用处
goto :eof

rem ================= 子过程：探测 JDK（要求 17 及以上）=================
rem 该子过程的标签
:resolve_java
rem 环境变量里没有 JAVA_HOME 就直接扫描常见安装目录
if not defined JAVA_HOME goto :rj_scan
rem JAVA_HOME 指向的目录里没有 java.exe 则视为无效
if not exist "%JAVA_HOME%\bin\java.exe" goto :rj_clear
rem 校验该 JDK 的版本是否满足要求
call :java_ok "%JAVA_HOME%"
rem 版本满足则直接返回，不再扫描
if not errorlevel 1 goto :eof
rem 无效 JAVA_HOME 的清理标签
:rj_clear
rem 清空，进入扫描流程
set "JAVA_HOME="
rem 扫描流程的标签
:rj_scan
rem 依次尝试常见安装位置（不同发行版与盘符）
for /d %%d in ("%ProgramFiles%\Java\*" "%ProgramFiles%\Eclipse Adoptium\*" "D:\Program Files\Java\*" "%USERPROFILE%\.jdks\*") do call :try_java "%%~fd"
rem 已找到则返回
if defined JAVA_HOME goto :eof
rem 最后再尝试 PATH 里的 java.exe
for /f "delims=" %%p in ('where java.exe 2^>nul') do call :try_java_path "%%~fp"
rem 返回调用处
goto :eof

rem 子过程：尝试某个目录是否是合格 JDK
:try_java
rem 已找到就不再重复尝试
if defined JAVA_HOME goto :eof
rem 目录下没有 java.exe 直接跳过
if not exist "%~1\bin\java.exe" goto :eof
rem 校验版本
call :java_ok "%~1"
rem 版本不满足则跳过
if errorlevel 1 goto :eof
rem 版本满足：记录 JAVA_HOME
set "JAVA_HOME=%~1"
rem 返回调用处
goto :eof

rem 子过程：从 java.exe 路径反推 JDK 根目录
:try_java_path
rem 该子过程的标签
if defined JAVA_HOME goto :eof
rem 已找到则跳过
set "CAND=%~dp1"
rem 取 java.exe 所在目录（含结尾反斜杠）
set "CAND=%CAND:~0,-1%"
rem 去掉结尾反斜杠，得到 bin 目录
for %%d in ("%CAND%\..") do call :try_java "%%~fd"
rem 取上一级目录，即 JDK 根目录
goto :eof

rem 子过程：判断某个 JDK 的主版本是否不低于 17
:java_ok
rem 版本号变量先清空
set "JV="
rem 把 java -version 的输出写到临时文件（该命令输出到错误流）
"%~1\bin\java.exe" -version >"%TEMP%\ai_java_ver.txt" 2>&1
rem 从输出里取版本号字段；只取第一次出现的
for /f "tokens=3" %%v in ('findstr /i "version" "%TEMP%\ai_java_ver.txt"') do if not defined JV set "JV=%%~v"
rem 删除临时文件
del "%TEMP%\ai_java_ver.txt" >nul 2>&1
rem 没解析到版本号视为失败
if not defined JV exit /b 1
rem 主版本号分段变量
set "JV1="
rem 次版本号分段变量
set "JV2="
rem 取第一段（1.x 形式里是 1）
for /f "tokens=1 delims=." %%a in ("%JV%") do set "JV1=%%a"
rem 取第二段（1.x 形式里是真实主版本）
for /f "tokens=2 delims=." %%b in ("%JV%") do set "JV2=%%b"
rem 1.x 形式：真实主版本在第二段
if "%JV1%"=="1" set "JVMAJ=%JV2%"
rem 跳到比较逻辑
if "%JV1%"=="1" goto :java_cmp
rem 9 及以上形式：第一段即主版本
set "JVMAJ=%JV1%"
rem 比较逻辑的标签
:java_cmp
rem 仍未取到主版本则失败
if not defined JVMAJ exit /b 1
rem 主版本不低于 17：记录完整版本号用于回显
if %JVMAJ% GEQ 17 set "JAVA_VER=%JV%"
rem 满足要求返回 0
if %JVMAJ% GEQ 17 exit /b 0
rem 不满足返回 1
exit /b 1

rem ================= 子过程：探测 Maven =================
rem 该子过程的标签
:resolve_maven
rem 环境变量里没有 MAVEN_HOME 就直接扫描
if not defined MAVEN_HOME goto :rm_scan
rem 目录下没有 mvn.cmd 则视为无效并清空
if not exist "%MAVEN_HOME%\bin\mvn.cmd" set "MAVEN_HOME="
rem 有效则直接返回
if defined MAVEN_HOME goto :eof
rem 扫描流程的标签
:rm_scan
rem 先尝试 PATH 里的 mvn.cmd
for /f "delims=" %%m in ('where mvn.cmd 2^>nul') do call :try_maven "%%~fpm"
rem 已找到则返回
if defined MAVEN_HOME goto :eof
rem 再扫描常见安装目录（版本号通配）
for /d %%d in ("%ProgramFiles%\apache-maven-*" "%ProgramFiles%\maven-*" "D:\Program Files\maven-*" "D:\Program Files\apache-maven-*" "C:\apache-maven-*" "%USERPROFILE%\apache-maven-*") do call :try_maven_dir "%%~fd"
rem 返回调用处
goto :eof

rem 子过程：从 mvn.cmd 路径反推 Maven 根目录
:try_maven
rem 已找到则跳过
if defined MAVEN_HOME goto :eof
rem 取 bin 的上一级目录
for %%d in ("%~dp1..") do call :try_maven_dir "%%~fd"
rem 返回调用处
goto :eof

rem 子过程：判断某个目录是否是合格 Maven 根目录
:try_maven_dir
rem 已找到则跳过
if defined MAVEN_HOME goto :eof
rem 存在 bin\mvn.cmd 即认为合格
if exist "%~1\bin\mvn.cmd" set "MAVEN_HOME=%~1"
rem 返回调用处
goto :eof

rem ================= 子过程：探测 MySQL 客户端 =================
rem 该子过程的标签
:resolve_mysql
rem 已配置且文件存在则直接返回
if defined MYSQL if exist "%MYSQL%" goto :eof
rem 优先尝试 MySQL 5.5 的默认安装路径
for %%p in ("%ProgramFiles%\MySQL\MySQL Server 5.5\bin\mysql.exe") do if exist "%%~fp" set "MYSQL=%%~fp"
rem 已找到则返回
if defined MYSQL goto :eof
rem 再尝试 PATH 里的 mysql.exe
for /f "delims=" %%m in ('where mysql.exe 2^>nul') do if not defined MYSQL set "MYSQL=%%~fm"
rem 已找到则返回
if defined MYSQL goto :eof
rem 最后扫描 Program Files 下的 MySQL Server* 目录
for /d %%d in ("%ProgramFiles%\MySQL\MySQL Server*" "D:\Program Files\MySQL\MySQL Server*") do if not defined MYSQL if exist "%%~fd\bin\mysql.exe" set "MYSQL=%%~fd\bin\mysql.exe"
rem 返回调用处
goto :eof

rem ================= 错误处理 =================
rem 找不到 JDK 的错误分支
:err_java
rem 给出结论：未找到合格 JDK
echo [错误] 未找到 JDK 17 及以上版本。
rem 给出解决方向：安装 JDK 17+ 或在密钥文件里指定 JAVA_HOME
echo        请安装 JDK 17+，或在 ai-key.local.bat 中设置 JAVA_HOME 指向安装目录。
rem 跳到统一退出
goto :die
rem 找不到 Maven 的错误分支
:err_maven
rem 给出结论
echo [错误] 未找到 Maven（mvn.cmd）。
rem 给出解决方向：装 Maven 或显式指定 MAVEN_HOME
echo        请确认 Maven 已安装并加入 PATH，或在 ai-key.local.bat 中设置 MAVEN_HOME。
rem 跳到统一退出
goto :die
rem 找不到 MySQL 客户端的错误分支
:err_mysql
rem 给出结论
echo [错误] 未找到 MySQL 命令行客户端 mysql.exe。
rem 给出解决方向：装客户端或把 bin 目录加入 PATH
echo        请确认已安装 MySQL 5.5 客户端，或在 PATH 中加入其 bin 目录。
rem 跳到统一退出
goto :die
rem 工程目录结构不对的错误分支
:err_dir
rem 回显实际查找的路径，便于排查目录被移动
echo [错误] 未找到项目目录：%SERVER_DIR%\pom.xml
rem 跳到统一退出
goto :die
rem 数据库连接失败的错误分支
:err_db_server
rem 给出结论与账号信息
echo [错误] 无法连接 MySQL 3306（账号 %DB_USER%）。
rem 给出解决方向：启动服务并核对口令
echo        请先启动 MySQL 服务，并确认 ai-key.local.bat 中的 DB_USERNAME / DB_PASSWORD 正确。
rem 跳到统一退出
goto :die
rem 数据库初始化失败的错误分支
:err_init
rem 提示查看上方 MySQL 报错
echo [错误] 数据库初始化失败，请查看上方 MySQL 输出。
rem 列出常见原因：口令错误、库已存在、字符集冲突
echo        常见原因：口令错误、MySQL 未启动、库名冲突。
rem 跳到统一退出
goto :die

rem 统一退出标签
:die
rem 空行，让错误信息与后续提示分开
echo.
rem 暂停等待按键，保证用户能看到错误信息
pause
rem 以失败码退出
exit /b 1
