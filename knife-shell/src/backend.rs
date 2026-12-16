//! 启动并管理后端：运行同目录的 dcmknife 启动脚本，从第一行 JSON 取得界面地址。
//!
//! 外壳始终持有子进程的 stdin。关闭 stdin（或外壳崩溃）后，后端按 `--exit-with-stdin` 正常退出：
//! 停止模拟服务、保存未完成的任务记录。因此这里不强制结束进程。

use std::io::{BufRead, BufReader, Read};
use std::path::{Path, PathBuf};
use std::process::{Child, ChildStdin, Command, Stdio};
use std::sync::{Arc, Mutex};
use std::time::Duration;

const LAUNCHER: &str = if cfg!(windows) { "dcmknife.cmd" } else { "dcmknife" };
const STDERR_KEPT: usize = 4096;

/// 从程序所在目录向上找启动脚本（macOS 的 .app 内层级更深）。
pub fn find_launcher(exe: &Path) -> Option<PathBuf> {
    exe.ancestors().skip(1).take(5).map(|dir| dir.join(LAUNCHER)).find(|p| p.is_file())
}

/// 解析 `ui --format json` 的第一行输出，返回界面地址或可直接显示的错误。
pub fn parse_ready(line: &str) -> Result<String, String> {
    let json: serde_json::Value =
        serde_json::from_str(line.trim()).map_err(|_| "本机服务没有返回界面地址。".to_string())?;
    if let Some(url) = json.pointer("/result/url").and_then(|v| v.as_str()) {
        return Ok(url.to_string());
    }
    let text = |key: &str| json.pointer(key).and_then(|v| v.as_str()).unwrap_or_default();
    let mut message = format!("{}\n{}", text("/error/message"), text("/error/hint"));
    if text("/error/code") == "INVALID_ARGUMENT" {
        message.push_str("\n请确认外壳与 dcmknife 主包是同一版本。");
    }
    Err(message.trim().to_string())
}

pub struct Backend {
    child: Mutex<Child>,
    stdin: Mutex<Option<ChildStdin>>,
    stderr: Arc<Mutex<Vec<u8>>>,
}

impl Backend {
    /// 返回后端和它的标准输出。`open_browser` 为真时由后端自行打开浏览器。
    pub fn start(launcher: &Path, open_browser: bool) -> Result<(Self, impl BufRead), String> {
        let mut command = Command::new(launcher);
        command.args(["ui", "--exit-with-stdin", "--format", "json"]);
        if !open_browser {
            command.arg("--no-open");
        }
        command.args(std::env::args_os().skip(1));
        command.stdin(Stdio::piped()).stdout(Stdio::piped()).stderr(Stdio::piped());
        #[cfg(windows)]
        {
            use std::os::windows::process::CommandExt;
            const CREATE_NO_WINDOW: u32 = 0x0800_0000;
            command.creation_flags(CREATE_NO_WINDOW);
        }
        let mut child =
            command.spawn().map_err(|e| format!("无法运行 {}：{e}", launcher.display()))?;
        let stdin = child.stdin.take();
        let stdout = BufReader::new(child.stdout.take().expect("stdout 已设为管道"));
        let mut errors = child.stderr.take().expect("stderr 已设为管道");
        let stderr = Arc::new(Mutex::new(Vec::new()));
        let tail = stderr.clone();
        std::thread::spawn(move || {
            let mut buffer = [0; 1024];
            while let Ok(n @ 1..) = errors.read(&mut buffer) {
                let mut kept = tail.lock().unwrap();
                kept.extend_from_slice(&buffer[..n]);
                let excess = kept.len().saturating_sub(STDERR_KEPT);
                kept.drain(..excess);
            }
        });
        Ok((Self { child: Mutex::new(child), stdin: Mutex::new(stdin), stderr }, stdout))
    }

    pub fn stderr_tail(&self) -> String {
        String::from_utf8_lossy(&self.stderr.lock().unwrap()).trim().to_string()
    }

    /// 请求后端退出并等它收尾。
    pub fn stop(&self) {
        self.stdin.lock().unwrap().take();
        let _ = self.child.lock().unwrap().wait();
    }
}

/// 仍在运行的任务和模拟服务；查询失败时返回 Err，由调用方保守处理。
pub fn running(url: &str) -> Result<Vec<String>, String> {
    let agent: ureq::Agent =
        ureq::Agent::config_builder().timeout_global(Some(Duration::from_secs(5))).build().into();
    let body = agent
        .get(format!("{url}/api/activity"))
        .call()
        .and_then(|mut response| response.body_mut().read_to_string())
        .map_err(|e| e.to_string())?;
    let json: serde_json::Value = serde_json::from_str(&body).map_err(|e| e.to_string())?;
    let names = json["running"].as_array().ok_or("响应缺少 running")?;
    Ok(names.iter().filter_map(|v| v.as_str()).map(str::to_string).collect())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn reads_url_or_explains_failure() {
        let ok = r#"{"schema":"dcmknife/v1","ok":true,"result":{"url":"http://127.0.0.1:5000"}}"#;
        assert_eq!(parse_ready(ok).unwrap(), "http://127.0.0.1:5000");

        let busy = r#"{"ok":false,"error":{"code":"PORT_IN_USE","message":"端口被占用","hint":"换一个端口"}}"#;
        assert_eq!(parse_ready(busy).unwrap_err(), "端口被占用\n换一个端口");

        let old = r#"{"ok":false,"error":{"code":"INVALID_ARGUMENT","message":"无法识别的参数"}}"#;
        assert!(parse_ready(old).unwrap_err().contains("同一版本"));
        assert!(parse_ready("").is_err());
    }

    #[test]
    fn finds_launcher_in_ancestors() {
        let root = std::env::temp_dir().join(format!("dcmknife-shell-{}", std::process::id()));
        let nested = root.join("dcmknife-ui.app/Contents/MacOS");
        std::fs::create_dir_all(&nested).unwrap();
        assert_eq!(find_launcher(&nested.join("dcmknife-ui")), None);
        std::fs::write(root.join(LAUNCHER), "").unwrap();
        assert_eq!(find_launcher(&nested.join("dcmknife-ui")), Some(root.join(LAUNCHER)));
        std::fs::remove_dir_all(root).unwrap();
    }
}
