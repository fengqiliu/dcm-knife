# 第三方许可声明 (Third-Party Notices)

dcmknife 的发布包包含下列第三方软件。各组件版本以发布包 `lib/` 目录中的 jar 文件名为准。

| 组件 | 用途 | 许可 | 项目地址 |
|---|---|---|---|
| dcm4che (dcm4che-core、dcm4che-net、dcm4che-dict、dcm4che-dcmr、dcm4che-deident、dcm4che-image、dcm4che-imageio、dcm4che-imageio-opencv) | DICOM 读写、网络协议、脱敏、缩略图解码 | Mozilla Public License 1.1 (MPL 1.1)，按 MPL 1.1 授权使用 | https://github.com/dcm4che/dcm4che |
| Weasis Core Image 5.1.0 | OpenCV Java 接口 | EPL 2.0 / Apache License 2.0 | https://github.com/nroduit/weasis-core-img |
| OpenCV 5.1.0-dcm（Weasis 构建） | 压缩影像首帧解码 | Apache License 2.0 | https://github.com/nroduit/opencv |
| picocli | 命令行解析 | Apache License 2.0 | https://github.com/remkop/picocli |
| Jackson (jackson-core、jackson-databind、jackson-annotations、jackson-dataformat-csv、jackson-datatype-jsr310) | JSON、CSV 读写 | Apache License 2.0 | https://github.com/FasterXML/jackson |
| logback (logback-classic、logback-core) | 日志 | EPL 1.0 与 LGPL 2.1 双许可（任选其一） | https://logback.qos.ch |
| SQLite JDBC (xerial sqlite-jdbc，含 `lib/native/` 中的原生库) | QR 模拟服务的本地索引 `data/index.db` | Apache License 2.0；其中的 SQLite 引擎为公有领域（Public Domain） | https://github.com/xerial/sqlite-jdbc |
| SLF4J (slf4j-api) | 日志接口 | MIT License | https://www.slf4j.org |
| Javalin | 本机 HTTP 服务 | Apache License 2.0 | https://javalin.io |
| Eclipse Jetty | HTTP 容器 | Eclipse Public License 2.0 / Apache License 2.0 | https://jetty.org |
| Kotlin 标准库 | Javalin 运行依赖 | Apache License 2.0 | https://kotlinlang.org |
| Vue 3（打包在 knife-server 的界面资源中） | 节点管理界面 | MIT License | https://vuejs.org |
| Eclipse Temurin 21 运行时（`runtime/` 目录，由 jlink 裁剪） | Java 运行时 | GNU General Public License v2 with the Classpath Exception | https://adoptium.net/temurin |

## 说明

- **dcm4che**：以 MPL 1.1 授权使用。dcm4che 的源代码可从上面的项目地址获得；dcmknife 以未修改的 jar 形式分发 dcm4che。
- **Temurin 运行时**：运行时由 Eclipse Temurin 21 的 jmods 经 jlink 裁剪而成，只包含本工具用到的模块。其许可为 GPLv2 with Classpath Exception，该例外允许运行在其上的程序（包括 dcmknife）不受 GPL 传染。运行时的许可文本随 Temurin 一并提供在 `runtime/legal/` 目录中。
- 各组件的完整许可文本请见其项目地址。
- Vue 的许可文本随界面资源保存在 `knife-server` JAR 的 `META-INF/licenses/vue/LICENSE` 中。
