@echo off
setlocal
rem Build the framework and install its runtime into %PW_HOME%\lib
rem (default %USERPROFILE%\.pw\lib). pw.cmd, pw and the IDE bridge scripts all
rem read their classpath from that directory, so it never lives in target\.
rem Keep this file ASCII-only: .cmd is read with the console code page, not UTF-8.
if not defined PW_HOME set "PW_HOME=%USERPROFILE%\.pw"
set "LIB=%PW_HOME%\lib"
call mvn -o -am clean install -DskipTests "-Dcve.gate.skip=true" "-Dcheckstyle.skip=true" "-Dspotbugs.skip=true"
if errorlevel 1 exit /b %ERRORLEVEL%
if not exist "%LIB%" mkdir "%LIB%"
copy /y "pw-cli\target\lib\*.jar" "%LIB%" >nul
copy /y "pw-cli\target\pw-cli-*.jar" "%LIB%" >nul
echo [pw] runtime installed: "%LIB%"
exit /b 0
