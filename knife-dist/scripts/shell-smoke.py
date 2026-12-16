"""原生窗口附加包的 Windows 冒烟测试。需要 Python 3.11+、WebView2 和可用的桌面会话。

用法：python -B knife-dist/scripts/shell-smoke.py <主包 win-x64.zip> <dcmknife-shell win-x64.zip>

把两个包解压到同一目录，启动 dcmknife-ui.exe，等窗口标题变为 Vue 页面设置的标题，
再像用户一样关闭窗口，检查外壳以 0 退出且本机服务一并停止。成功时输出 SHELL SMOKE OK。
"""

import hashlib
import json
import pathlib
import socket
import subprocess
import sys
import tempfile
import time
import urllib.request
import zipfile

sys.stdout.reconfigure(errors="backslashreplace")
TITLE = "节点管理 · dcmknife"


def unpack(archive, target):
    expected = archive.with_name(archive.name + ".sha256").read_text().split()[0]
    assert hashlib.sha256(archive.read_bytes()).hexdigest() == expected, f"校验和不符：{archive.name}"
    with zipfile.ZipFile(archive) as source:
        source.extractall(target)


def free_port():
    with socket.socket() as probe:
        probe.bind(("127.0.0.1", 0))
        return probe.getsockname()[1]


def wait(seconds, action, what):
    deadline = time.monotonic() + seconds
    while time.monotonic() < deadline:
        result = action()
        if result:
            return result
        time.sleep(0.3)
    raise AssertionError(f"等待超时：{what}")


def powershell(command):
    prefix = "[Console]::OutputEncoding = [Text.Encoding]::UTF8; "
    return subprocess.run(["powershell", "-NoProfile", "-Command", prefix + command],
                          check=True, capture_output=True, encoding="utf-8").stdout.strip()


def check_window(home):
    """启动 home 中的外壳，等界面显示后关闭窗口，检查外壳正常退出、本机服务停止。"""
    opener = urllib.request.build_opener(urllib.request.ProxyHandler({}))
    port = free_port()
    api = f"http://127.0.0.1:{port}/api/activity"
    shell = subprocess.Popen([home / "dcmknife-ui.exe", "--port", str(port)], cwd=home.parent)
    try:
        def shown():
            assert shell.poll() is None, f"外壳提前退出：{shell.returncode}"
            return powershell(f"(Get-Process -Id {shell.pid}).MainWindowTitle") == TITLE

        wait(60, shown, "界面显示")
        assert json.load(opener.open(api, timeout=5)) == {"running": []}
        assert powershell(f"(Get-Process -Id {shell.pid}).CloseMainWindow()") == "True"
        assert shell.wait(30) == 0, f"外壳退出码 {shell.returncode}"
        try:
            opener.open(api, timeout=3)
        except OSError:
            pass
        else:
            raise AssertionError("关闭窗口后本机服务仍在运行")
    finally:
        # 外壳退出时 stdin 管道关闭，后端随之退出
        if shell.poll() is None:
            shell.kill()
            time.sleep(3)


def main():
    main_zip, shell_zip = (pathlib.Path(arg).resolve() for arg in sys.argv[1:3])
    with tempfile.TemporaryDirectory(prefix="dk-shell-", ignore_cleanup_errors=True) as work:
        unpack(main_zip, work)
        home = next(pathlib.Path(work).glob("dcmknife-*"))
        unpack(shell_zip, home)
        check_window(home)
    print("SHELL SMOKE OK")


if __name__ == "__main__":
    main()
