; dcmknife 的 Windows 安装程序。由 knife-dist/scripts/package-installer.py 调用，不单独编译。
; 需要 NSIS 3（Unicode）。本文件为 UTF-8，由 /INPUTCHARSET UTF8 指定。
;
; 按用户安装，不需要管理员权限。config、data、logs 仍在安装目录内，与便携版一致：
; 升级不动它们，卸载默认保留。静默安装：/S，可加 /D=<目录>（放在最后，不加引号）。
; 退出码：0 成功，2 没有安装，3 已安装但启动检查未通过。

Unicode true
!include MUI2.nsh
!include LogicLib.nsh
!include WinVer.nsh
!include x64.nsh
!include "${PAYLOAD_NSH}" ; 生成的 PayloadInstall / PayloadRemove

!define REG_UNINSTALL "Software\Microsoft\Windows\CurrentVersion\Uninstall\dcmknife"
!define START_MENU "$SMPROGRAMS\dcmknife"
!define DESKTOP_LINK "$DESKTOP\dcmknife.lnk"

Name "dcmknife ${VERSION}"
OutFile "${OUTFILE}"
BrandingText "dcmknife ${VERSION}"
RequestExecutionLevel user
ManifestDPIAware true
InstallDir "$LOCALAPPDATA\Programs\dcmknife"
InstallDirRegKey HKCU "${REG_UNINSTALL}" "InstallLocation"
AllowSkipFiles off
SetCompressor /SOLID lzma

VIProductVersion "${VERSION_NUMERIC}"
VIAddVersionKey /LANG=2052 "ProductName" "dcmknife"
VIAddVersionKey /LANG=2052 "ProductVersion" "${VERSION}"
VIAddVersionKey /LANG=2052 "FileVersion" "${VERSION}"
VIAddVersionKey /LANG=2052 "FileDescription" "dcmknife 安装程序"
VIAddVersionKey /LANG=2052 "LegalCopyright" ""

Var Problem

!define MUI_ICON "${ICON}"
!define MUI_UNICON "${ICON}"
!define MUI_WELCOMEFINISHPAGE_BITMAP "${NSISDIR}\Contrib\Graphics\Wizard\nsis3-metro.bmp"
!define MUI_ABORTWARNING
!define MUI_WELCOMEPAGE_TEXT "dcmknife 是 DICOM 对接调试工具，自带 Java 运行环境，可离线使用。$\r$\n$\r$\n安装只对当前用户生效，不需要管理员权限。升级时保留已有的节点配置、影像数据和日志。$\r$\n$\r$\n安装前请关闭正在运行的 dcmknife。"
!insertmacro MUI_PAGE_WELCOME
!define MUI_PAGE_CUSTOMFUNCTION_LEAVE CheckDirectoryPage
!define MUI_DIRECTORYPAGE_TEXT_TOP "配置、收到的影像和日志也保存在安装目录内，请选择有写入权限、空间充足的位置。可以选择已有的便携版目录，将其升级并保留数据。"
!insertmacro MUI_PAGE_DIRECTORY
!insertmacro MUI_PAGE_INSTFILES
!define MUI_FINISHPAGE_RUN "$INSTDIR\dcmknife-ui.exe"
!define MUI_FINISHPAGE_RUN_TEXT "启动 dcmknife"
!define MUI_FINISHPAGE_SHOWREADME ""
!define MUI_FINISHPAGE_SHOWREADME_TEXT "创建桌面快捷方式"
!define MUI_FINISHPAGE_SHOWREADME_FUNCTION CreateDesktopLink
!insertmacro MUI_PAGE_FINISH
!insertmacro MUI_UNPAGE_CONFIRM
!insertmacro MUI_UNPAGE_INSTFILES
!insertmacro MUI_LANGUAGE "SimpChinese"
SetFont /LANG=${LANG_SIMPCHINESE} "Microsoft YaHei UI" 9 ; 默认是宋体

; 正在运行的程序不能以写方式打开。只看文件是否被占用，不按进程名查找，以免误伤别处的便携版。
!macro CheckUnlocked FILE
  ${If} $Problem == ""
  ${AndIf} ${FileExists} "$INSTDIR\${FILE}"
    ClearErrors
    FileOpen $0 "$INSTDIR\${FILE}" a
    ${If} ${Errors}
      StrCpy $Problem "dcmknife 正在运行，或当前用户无权修改该目录：$\r$\n$INSTDIR$\r$\n$\r$\n请关闭 dcmknife 窗口、命令行中的 dcmknife 和使用它的 MCP 客户端，然后重试。"
    ${Else}
      FileClose $0
    ${EndIf}
  ${EndIf}
