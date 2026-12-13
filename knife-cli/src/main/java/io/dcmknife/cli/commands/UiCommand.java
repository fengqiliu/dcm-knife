package io.dcmknife.cli.commands;

import io.dcmknife.cli.CommandContext;
import io.dcmknife.cli.GlobalOptions;
import io.dcmknife.cli.KnifeCommand;
import io.dcmknife.cli.logging.LoggingSetup;
import io.dcmknife.core.result.CommandResult;
import io.dcmknife.core.result.KnifeException;
import io.dcmknife.server.UiServer;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import picocli.CommandLine.Command;
import picocli.CommandLine.Mixin;
import picocli.CommandLine.Option;
import picocli.CommandLine.ParentCommand;

@Command(name = "ui", mixinStandardHelpOptions = true, description = "打开 DICOM 调试界面")
public final class UiCommand implements Callable<Integer> {
  private static final String NAME = "ui";

  @Mixin GlobalOptions global;
  @ParentCommand KnifeCommand parent;
  @Option(names = "--port", defaultValue = "0", description = "本地 HTTP 端口，0 表示自动分配")
  int port;
  @Option(names = "--no-open", description = "启动服务后仅输出地址")
  boolean noOpen;
  @Option(names = "--listen", defaultValue = "127.0.0.1", description = "监听 127.0.0.1 或 0.0.0.0（对外监听）")
  String listen;
  @Option(names = "--token", description = "对外监听的访问口令（HTTP 明文传输）")
  String token;
  @Option(names = "--root", description = "远程共享目录，默认 data/remote")
  java.nio.file.Path root;

  public record UiAddress(String url) {}

  @Override
  public Integer call() {
    var ctx = new CommandContext(global, parent.out(), parent.err(), parent.stop());
    try {
      var paths = ctx.paths();
      Runnable closeLogs = LoggingSetup.configure(paths.logs(), ctx.verbose());
      try (var server = UiServer.start(paths, port, listen, token, root)) {
        Thread stop = new Thread(server::close, "dcmknife-ui-stop");
        Runtime.getRuntime().addShutdownHook(stop);
        try {
          if ("0.0.0.0".equals(listen)) {
            ctx.err().println("对外监听中（HTTP 明文），远程访问请将 127.0.0.1 换为服务器地址，用完即关。");
          }
          var address = new UiAddress(server.url());
          var result = CommandResult.success(NAME, address);
          if (paths.fallbackWarning().isPresent()) {
            result = result.withWarnings(paths.fallbackWarning().stream().toList());
          }
          ctx.output().write(result, (r, out) -> out.println("节点管理界面 " + address.url()));
          if (!noOpen && !BrowserLauncher.open(address.url())) {
            ctx.err().println("请在浏览器地址栏打开上方地址");
          }
          new CountDownLatch(1).await();
        } finally {
          Runtime.getRuntime().removeShutdownHook(stop);
        }
      } finally {
        closeLogs.run();
      }
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      return 0;
    } catch (KnifeException e) {
      var failure = CommandResult.failure(NAME, e.toError(), null);
      ctx.output().write(failure, null);
      return failure.exitCode();
    }
    return 0;
  }
}
