@echo off
rem Smoke test for a win-x64 package: unzip into a path with Chinese characters and spaces,
rem run "version", start "scp store" on a free port and "echo" it, then index with "scp qr --reindex-only"
rem and check that SQLite loaded its native library from lib\native instead of extracting it to a temp directory.
rem Java cannot start from a path the system ANSI code page cannot represent: where that code page has no
rem Chinese (English Windows) the package is unzipped into "smoke test" instead. Finally the package is moved
rem into a folder named with an emoji, which no ANSI code page represents, and the launcher must refuse it
rem with its explanation (skipped when the system code page is UTF-8).
rem
rem Usage:  smoke.cmd <dcmknife-<ver>-win-x64.zip>
rem Prints "SMOKE OK" and exits 0 on success.
rem
rem This file is ASCII on purpose (no code page dependence); the Chinese directory name is built
rem by PowerShell from code points and only ever travels through the environment and "for" loops.
setlocal EnableExtensions
rem Started from PowerShell 7 (pwsh), Windows PowerShell would inherit pwsh's PSModulePath and load its
rem incompatible Archive module, breaking Expand-Archive. An empty value makes it use its own defaults.
set "PSModulePath="

if "%~1"=="" (
  echo usage: smoke.cmd ^<zip^> 1>&2
  exit /b 2
)
set "ZIP=%~f1"
if not exist "%ZIP%" (
  echo SMOKE FAIL: zip not found: %ZIP% 1>&2
  exit /b 2
)

set "ROOT=%TEMP%\dk-smoke-%RANDOM%%RANDOM%"
set "WORK="
set "DK="
set "PORT="
mkdir "%ROOT%" || goto :fail_mkdir

rem 1. unzip into "<ROOT>\<Chinese> <Chinese>" (a Chinese name with a space in the middle)
powershell -NoProfile -ExecutionPolicy Bypass -Command "$n = -join ([char[]](0x5192,0x70DF,0x20,0x6D4B,0x8BD5)); $acp = [int](Get-ItemProperty 'HKLM:\SYSTEM\CurrentControlSet\Control\Nls\CodePage').ACP; if ($acp -ne 65001) { $e = [Text.Encoding]::GetEncoding($acp); if ($e.GetString($e.GetBytes($n)) -ne $n) { $n = 'smoke test'; Write-Host ('smoke: code page ' + $acp + ' has no Chinese, unzipping into ' + $n) } }; $d = Join-Path $env:ROOT $n; New-Item -ItemType Directory -Path $d | Out-Null; Expand-Archive -LiteralPath $env:ZIP -DestinationPath $d -Force"
if errorlevel 1 goto :fail_unzip
for /d %%d in ("%ROOT%\*") do set "WORK=%%~fd"
if not defined WORK goto :fail_unzip
for /d %%d in ("%WORK%\dcmknife-*") do set "DK=%%~fd"
if not defined DK goto :fail_unzip
if not exist "%DK%\runtime\bin\java.exe" goto :fail_layout
if not exist "%DK%\config\.keep" goto :fail_layout
if not exist "%DK%\data\.keep" goto :fail_layout
if not exist "%DK%\logs\.keep" goto :fail_layout
if not exist "%DK%\lib\native\sqlitejdbc.dll" goto :fail_layout

rem 2. version
call "%DK%\dcmknife.cmd" version --format json > "%WORK%\version.out" 2> "%WORK%\version.err"
if errorlevel 1 goto :fail_version
findstr /r /c:"ok.:true" "%WORK%\version.out" >nul || goto :fail_version

rem 3. scp store in the background; --max-associations 1 lets it exit right after the echo,
rem    --duration 20 is the safety net
start "" /b cmd /c ""%DK%\dcmknife.cmd" scp store --port 0 --duration 20 --max-associations 1 --format jsonl > "%WORK%\scp.out" 2> "%WORK%\scp.err""
set /a TRIES=0
:wait_port
findstr /c:"scp_started" "%WORK%\scp.out" >nul 2>&1 && goto :port_ready
set /a TRIES+=1
if %TRIES% GEQ 30 goto :fail_port
ping -n 2 127.0.0.1 >nul
goto :wait_port
:port_ready
for /f "usebackq delims=" %%p in (`powershell -NoProfile -Command "$f = Join-Path $env:WORK 'scp.out'; $l = Select-String -LiteralPath $f -Pattern 'scp_started' | Select-Object -First 1; if ($l -and $l.Line -match 'port.:(\d+)') { $matches[1] }"`) do set "PORT=%%p"
if not defined PORT goto :fail_port

rem 4. echo it
call "%DK%\dcmknife.cmd" echo DCMKNIFE@127.0.0.1:%PORT% --format json > "%WORK%\echo.out" 2> "%WORK%\echo.err"
if errorlevel 1 goto :fail_echo
findstr /r /c:"ok.:true" "%WORK%\echo.out" >nul || goto :fail_echo

