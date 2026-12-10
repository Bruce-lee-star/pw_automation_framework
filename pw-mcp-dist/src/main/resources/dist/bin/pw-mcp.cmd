@echo off
setlocal
for %%i in ("%~dp0..") do set "ROOT=%%~fi"
java -cp "%ROOT%\lib\*" com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.distribution.McpLauncherMain %*
exit /b %ERRORLEVEL%
