@echo off
setlocal
rem pw - single entry point for the framework (orchestration facade).
rem Classpath comes from pw-cli\target\lib, so nothing has to be assembled by hand.
rem Keep this file ASCII-only: .cmd is read with the console code page, not UTF-8.
set "ROOT=%~dp0"
if exist "%ROOT%pw-cli\target\lib" goto run
echo [pw] pw-cli is not built yet: "%ROOT%pw-cli\target\lib" is missing. 1>&2
echo      Run install.cmd, or: mvn -o -B -pl pw-cli -am -DskipTests package 1>&2
exit /b 4
:run
java -cp "%ROOT%pw-cli\target\classes;%ROOT%pw-cli\target\lib\*" com.hsbc.cmb.hk.dbb.automation.framework.cli.PwCli %*
exit /b %ERRORLEVEL%
