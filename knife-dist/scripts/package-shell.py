"""把编译好的原生窗口外壳打成附加包 dcmknife-shell-<版本>-win-x64.zip，并生成 .sha256。

先编译：cargo build --release --locked --manifest-path knife-shell/Cargo.toml
用法：  python knife-dist/scripts/package-shell.py [--exe <dcmknife-ui.exe>] [--out <目录>]

附加包解压到 dcmknife 主包目录，dcmknife-ui.exe 与 dcmknife.cmd 同级。版本取自根 pom.xml，与主包一致。
"""

import argparse
import hashlib
import json
import pathlib
import subprocess
import xml.etree.ElementTree as ET
import zipfile

ROOT = pathlib.Path(__file__).resolve().parents[2]
SHELL = ROOT / "knife-shell"


def version():
    return ET.parse(ROOT / "pom.xml").getroot().findtext("{http://maven.apache.org/POM/4.0.0}version")


def notices():
    """列出编译进外壳的 Rust 组件，并附上各组件自带的许可文本。"""
    metadata = json.loads(subprocess.run(
        ["cargo", "metadata", "--format-version", "1", "--locked", "--filter-platform", "x86_64-pc-windows-msvc",
         "--manifest-path", str(SHELL / "Cargo.toml")],
        check=True, capture_output=True, encoding="utf-8").stdout)
    used = {node["id"] for node in metadata["resolve"]["nodes"]}
    packages = sorted((p for p in metadata["packages"] if p["id"] in used and p["source"]),
                      key=lambda p: (p["name"], p["version"]))
    parts = ["dcmknife 原生窗口外壳使用的第三方组件\n"]
    parts += [f"{p['name']} {p['version']} | {p['license'] or '见许可文本'} | {p['repository'] or ''}" for p in packages]
    for p in packages:
        for file in sorted(pathlib.Path(p["manifest_path"]).parent.iterdir()):
            if file.is_file() and file.name.upper().startswith(("LICENSE", "LICENCE", "COPYING", "NOTICE")):
                parts.append(f"\n{'=' * 78}\n{p['name']} {p['version']} / {file.name}\n{'=' * 78}\n"
                             + file.read_text(encoding="utf-8", errors="replace"))
    return "\n".join(parts) + "\n"


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--exe", type=pathlib.Path, default=SHELL / "target/release/dcmknife-ui.exe")
    parser.add_argument("--out", type=pathlib.Path, default=ROOT / "knife-dist/target")
    args = parser.parse_args()
    files = [args.exe]
    # GNU 工具链编译的程序动态加载 WebView2Loader.dll；MSVC 正式构建静态链接，没有这个文件
    loader = args.exe.with_name("WebView2Loader.dll")
    if loader.is_file():
        files.append(loader)
    args.out.mkdir(parents=True, exist_ok=True)
    target = args.out / f"dcmknife-shell-{version()}-win-x64.zip"
    with zipfile.ZipFile(target, "w", zipfile.ZIP_DEFLATED) as archive:
        for file in files:
            archive.write(file, file.name)
        archive.writestr("THIRD-PARTY-NOTICES-shell.txt", notices())
    digest = hashlib.sha256(target.read_bytes()).hexdigest()
    target.with_name(target.name + ".sha256").write_text(f"{digest} *{target.name}\n", encoding="ascii", newline="\n")
    print(target, target.stat().st_size, digest)


if __name__ == "__main__":
    main()
