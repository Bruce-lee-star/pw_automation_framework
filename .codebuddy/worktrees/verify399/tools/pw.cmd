@echo off
setlocal
rem pw - single entry point for the framework (orchestration facade).
rem The runtime lives in %PW_HOME%\lib (default %USERPROFILE%\.pw\lib), installed by install.cmd.
rem Keep this file ASCII-only: .cmd is read with the console code page, not UTF-8.
if not defined PW_HOME set "PW_HOME=%USERPROFILE%\.pw"
set "LIB=%PW_HOME%\lib"
if exist "%LIB%\*" goto run
echo [pw] runtime is not installed: "%LIB%" is missing. 1>&2
echo      Run install.cmd (Windows) or install.sh (POSIX) first. 1>&2
exit /b 4
:run
java -cp "%LIB%\*" com.hsbc.cmb.hk.dbb.automation.framework.cli.PwCli %*
exit /b %ERRORLEVEL%
pause