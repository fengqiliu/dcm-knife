@echo off
setlocal
set "DK_HOME=%~dp0"
set "DK_HOME=%DK_HOME:~0,-1%"
call :check_path || exit /b 2
"%DK_HOME%\runtime\bin\java.exe" -Ddcmknife.home="%DK_HOME%" -Djava.library.path="%DK_HOME%\lib\native" -Dorg.sqlite.lib.path="%DK_HOME%\lib\native" -Xss1m -cp "%DK_HOME%\lib\*" io.dcmknife.cli.Main %*
exit /b %ERRORLEVEL%

rem java.exe reads its own location and its arguments in the system ANSI code page, so it cannot start
rem from a folder whose name that code page cannot represent (for example Chinese on English Windows).
rem Round-trip the path through the ANSI code page and stop with an explanation if anything is lost.
rem The message is English on purpose: exactly these consoles cannot display Chinese.
:check_path
set "DK_ACP="
for /f "tokens=3" %%a in ('reg query "HKLM\SYSTEM\CurrentControlSet\Control\Nls\CodePage" /v ACP 2^>nul') do set "DK_ACP=%%a"
if not defined DK_ACP exit /b 0
if "%DK_ACP%"=="65001" exit /b 0
set "DK_CP="
for /f "tokens=*" %%c in ('chcp') do for %%n in (%%c) do set "DK_CP=%%n"
if not defined DK_CP exit /b 0
set "DK_CP=%DK_CP:.=%"
chcp %DK_ACP% >nul 2>&1 || exit /b 0
set "DK_ANSI="
for /f "tokens=1* delims==" %%a in ('set DK_HOME') do if /i "%%a"=="DK_HOME" set "DK_ANSI=%%b"
chcp %DK_CP% >nul 2>&1
if "%DK_ANSI%"=="%DK_HOME%" exit /b 0
>&2 echo dcmknife cannot start from this folder: its path contains characters that the Windows
>&2 echo system code page %DK_ACP% cannot represent, so the bundled Java runtime cannot load.
>&2 echo(  "%DK_HOME%"
>&2 echo Move the dcmknife folder to a path with only English letters, digits and spaces
>&2 echo (for example C:\dcmknife), or set the Windows system locale to Chinese and restart.
exit /b 1
