@echo off
setlocal EnableDelayedExpansion
for %%i in ("%~dp0..") do set "ROOT=%%~fi"
set "VERSION_FILE=%ROOT%\current.version"
if not exist "%VERSION_FILE%" (
  echo pw-mcp: missing %VERSION_FILE%; run "pw mcp use ^<version^>" 1>&2
  exit /b 4
)
set "VERSION="
for /f "usebackq delims=" %%v in ("%VERSION_FILE%") do set "VERSION=%%v"
if "%VERSION%"=="" (
  echo pw-mcp: empty %VERSION_FILE%; run "pw mcp use ^<version^>" 1>&2
  exit /b 4
)
set "VERSION_DIR=%ROOT%\versions\%VERSION%"
set "ARGS_FILE=%VERSION_DIR%\launcher.args"
if not exist "%ARGS_FILE%" (
  echo pw-mcp: missing %ARGS_FILE%; reinstall version %VERSION% 1>&2
  exit /b 4
)
rem  客户端参数只能描述 serve 调用，不得夹带 JVM 选项：信任锚、出站策略与
rem  暴露面只允许由启动进程提供。除 serve/--config 外，所有开关和参数文件
rem  (-D/-X/-XX/-javaagent/@file 等) 都在进入 java @launcher.args 前拒绝。
set "BAD_ARG="
for %%a in (%*) do (
  set "ARG=%%~a"
  if /I "!ARG!"=="serve" (
    rem allowed
  ) else if "!ARG!"=="--config" (
    rem allowed
  ) else if "!ARG:~0,1!"=="-" (
    set "BAD_ARG=%%~a"
  ) else if "!ARG:~0,1!"=="@" (
    set "BAD_ARG=%%~a"
  )
)
if defined BAD_ARG (
  echo pw-mcp: JVM options are not allowed in client args: !BAD_ARG! 1>&2
  exit /b 4
)
java @"%ARGS_FILE%" %*
exit /b %ERRORLEVEL%
