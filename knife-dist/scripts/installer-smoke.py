"""Windows 安装程序的冒烟测试。需要 Python 3.11+、WebView2 和可用的桌面会话。

用法：python -B knife-dist/scripts/installer-smoke.py <dcmknife-setup win-x64.exe>

静默安装到临时目录，检查：命令行和窗口可用、升级保留数据并清掉旧 jar、运行中拒绝升级和卸载、
拒绝含其他文件的目录、卸载保留数据并清理快捷方式和注册信息。会短暂写入当前用户的开始菜单和
卸载注册表项；本机已安装 dcmknife 时拒绝运行。成功时输出 INSTALLER SMOKE OK。
"""

import hashlib
import os
import pathlib
import runpy
import subprocess
import sys
import tempfile
import winreg

sys.stdout.reconfigure(errors="backslashreplace")
shell_smoke = runpy.run_path(str(pathlib.Path(__file__).with_name("shell-smoke.py")))
wait = shell_smoke["wait"]
KEY = r"Software\Microsoft\Windows\CurrentVersion\Uninstall\dcmknife"


def registered():
    try:
        with winreg.OpenKey(winreg.HKEY_CURRENT_USER, KEY) as key:
            return {name: winreg.QueryValueEx(key, name)[0]
                    for name in ("DisplayVersion", "InstallLocation", "QuietUninstallString")}
    except FileNotFoundError:
        return None


def files(directory):
    return sorted(str(p.relative_to(directory)) for p in directory.rglob("*"))


def main():
    setup = pathlib.Path(sys.argv[1]).resolve()
    expected = setup.with_name(setup.name + ".sha256").read_text().split()[0]
    assert hashlib.sha256(setup.read_bytes()).hexdigest() == expected, "校验和不符"
    menu = pathlib.Path(os.environ["APPDATA"], r"Microsoft\Windows\Start Menu\Programs\dcmknife")
    assert registered() is None and not menu.exists(), "本机已安装 dcmknife，为免影响它，不运行此测试"
    version = setup.name.removeprefix("dcmknife-setup-").removesuffix("-win-x64.exe")

    def install(target):
        # NSIS 要求 /D= 在最后且不加引号，所以直接给出整条命令行
        return subprocess.run(f'"{setup}" /S /D={target}', timeout=300).returncode

    with tempfile.TemporaryDirectory(prefix="dk-setup-", ignore_cleanup_errors=True) as work:
        home = pathlib.Path(work).resolve() / "dcm knife"  # 路径含空格
        launcher, uninstaller = home / "dcmknife.cmd", home / "uninstall.exe"
        try:
            other = home.with_name("other")
            (other / "lib").mkdir(parents=True)
            (other / "lib" / "keep.txt").write_text("x")
            assert install(other) == 2, "应拒绝含其他文件的目录"
            assert files(other) == ["lib", r"lib\keep.txt"] and registered() is None

            assert install(home) == 0, "安装失败"
            info = registered()
            assert info["DisplayVersion"] == version and info["InstallLocation"] == str(home), info
            assert sorted(p.name for p in menu.iterdir()) == ["dcmknife 命令行.lnk", "dcmknife.lnk"]
            out = subprocess.run([launcher, "version"], check=True, capture_output=True).stdout.decode(errors="replace")
            assert version in out, out
            shell_smoke["check_window"](home)

            subprocess.run([launcher, "node", "add", "pacs", "PACS@127.0.0.1:104"], check=True, capture_output=True)
            received = home / "data/received/image.dcm"
            received.parent.mkdir(parents=True, exist_ok=True)
            received.write_bytes(b"dicom")
            stale = home / "lib/knife-core-0.0.1.jar"
            stale.write_bytes(b"old")

            ui = subprocess.Popen([launcher, "ui", "--no-open", "--exit-with-stdin", "--format", "json"],
                                  stdin=subprocess.PIPE, stdout=subprocess.PIPE)
            try:
                assert ui.stdout.readline()
                assert install(home) == 2, "运行中应拒绝升级"
                assert subprocess.run(f'"{uninstaller}" /S _?={home}', timeout=60).returncode == 2, "运行中应拒绝卸载"
                assert stale.exists() and launcher.exists()
            finally:
                ui.stdin.close()
                ui.wait(30)

            assert install(home) == 0, "升级失败"
            assert not stale.exists(), "旧版本的 jar 没有清掉"

            def check_data():
                assert received.read_bytes() == b"dicom"
                nodes = subprocess.run([launcher, "node", "list"], check=True, capture_output=True).stdout
                assert b"pacs" in nodes, nodes

            check_data()

            def uninstall():
                subprocess.run(registered()["QuietUninstallString"], check=True, timeout=60)
                # 卸载程序复制到临时目录后继续运行，原进程立即返回
                wait(60, lambda: registered() is None, "卸载完成")
                wait(10, lambda: not uninstaller.exists() and not menu.exists(), "清理完成")

            uninstall()
            left = {p.name for p in home.iterdir()}
            assert "data" in left and left <= {"config", "data", "logs"}, left
            assert install(home) == 0, "在保留的数据上重新安装失败"
            check_data()
        finally:
            if registered() and uninstaller.exists():
                subprocess.run(f'"{uninstaller}" /S _?={home}', timeout=60)
        assert registered() is None and not menu.exists()
    print("INSTALLER SMOKE OK")


if __name__ == "__main__":
    main()