!macroend

!macro CheckNotRunning
  StrCpy $Problem ""
  !insertmacro CheckUnlocked "runtime\bin\java.exe"
  !insertmacro CheckUnlocked "dcmknife-ui.exe"
!macroend

; 检查 $INSTDIR 能否安装，不能时把原因写入 $Problem。
; 升级会删除旧的程序目录，所以只接受：新目录、空目录、dcmknife 目录，以及卸载后只剩数据的目录。
Function CheckTarget
  !insertmacro CheckNotRunning
  ${If} $Problem != ""
    Return
  ${EndIf}
  ${IfNot} ${FileExists} "$INSTDIR\dcmknife.cmd"
    FindFirst $0 $1 "$INSTDIR\*"
    ${DoWhile} $1 != ""
      ${If} $1 != "."
      ${AndIf} $1 != ".."
      ${AndIf} $1 != "config"
      ${AndIf} $1 != "data"
      ${AndIf} $1 != "logs"
        StrCpy $Problem "该目录已有其他文件，不能作为安装目录：$\r$\n$INSTDIR$\r$\n$\r$\n请选择空目录、新目录或已有的 dcmknife 目录。"
        ${Break}
      ${EndIf}
      FindNext $0 $1
    ${Loop}
    FindClose $0
    ${If} $Problem != ""
      Return
    ${EndIf}
  ${EndIf}
  ClearErrors
  CreateDirectory "$INSTDIR"
  GetTempFileName $0 "$INSTDIR"
  ${If} ${Errors}
    StrCpy $Problem "无法写入该目录：$\r$\n$INSTDIR$\r$\n$\r$\n请选择当前用户有写入权限的位置。"
  ${Else}
    Delete $0
  ${EndIf}
  RMDir "$INSTDIR" ; 只删除空目录，取消安装时不留痕迹
  ClearErrors
FunctionEnd

Function CheckDirectoryPage
  Call CheckTarget
  ${If} $Problem != ""
    MessageBox MB_OK|MB_ICONEXCLAMATION "$Problem"
    Abort
  ${EndIf}
FunctionEnd

Function CreateDesktopLink
  SetOutPath "$INSTDIR"
  CreateShortcut "${DESKTOP_LINK}" "$INSTDIR\dcmknife-ui.exe"
FunctionEnd

Function .onInit
  ${IfNot} ${RunningX64}
  ${OrIfNot} ${AtLeastWin10}
    MessageBox MB_OK|MB_ICONSTOP "dcmknife 需要 64 位 Windows 10 或更高版本。" /SD IDOK
    SetErrorLevel 2
    Quit
  ${EndIf}
FunctionEnd

