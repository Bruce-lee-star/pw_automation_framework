@echo off
setlocal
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
java @"%ARGS_FILE%" %*
exit /b %ERRORLEVEL%
