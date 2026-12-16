//! dcmknife 界面的原生窗口外壳。页面和功能都在 `dcmknife ui` 提供的本机 HTTP 服务里，
//! 外壳只负责启停服务、承载窗口、传递拖入文件的路径和保存下载。

#![cfg_attr(windows, windows_subsystem = "windows")]

mod backend;

use backend::Backend;
use std::io::BufRead;
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::Mutex;
use tauri::webview::DownloadEvent;
use tauri::{AppHandle, DragDropEvent, Manager, Url, WebviewUrl, WebviewWindow, WebviewWindowBuilder, WindowEvent};

const TITLE: &str = "dcmknife";
const WINDOW: &str = "main";

struct Shell {
    backend: Backend,
    url: Mutex<Option<String>>,
    closing: AtomicBool,
}

fn main() {
    let exe = std::env::current_exe().unwrap_or_default();
    let Some(launcher) = backend::find_launcher(&exe) else {
        show_error("没有找到 dcmknife 启动脚本。\n请把外壳解压到 dcmknife 主包目录，与 dcmknife.cmd 放在一起。");
        std::process::exit(2);
    };
    if tauri::webview_version().is_err() {
        use_browser(&launcher);
        return;
    }
    let (backend, stdout) = match Backend::start(&launcher, false) {
        Ok(started) => started,
        Err(message) => {
            show_error(&message);
            std::process::exit(2);
        }
    };
    tauri::Builder::default()
        .manage(Shell { backend, url: Mutex::new(None), closing: AtomicBool::new(false) })
        .setup(move |app| {
            create_window(app.handle())?;
            let handle = app.handle().clone();
            std::thread::spawn(move || follow(&handle, stdout));
            Ok(())
        })
        .on_window_event(|window, event| match event {
            WindowEvent::CloseRequested { api, .. } => {
                api.prevent_close();
                let app = window.app_handle().clone();
                // 查询和确认框都会阻塞，不能占用界面线程
                std::thread::spawn(move || request_close(&app));
            }
            WindowEvent::DragDrop(event) => forward_drop(window.app_handle(), event),
            _ => {}
        })
        .run(tauri::generate_context!())
        .expect("无法创建窗口");
}

/// 没有 WebView2 时仍然可用：让后端打开浏览器，用一个对话框代表运行状态。
fn use_browser(launcher: &Path) {
    let (backend, mut stdout) = match Backend::start(launcher, true) {
        Ok(started) => started,
        Err(message) => return show_error(&message),
    };
    let mut line = String::new();
    let _ = stdout.read_line(&mut line);
    // 持续读走输出，避免管道写满
    std::thread::spawn(move || std::io::copy(&mut stdout, &mut std::io::sink()));
    match backend::parse_ready(&line) {
        Ok(url) => {
            rfd::MessageDialog::new()
                .set_title(TITLE)
                .set_description(format!(
                    "本机没有 WebView2 组件，已改用浏览器打开界面：\n{url}\n\n点击“确定”会停止本机服务，包括正在运行的任务和模拟服务。"
                ))
                .show();
        }
        Err(message) => show_error(&with_details(message, &backend.stderr_tail())),
    }
    backend.stop();
}

fn create_window(app: &AppHandle) -> tauri::Result<WebviewWindow> {
    WebviewWindowBuilder::new(app, WINDOW, WebviewUrl::App("index.html".into()))
        .title(TITLE)
        .inner_size(1320.0, 880.0)
        .min_inner_size(900.0, 600.0)
        .center()
        // 页面可能显示患者信息，不在本机留下浏览数据
        .incognito(true)
        .on_navigation(allowed)
        .on_document_title_changed(|window, title| {
            let _ = window.set_title(&title);
        })
        .on_download(|webview, event| {
            match event {
                DownloadEvent::Requested { destination, .. } => {
                    let name = destination.file_name().map(PathBuf::from).unwrap_or_else(|| "dcmknife".into());
                    match webview.path().download_dir() {
                        Ok(dir) => *destination = unused(&dir, &name),
                        Err(_) => return false,
                    }
                }
                DownloadEvent::Finished { path, success, .. } => {
                    std::thread::spawn(move || match path {
                        Some(path) if success => show_info(&format!("已保存到\n{}", path.display())),
                        _ => show_error("下载没有完成，请检查“下载”文件夹的可用空间和写入权限。"),
                    });
                }
                _ => {}
            }
            true
        })
        .build()
}

/// 窗口只显示启动页和本机服务。
fn allowed(url: &Url) -> bool {
    matches!(url.scheme(), "tauri" | "about" | "blob")
        || matches!(url.host_str(), Some("127.0.0.1" | "tauri.localhost"))
}

/// 同名文件不覆盖，依次尝试 `name (1).ext`。
fn unused(dir: &Path, name: &Path) -> PathBuf {
    let stem = name.file_stem().unwrap_or_default().to_string_lossy();
    let extension = name.extension().map(|e| format!(".{}", e.to_string_lossy())).unwrap_or_default();
    std::iter::once(dir.join(name))
        .chain((1..).map(|i| dir.join(format!("{stem} ({i}){extension}"))))
        .find(|path| !path.exists())
        .expect("序号没有上限")
}