Section "dcmknife"
  Call CheckTarget ; 静默安装没有目录页；界面安装时也可能在此期间启动了程序
  ${If} $Problem != ""
    DetailPrint "$Problem"
    MessageBox MB_OK|MB_ICONSTOP "$Problem" /SD IDOK
    SetErrorLevel 2
    Abort
  ${EndIf}

  ; 启动脚本加载 lib\*，旧版本的 jar 必须清掉，不能与新版本混用
  !insertmacro PayloadRemove
  ${If} ${FileExists} "$INSTDIR\lib\*.*"
  ${OrIf} ${FileExists} "$INSTDIR\runtime\*.*"
    MessageBox MB_OK|MB_ICONSTOP "无法删除旧版本的程序文件，请关闭占用该目录的程序后重新安装：$\r$\n$INSTDIR" /SD IDOK
    SetOutPath "$INSTDIR"
    File "${PAYLOAD}\dcmknife.cmd" ; 留下标记，重新安装时仍能识别该目录
    SetErrorLevel 2
    Abort
  ${EndIf}
  !insertmacro PayloadInstall
  WriteUninstaller "$INSTDIR\uninstall.exe"

  CreateDirectory "${START_MENU}"
  SetOutPath "$INSTDIR" ; 快捷方式的起始位置
  CreateShortcut "${START_MENU}\dcmknife.lnk" "$INSTDIR\dcmknife-ui.exe"
  ${DisableX64FSRedirection}
  CreateShortcut "${START_MENU}\dcmknife 命令行.lnk" "$SYSDIR\cmd.exe" "/k dcmknife.cmd --help" "$INSTDIR\dcmknife-ui.exe"
  ${EnableX64FSRedirection}

  WriteRegStr HKCU "${REG_UNINSTALL}" "DisplayName" "dcmknife"
  WriteRegStr HKCU "${REG_UNINSTALL}" "DisplayVersion" "${VERSION}"
  WriteRegStr HKCU "${REG_UNINSTALL}" "DisplayIcon" "$INSTDIR\dcmknife-ui.exe"
  WriteRegStr HKCU "${REG_UNINSTALL}" "Publisher" "dcmknife"
  WriteRegStr HKCU "${REG_UNINSTALL}" "InstallLocation" "$INSTDIR"
  WriteRegStr HKCU "${REG_UNINSTALL}" "UninstallString" '"$INSTDIR\uninstall.exe"'
  WriteRegStr HKCU "${REG_UNINSTALL}" "QuietUninstallString" '"$INSTDIR\uninstall.exe" /S'
  WriteRegDWORD HKCU "${REG_UNINSTALL}" "EstimatedSize" ${SIZE_KB}
  WriteRegDWORD HKCU "${REG_UNINSTALL}" "NoModify" 1
  WriteRegDWORD HKCU "${REG_UNINSTALL}" "NoRepair" 1

  DetailPrint "正在检查能否启动……"
  nsExec::ExecToStack /TIMEOUT=60000 '"$INSTDIR\dcmknife.cmd" version'
  Pop $0
  Pop $1
  ${If} $0 != 0
    DetailPrint "$1"
    MessageBox MB_OK|MB_ICONEXCLAMATION "文件已安装，但 dcmknife 没有正常启动（$0）。$\r$\n$\r$\n如果安装路径含有中文，而 Windows 的系统语言不是中文，请安装到只含英文字母、数字和空格的路径（例如 C:\dcmknife）。也请检查安全软件是否拦截了程序文件。" /SD IDOK
    SetErrorLevel 3
  ${EndIf}
SectionEnd

Section "Uninstall"
  ${IfNot} ${FileExists} "$INSTDIR\dcmknife.cmd"
  ${AndIfNot} ${FileExists} "$INSTDIR\dcmknife-ui.exe"
    MessageBox MB_OK|MB_ICONSTOP "这里不是 dcmknife 的安装目录：$\r$\n$INSTDIR" /SD IDOK
    SetErrorLevel 2
    Abort
  ${EndIf}
  ${Do}
    !insertmacro CheckNotRunning
    ${If} $Problem == ""
      ${Break}
    ${EndIf}
    MessageBox MB_RETRYCANCEL|MB_ICONEXCLAMATION "$Problem" /SD IDCANCEL IDRETRY +3
    SetErrorLevel 2
    Abort
  ${Loop}

  ; 默认保留，静默卸载也保留：其中可能有唯一的一份影像和脱敏映射表
  ${If} ${FileExists} "$INSTDIR\config\*.*"
  ${OrIf} ${FileExists} "$INSTDIR\data\*.*"
  ${OrIf} ${FileExists} "$INSTDIR\logs\*.*"
    MessageBox MB_YESNO|MB_ICONQUESTION|MB_DEFBUTTON2 "是否同时删除节点配置、收到的影像、脱敏映射表和日志？删除后无法恢复。$\r$\n$\r$\n选择“否”会把它们保留在：$\r$\n$INSTDIR" /SD IDNO IDNO keep
    RMDir /r "$INSTDIR\config"
    RMDir /r "$INSTDIR\data"
    RMDir /r "$INSTDIR\logs"
    keep:
  ${EndIf}

  !insertmacro PayloadRemove
  Delete "$INSTDIR\uninstall.exe"
  SetOutPath "$TEMP"
  RMDir "$INSTDIR" ; 还有数据或用户自己的文件时保留目录

  ; 快捷方式和注册信息可能已属于安装在别处的另一份
  ReadRegStr $0 HKCU "${REG_UNINSTALL}" "InstallLocation"
  ${If} $0 == $INSTDIR
    Delete "${START_MENU}\dcmknife.lnk"
    Delete "${START_MENU}\dcmknife 命令行.lnk"
    RMDir "${START_MENU}"
    Delete "${DESKTOP_LINK}"
    DeleteRegKey HKCU "${REG_UNINSTALL}"
    RMDir /r "$LOCALAPPDATA\io.dcmknife.shell" ; WebView2 缓存
  ${EndIf}
SectionEnd