rem 5. wait for the scp to finish (its last jsonl line is the result event)
set /a TRIES=0
:wait_scp
findstr /r /c:"event.:.result" "%WORK%\scp.out" >nul 2>&1 && goto :scp_done
set /a TRIES+=1
if %TRIES% GEQ 40 goto :fail_scp
ping -n 2 127.0.0.1 >nul
goto :wait_scp
:scp_done
findstr /r /c:"ok.:true" "%WORK%\scp.out" >nul || goto :fail_scp

rem 6. QR index (SQLite) with the bundled native library. TMP and TEMP point at an empty directory
rem    for this call: without -Dorg.sqlite.lib.path the driver would extract sqlitejdbc.dll there.
mkdir "%ROOT%\tmp"
setlocal
set "TMP=%ROOT%\tmp"
set "TEMP=%ROOT%\tmp"
call "%DK%\dcmknife.cmd" scp qr --reindex-only --format json > "%WORK%\qr.out" 2> "%WORK%\qr.err"
endlocal
findstr /r /c:"ok.:true" "%WORK%\qr.out" >nul || goto :fail_qr
if not exist "%DK%\data\index.db" goto :fail_qr
if exist "%ROOT%\tmp\sqlite-*" goto :fail_sqlite_tmp

rem 7. a folder name outside the ANSI code page: the launcher explains instead of failing inside java.exe
set "ACP="
for /f "tokens=3" %%a in ('reg query "HKLM\SYSTEM\CurrentControlSet\Control\Nls\CodePage" /v ACP 2^>nul') do set "ACP=%%a"
if "%ACP%"=="65001" goto :path_done
ping -n 3 127.0.0.1 >nul
powershell -NoProfile -Command "$d = New-Item -ItemType Directory -Path (Join-Path $env:ROOT ([char]::ConvertFromUtf32(0x1F600))); Move-Item -LiteralPath $env:DK -Destination $d.FullName"
if errorlevel 1 goto :fail_path
set "BAD="
for /d %%d in ("%ROOT%\*") do if not "%%~fd"=="%WORK%" if not "%%~nxd"=="tmp" set "BAD=%%~fd"
if not defined BAD goto :fail_path
set "DK="
for /d %%d in ("%BAD%\dcmknife-*") do set "DK=%%~fd"
if not defined DK goto :fail_path
call "%DK%\dcmknife.cmd" version --format json > "%WORK%\path.out" 2> "%WORK%\path.err"
if not errorlevel 2 goto :fail_path
findstr /c:"cannot start from this folder" "%WORK%\path.err" >nul || goto :fail_path
:path_done

rem let the JVM release its files, then clean up
ping -n 3 127.0.0.1 >nul
rmdir /s /q "%ROOT%" >nul 2>&1
echo SMOKE OK
exit /b 0

:fail_mkdir
echo SMOKE FAIL: cannot create %ROOT% 1>&2
exit /b 1
:fail_unzip
echo SMOKE FAIL: cannot unzip %ZIP% (work dir: %ROOT%) 1>&2
exit /b 1
:fail_layout
echo SMOKE FAIL: unexpected package layout (work dir: %ROOT%) 1>&2
exit /b 1
:fail_version
echo SMOKE FAIL: version did not succeed (see %WORK%\version.out and version.err) 1>&2
if exist "%WORK%\version.out" type "%WORK%\version.out" 1>&2
if exist "%WORK%\version.err" type "%WORK%\version.err" 1>&2
exit /b 1
:fail_port
echo SMOKE FAIL: scp store did not report a port (see %WORK%\scp.out and scp.err) 1>&2
if exist "%WORK%\scp.out" type "%WORK%\scp.out" 1>&2
if exist "%WORK%\scp.err" type "%WORK%\scp.err" 1>&2
exit /b 1
:fail_echo
echo SMOKE FAIL: echo to port %PORT% did not succeed (see %WORK%\echo.out and echo.err) 1>&2
if exist "%WORK%\echo.out" type "%WORK%\echo.out" 1>&2
if exist "%WORK%\echo.err" type "%WORK%\echo.err" 1>&2
exit /b 1
:fail_scp
echo SMOKE FAIL: scp store did not finish ok (see %WORK%\scp.out and scp.err) 1>&2
if exist "%WORK%\scp.out" type "%WORK%\scp.out" 1>&2
if exist "%WORK%\scp.err" type "%WORK%\scp.err" 1>&2
exit /b 1
:fail_qr
echo SMOKE FAIL: scp qr --reindex-only did not succeed (see %WORK%\qr.out and qr.err) 1>&2
if exist "%WORK%\qr.out" type "%WORK%\qr.out" 1>&2
if exist "%WORK%\qr.err" type "%WORK%\qr.err" 1>&2
exit /b 1
:fail_path
echo SMOKE FAIL: the launcher did not explain a folder name outside code page %ACP% 1>&2
if exist "%WORK%\path.out" type "%WORK%\path.out" 1>&2
if exist "%WORK%\path.err" type "%WORK%\path.err" 1>&2
exit /b 1
:fail_sqlite_tmp
echo SMOKE FAIL: sqlite native library was extracted to the temp directory instead of lib\native 1>&2
exit /b 1
