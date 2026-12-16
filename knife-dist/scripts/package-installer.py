"""用 NSIS 把主包和原生窗口附加包制成 Windows 安装程序 dcmknife-setup-<版本>-win-x64.exe，并生成 .sha256。

用法：python knife-dist/scripts/package-installer.py <主包 win-x64.zip> <dcmknife-shell win-x64.zip>
          [--makensis <makensis.exe>] [--out <目录>]

需要 NSIS 3。两个 ZIP 旁须有 .sha256，版本须一致。安装程序的内容就是这两个 ZIP，不重新编译。
"""

import argparse
import hashlib
import os
import pathlib
import re
import shutil
import subprocess
import sys
import tempfile
import zipfile

ROOT = pathlib.Path(__file__).resolve().parents[2]
STATE = {"config", "data", "logs"}  # 用户数据，由程序按需创建，不随安装程序分发


def find_makensis(given):
    """返回 NSIS 3 的 makensis。NSIS 2 不支持 Unicode，界面文字会乱码，所以跳过。"""
    candidates = [given] if given else [shutil.which("makensis")] + [
        pathlib.Path(os.environ[name], "NSIS", "makensis.exe")
        for name in ("ProgramFiles(x86)", "ProgramFiles") if name in os.environ]
    for exe in candidates:
        if exe and pathlib.Path(exe).is_file():
            found = subprocess.run([exe, "-VERSION"], capture_output=True, text=True).stdout.strip()
            if re.match(r"v?([3-9]|\d\d)\.", found):
                return exe
            print(f"跳过 {exe}：版本 {found}，需要 NSIS 3", file=sys.stderr)
    sys.exit("没有找到 NSIS 3。请安装（winget install NSIS.NSIS），或用 --makensis 指定。")


def unpack(archive, target):
    expected = archive.with_name(archive.name + ".sha256").read_text().split()[0]
    if hashlib.sha256(archive.read_bytes()).hexdigest() != expected:
        sys.exit(f"校验和不符：{archive.name}")
    with zipfile.ZipFile(archive) as source:
        source.extractall(target)


def payload_macros(payload):
    """由实际内容生成安装和删除指令，两者不会不一致。dcmknife.cmd 最先写入、最后删除，用来识别安装目录。"""
    entries = sorted(payload.iterdir(), key=lambda p: (p.name != "dcmknife.cmd", p.name))
    install = ['SetOutPath "$INSTDIR"']
    install += [f'File {"/r " if e.is_dir() else ""}"{e}"' for e in entries]
    remove = [f'{"RMDir /r" if e.is_dir() else "Delete"} "$INSTDIR\\{e.name}"' for e in reversed(entries)]
    return "".join(f"!macro {name}\n" + "".join(f"  {line}\n" for line in lines) + "!macroend\n"
                   for name, lines in (("PayloadInstall", install), ("PayloadRemove", remove)))


def main():
    sys.stdout.reconfigure(errors="backslashreplace")
    sys.stderr.reconfigure(errors="backslashreplace")
    parser = argparse.ArgumentParser()
    parser.add_argument("main_zip", type=pathlib.Path)
    parser.add_argument("shell_zip", type=pathlib.Path)
    parser.add_argument("--makensis")
    parser.add_argument("--out", type=pathlib.Path, default=ROOT / "knife-dist/target")
    args = parser.parse_args()
    version = re.fullmatch(r"dcmknife-(\d.*)-win-x64\.zip", args.main_zip.name)
    if not version or args.shell_zip.name != f"dcmknife-shell-{version[1]}-win-x64.zip":
        parser.error("需要同一版本的 dcmknife-<版本>-win-x64.zip 和 dcmknife-shell-<版本>-win-x64.zip")
    version = version[1]
    makensis = find_makensis(args.makensis)
    args.out.mkdir(parents=True, exist_ok=True)
    target = args.out.resolve() / f"dcmknife-setup-{version}-win-x64.exe"
    with tempfile.TemporaryDirectory(prefix="dk-setup-") as work:
        work = pathlib.Path(work).resolve()
        unpack(args.main_zip, work)
        payload = work / f"dcmknife-{version}-win-x64"
        unpack(args.shell_zip, payload)
        for name in STATE:
            shutil.rmtree(payload / name, ignore_errors=True)
        macros = work / "payload.nsh"
        macros.write_text(payload_macros(payload), encoding="utf-8-sig")
        numbers = (re.findall(r"\d+", version.split("-")[0]) + ["0"] * 4)[:4]
        defines = {
            "VERSION": version,
            "VERSION_NUMERIC": ".".join(numbers),
            "PAYLOAD": payload,
            "PAYLOAD_NSH": macros,
            "ICON": ROOT / "knife-shell/icons/icon.ico",
            "SIZE_KB": sum(f.stat().st_size for f in payload.rglob("*") if f.is_file()) // 1024,
            "OUTFILE": target,
        }
        subprocess.run([makensis, "/V2", "/WX", "/INPUTCHARSET", "UTF8", *(f"/D{k}={v}" for k, v in defines.items()),
                        ROOT / "knife-dist/installer/dcmknife.nsi"], check=True)
    digest = hashlib.sha256(target.read_bytes()).hexdigest()
    target.with_name(target.name + ".sha256").write_text(f"{digest} *{target.name}\n", encoding="ascii", newline="\n")
    print(target, target.stat().st_size, digest)


if __name__ == "__main__":
    main()