/// 等后端就绪后打开界面，然后一直读到它退出。
fn follow(app: &AppHandle, mut stdout: impl BufRead) {
    let shell = app.state::<Shell>();
    let mut line = String::new();
    let _ = stdout.read_line(&mut line);
    let failure = match backend::parse_ready(&line) {
        Ok(url) => {
            *shell.url.lock().unwrap() = Some(url.clone());
            if let (Some(window), Ok(target)) = (app.get_webview_window(WINDOW), url.parse()) {
                let _ = window.navigate(target);
            }
            let _ = stdout.read_to_end(&mut Vec::new());
            "本机服务意外退出。".to_string()
        }
        Err(message) => {
            let _ = stdout.read_to_end(&mut Vec::new());
            message
        }
    };
    if !shell.closing.swap(true, Ordering::SeqCst) {
        shell.backend.stop();
        show_error(&with_details(failure, &shell.backend.stderr_tail()));
        app.exit(1);
    }
}

fn request_close(app: &AppHandle) {
    let shell = app.state::<Shell>();
    if shell.closing.swap(true, Ordering::SeqCst) {
        return;
    }
    let window = app.get_webview_window(WINDOW);
    let url = shell.url.lock().unwrap().clone();
    if let Some(question) = url.and_then(|url| close_question(backend::running(&url))) {
        let mut dialog = rfd::MessageDialog::new()
            .set_title(TITLE)
            .set_description(question)
            .set_level(rfd::MessageLevel::Warning)
            .set_buttons(rfd::MessageButtons::OkCancel);
        if let Some(window) = &window {
            dialog = dialog.set_parent(window);
        }
        if dialog.show() != rfd::MessageDialogResult::Ok {
            shell.closing.store(false, Ordering::SeqCst);
            return;
        }
    }
    if let Some(window) = window {
        let _ = window.hide();
    }
    shell.backend.stop();
    app.exit(0);
}

/// 没有需要提醒的内容时返回 None，直接关闭。
fn close_question(running: Result<Vec<String>, String>) -> Option<String> {
    match running {
        Ok(names) if names.is_empty() => None,
        Ok(names) => Some(format!(
            "以下内容仍在运行，关闭窗口会全部停止：\n\n{}\n\n确定关闭吗？",
            names.iter().map(|name| format!("· {name}")).collect::<Vec<_>>().join("\n")
        )),
        Err(_) => Some("无法确认是否还有任务或模拟服务在运行，关闭窗口会全部停止。\n\n确定关闭吗？".into()),
    }
}

/// 以普通 DOM 事件把拖入路径交给页面，页面不依赖外壳的接口。
fn forward_drop(app: &AppHandle, event: &DragDropEvent) {
    let (name, detail) = match event {
        DragDropEvent::Enter { .. } => ("dcmknife-drag", serde_json::json!({ "active": true })),
        DragDropEvent::Leave => ("dcmknife-drag", serde_json::json!({ "active": false })),
        DragDropEvent::Drop { paths, .. } => ("dcmknife-drop", drop_detail(paths)),
        _ => return,
    };
    if let Some(window) = app.get_webview_window(WINDOW) {
        let _ = window.eval(format!("window.dispatchEvent(new CustomEvent('{name}', {{ detail: {detail} }}))"));
    }
}

fn drop_detail(paths: &[PathBuf]) -> serde_json::Value {
    let items: Vec<_> = paths
        .iter()
        .map(|path| {
            serde_json::json!({
                "path": path.to_string_lossy(),
                "parent": path.parent().unwrap_or(path).to_string_lossy(),
                "directory": path.is_dir(),
            })
        })
        .collect();
    serde_json::json!({ "items": items })
}

fn with_details(message: String, details: &str) -> String {
    if details.is_empty() { message } else { format!("{message}\n\n{details}") }
}

fn show_error(message: &str) {
    show(message, rfd::MessageLevel::Error);
}

fn show_info(message: &str) {
    show(message, rfd::MessageLevel::Info);
}

fn show(message: &str, level: rfd::MessageLevel) {
    rfd::MessageDialog::new().set_title(TITLE).set_description(message).set_level(level).show();
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn asks_only_when_something_may_be_lost() {
        assert_eq!(close_question(Ok(vec![])), None);
        assert!(close_question(Ok(vec!["Storage 模拟服务".into()])).unwrap().contains("· Storage 模拟服务"));
        assert!(close_question(Err("timeout".into())).is_some());
    }

    #[test]
    fn navigation_stays_on_this_machine() {
        for (url, expected) in [
            ("http://127.0.0.1:5000/#/send", true),
            ("http://tauri.localhost/index.html", true),
            ("https://example.com/", false),
            ("file:///C:/Windows/win.ini", false),
        ] {
            assert_eq!(allowed(&url.parse().unwrap()), expected, "{url}");
        }
    }

    #[test]
    fn downloads_never_overwrite() {
        let dir = std::env::temp_dir().join(format!("dcmknife-download-{}", std::process::id()));
        std::fs::create_dir_all(&dir).unwrap();
        let name = Path::new("影像.dcm");
        assert_eq!(unused(&dir, name), dir.join("影像.dcm"));
        std::fs::write(dir.join("影像.dcm"), "").unwrap();
        assert_eq!(unused(&dir, name), dir.join("影像 (1).dcm"));
        std::fs::remove_dir_all(dir).unwrap();
    }

    #[test]
    fn drop_detail_keeps_real_paths() {
        let dir = std::env::temp_dir();
        let detail = drop_detail(&[dir.clone(), dir.join("不存在 'x'.dcm")]);
        assert_eq!(detail["items"][0]["directory"], true);
        assert_eq!(detail["items"][1]["directory"], false);
        assert_eq!(detail["items"][1]["path"], dir.join("不存在 'x'.dcm").to_string_lossy().as_ref());
    }
}
