package io.dcmknife.cli;

import io.dcmknife.cli.logging.LoggingSetup;
import io.dcmknife.cli.text.TextView;
import io.dcmknife.core.config.AppPaths;
import io.dcmknife.core.result.CommandResult;
import io.dcmknife.core.result.ErrorCode;
import io.dcmknife.core.result.KnifeException;
import java.util.ArrayList;
import java.util.function.Function;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** 统一执行命令：捕获异常、按格式输出、返回退出码。 */
public final class Runner {
  private static final Logger LOG = LoggerFactory.getLogger(Runner.class);

  private Runner() {}

  public static int execute(
      CommandContext ctx,
      String command,
      Function<CommandContext, CommandResult> body,
      TextView view) {
    AppPaths paths = null;
    Runnable closeLogs = () -> {};
    CommandResult result;
    try {
      paths = ctx.paths();
      if (!ctx.inProcess()) {
        // 进程内调用（MCP）沿用调用方进程的日志配置：重新配置会替换它和后台服务正在使用的日志文件
        closeLogs = LoggingSetup.configure(paths.logs(), ctx.verbose());
      }
      LOG.debug("执行命令：{}", command);
      result = body.apply(ctx);
    } catch (KnifeException e) {
      LOG.debug("命令 {} 失败", command, e);
      result = CommandResult.failure(command, e.toError(), null);
    } catch (RuntimeException e) {
      LOG.error("命令 {} 发生内部错误", command, e);
      String detail = e.getMessage() == null ? e.getClass().getName() : e.getMessage();
      result = CommandResult.failure(command, ErrorCode.INTERNAL_ERROR.toError(detail), null);
    } finally {
      closeLogs.run();
    }
    if (!ctx.warnings().isEmpty()) {
      var warnings = new ArrayList<>(result.warnings());
      warnings.addAll(ctx.warnings());
      result = result.withWarnings(warnings);
    }
    if (paths != null && paths.fallbackWarning().isPresent()) {
      var warnings = new ArrayList<>(result.warnings());
      warnings.addFirst(paths.fallbackWarning().orElseThrow());
      result = result.withWarnings(warnings);
    }
    ctx.output().write(result, view);
    return result.exitCode();
  }
}
