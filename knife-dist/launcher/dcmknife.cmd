@echo off
setlocal
set "DK_HOME=%~dp0"
set "DK_HOME=%DK_HOME:~0,-1%"
"%DK_HOME%\runtime\bin\java.exe" -Ddcmknife.home="%DK_HOME%" -Xss1m -cp "%DK_HOME%\lib\*" io.dcmknife.cli.Main %*
exit /b %ERRORLEVEL%
