@echo off
setlocal
set "DK_HOME=%~dp0"
set "DK_HOME=%DK_HOME:~0,-1%"
"%DK_HOME%\runtime\bin\java.exe" -Ddcmknife.home="%DK_HOME%" -Djava.library.path="%DK_HOME%\lib\native" -Dorg.sqlite.lib.path="%DK_HOME%\lib\native" -Xss1m -cp "%DK_HOME%\lib\*" io.dcmknife.cli.Main %*
exit /b %ERRORLEVEL%
