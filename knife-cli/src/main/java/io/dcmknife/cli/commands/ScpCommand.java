package io.dcmknife.cli.commands;

import io.dcmknife.cli.CommandContext;
import io.dcmknife.cli.GlobalOptions;
import io.dcmknife.cli.KnifeCommand;
import io.dcmknife.cli.Runner;
import io.dcmknife.cli.output.Format;
import io.dcmknife.cli.text.ScpTextView;
import io.dcmknife.core.config.Settings;
import io.dcmknife.core.config.SettingsStore;
import io.dcmknife.core.diag.DiagnosisStore;
import io.dcmknife.core.event.EventSink;
import io.dcmknife.core.event.KnifeEvent;
import io.dcmknife.core.event.StopSignal;
import io.dcmknife.core.mwl.MwlScp;
import io.dcmknife.core.mwl.MwlScpOptions;
import io.dcmknife.core.mwl.WorklistSource;
import io.dcmknife.core.qr.IndexProgress;
import io.dcmknife.core.qr.MoveDestinations;
import io.dcmknife.core.qr.QrIndex;
import io.dcmknife.core.qr.QrScp;
import io.dcmknife.core.qr.QrScpOptions;
import io.dcmknife.core.config.NodeStore;
import io.dcmknife.core.result.CommandResult;
import io.dcmknife.core.result.ErrorCode;
import io.dcmknife.core.result.KnifeException;
import io.dcmknife.core.result.KnifeWarning;
import io.dcmknife.core.scp.FirewallAdvisor;
import io.dcmknife.core.scp.ScpExitCondition;
import io.dcmknife.core.scp.ScpRunner;
import io.dcmknife.core.scp.ScpSummary;
import io.dcmknife.core.scp.Startable;
import io.dcmknife.core.scp.StorageScp;
import io.dcmknife.core.scp.StorageScpOptions;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Function;
import picocli.CommandLine.Command;
import picocli.CommandLine.Mixin;
import picocli.CommandLine.Option;
import picocli.CommandLine.ParentCommand;

@Command(name = "scp", description = "模拟服务端（Storage SCP 收图、MWL SCP 提供工作列表、QR SCP 提供查询和获取）",
    mixinStandardHelpOptions = true, subcommands = {ScpCommand.Store.class, ScpCommand.Mwl.class,
        ScpCommand.Qr.class})
public final class ScpCommand implements Callable<Integer> {
  static final String NAME = "scp";

  @ParentCommand KnifeCommand parent;
  @Mixin GlobalOptions global;

  @Override
  public Integer call() {
    return Runner.execute(context(), NAME, ctx -> {
      throw new KnifeException(ErrorCode.INVALID_ARGUMENT, "请选择 scp store、scp mwl 或 scp qr");
    }, null);
  }

  CommandContext context() {
    return new CommandContext(global, parent.out(), parent.err(), parent.stop());
  }

  /** 各服务端共用的自动退出选项。 */
  public static class ExitOptions {
    @Option(names = "--max-files", paramLabel = "<N>", description = "收到 N 个文件后退出")
    Integer maxFiles;

    @Option(names = "--max-associations", paramLabel = "<N>", description = "处理 N 个关联后退出")
    Integer maxAssociations;

    @Option(names = "--idle-timeout", paramLabel = "<秒>", description = "空闲这么多秒后退出")
    Integer idleTimeoutSeconds;

    @Option(names = "--duration", paramLabel = "<秒>", description = "运行这么多秒后退出")
    Integer durationSeconds;

    ScpExitCondition condition() {
      positive("--max-files", maxFiles);
      positive("--max-associations", maxAssociations);
      positive("--idle-timeout", idleTimeoutSeconds);
      positive("--duration", durationSeconds);
      return new ScpExitCondition(maxFiles, maxAssociations,
          idleTimeoutSeconds == null ? null : Duration.ofSeconds(idleTimeoutSeconds),
          durationSeconds == null ? null : Duration.ofSeconds(durationSeconds));
    }

    private static void positive(String name, Integer v) {
      if (v != null && v <= 0) {
        throw new KnifeException(ErrorCode.INVALID_ARGUMENT, name + " 必须大于 0");
      }
    }
  }

  @Command(name = "store", description = "Storage SCP：模拟 PACS 收图", mixinStandardHelpOptions = true)
  public static final class Store implements Callable<Integer> {
    @ParentCommand ScpCommand parent;
    @Mixin ExitOptions exit;

    @Option(names = "--aet", paramLabel = "<AE>", description = "本机 AE Title（默认取设置中的 localAet）")
    String aet;

    @Option(names = "--port", paramLabel = "<端口>", description = "监听端口（默认 11112；0 表示由系统分配）")
    Integer port;

    @Option(names = "--bind", paramLabel = "<地址>", defaultValue = "0.0.0.0", description = "监听地址（默认 0.0.0.0）")
    String bind;

    @Option(names = "--dir", paramLabel = "<目录>", description = "收图目录（默认 便携目录/data/received）")
    Path dir;

    @Option(names = "--accept-calling", paramLabel = "<AE>", description = "只接受这些对方 AE，可重复")
    List<String> acceptCalling = new ArrayList<>();

    @Option(names = "--accept-sop-class", paramLabel = "<UID>", description = "只接受这些 SOP 类，可重复")
    List<String> acceptSopClasses = new ArrayList<>();

    @Option(names = "--accept-ts", paramLabel = "<UID>", description = "只接受这些传输语法，可重复")
    List<String> acceptTs = new ArrayList<>();

    @Option(names = "--respond-status", paramLabel = "<状态码>",
        description = "固定返回该状态码且不保存，用于模拟对方出错，如 0xA700")
    String respondStatus;

    @Option(names = "--no-index", description = "收到的文件不写入 QR 索引（默认写入 data/index.db，供 scp qr 查询）")
    boolean noIndex;

    @Override
    public Integer call() {
      return Runner.execute(parent.context(), NAME, this::run, ScpTextView::summary);
    }

    private CommandResult run(CommandContext ctx) {
      Settings settings = new SettingsStore(ctx.paths()).load();
      var opts = new StorageScpOptions(aet == null ? settings.localAet() : aet, bind,
          port == null ? settings.storeScpPort() : checkPort(port), dir == null ? ctx.paths().received() : dir,
          new HashSet<>(acceptCalling), new HashSet<>(acceptSopClasses), new HashSet<>(acceptTs),
          respondStatus == null ? null : parseStatus(respondStatus));
      ScpExitCondition cond = exit.condition();
      List<KnifeWarning> warnings = new CopyOnWriteArrayList<>();
      EventSink sink = ScpRunner.counting(cond,
          withFirewallCheck(baseSink(ctx), warnings, FirewallAdvisor::checkIfWindows));
      QrIndex index = null;
      if (!noIndex) {
        try {
          index = QrIndex.open(ctx.paths().indexDb());
        } catch (KnifeException e) {
          var w = new KnifeWarning("INDEX_UNAVAILABLE", "QR 索引不可用，本次收图不写入索引：" + e.getMessage(),
              "收图不受影响；之后可运行 dcmknife scp qr --reindex-only 重新索引");
          warnings.add(w);
          sink.emit(KnifeEvent.of("warning", warningData(w)));
        }
      }
      try {
        var scp = new StorageScp(opts, sink, new DiagnosisStore(ctx.paths()), index);
        ScpSummary summary = runWithShutdownHook(List.of(scp), cond, sink, warnings, ctx.stop());
        return CommandResult.success(NAME, summary).withWarnings(summary.warnings());
      } finally {
        if (index != null) {
          index.close();
        }
      }
    }
  }

  /** {@code scp mwl --init-sample} 的结果。 */
  public record SampleResult(String dataFile, boolean created) {}

  @Command(name = "mwl", description = "MWL SCP：由 JSON/CSV 数据文件提供工作列表，文件修改后自动重新加载",
      mixinStandardHelpOptions = true)
  public static final class Mwl implements Callable<Integer> {
    @ParentCommand ScpCommand parent;
    @Mixin ExitOptions exit;

    @Option(names = "--aet", paramLabel = "<AE>", description = "本机 AE Title（默认取设置中的 localAet）")
    String aet;

    @Option(names = "--port", paramLabel = "<端口>", description = "监听端口（默认 11113；0 表示由系统分配）")
    Integer port;

    @Option(names = "--bind", paramLabel = "<地址>", defaultValue = "0.0.0.0", description = "监听地址（默认 0.0.0.0）")
    String bind;

    @Option(names = "--data", paramLabel = "<文件>",
        description = "工作列表数据文件 .json 或 .csv（默认 便携目录/data/mwl/worklist.json）")
    Path data;

    @Option(names = "--init-sample", description = "在数据文件位置写入 3 条示例数据后退出（文件已存在时不覆盖）")
    boolean initSample;

    @Option(names = "--accept-calling", paramLabel = "<AE>", description = "只接受这些对方 AE，可重复")
    List<String> acceptCalling = new ArrayList<>();

    @Override
    public Integer call() {
      return Runner.execute(parent.context(), NAME, this::run, (r, out) -> {
        if (r.result() instanceof SampleResult s) {
          out.println((s.created() ? "已写入示例数据：" : "数据文件已存在，未覆盖：") + s.dataFile());
        } else {
          ScpTextView.summary(r, out);
        }
      });
    }

    private CommandResult run(CommandContext ctx) {
      Path file = data == null ? ctx.paths().mwl().resolve("worklist.json") : data;
      if (initSample) {
        boolean created = !java.nio.file.Files.exists(file);
        if (created) {
          WorklistSource.writeSample(file);
        }
        return CommandResult.success(NAME, new SampleResult(file.toString(), created));
      }
      if (!java.nio.file.Files.isRegularFile(file)) {
        throw new KnifeException(ErrorCode.FILE_NOT_FOUND, "工作列表数据文件 " + file)
            .withHint("运行 dcmknife scp mwl --init-sample 生成示例数据，或用 --data 指定 .json/.csv 文件");
      }
      Settings settings = new SettingsStore(ctx.paths()).load();
      var opts = new MwlScpOptions(aet == null ? settings.localAet() : aet, bind,
          port == null ? settings.mwlScpPort() : checkPort(port), file, new HashSet<>(acceptCalling));
      ScpExitCondition cond = exit.condition();
      List<KnifeWarning> warnings = new CopyOnWriteArrayList<>();
      EventSink sink = ScpRunner.counting(cond,
          withFirewallCheck(baseSink(ctx), warnings, FirewallAdvisor::checkIfWindows));
      var scp = new MwlScp(opts, sink, new DiagnosisStore(ctx.paths()));
      ScpSummary summary = runWithShutdownHook(List.of(scp), cond, sink, warnings, ctx.stop());
      return CommandResult.success(NAME, summary).withWarnings(summary.warnings());
    }
  }

  @Command(name = "qr", description = "QR SCP：对本地目录建立索引，响应 C-FIND、C-MOVE、C-GET",
      mixinStandardHelpOptions = true)
  public static final class Qr implements Callable<Integer> {
    @ParentCommand ScpCommand parent;
    @Mixin ExitOptions exit;

    @Option(names = "--aet", paramLabel = "<AE>", description = "本机 AE Title（默认取设置中的 localAet）")
    String aet;

    @Option(names = "--port", paramLabel = "<端口>", description = "监听端口（默认 11114；0 表示由系统分配）")
    Integer port;

    @Option(names = "--bind", paramLabel = "<地址>", defaultValue = "0.0.0.0", description = "监听地址（默认 0.0.0.0）")
    String bind;

    @Option(names = "--dir", paramLabel = "<目录>", description = "被索引的影像目录（默认 便携目录/data/received）")
    Path dir;

    @Option(names = "--accept-calling", paramLabel = "<AE>", description = "只接受这些对方 AE，可重复")
    List<String> acceptCalling = new ArrayList<>();

    @Option(names = "--reindex-only", description = "只同步索引（data/index.db），输出计数后退出，不监听")
    boolean reindexOnly;

    @Override
    public Integer call() {
      return Runner.execute(parent.context(), NAME, this::run, (r, out) -> {
        if (r.result() instanceof IndexProgress p) {
          out.println(ScpTextView.indexLine(p));
        } else {
          ScpTextView.summary(r, out);
        }
      });
    }

    private CommandResult run(CommandContext ctx) {
      Path target = dir == null ? ctx.paths().received() : dir;
      if (!java.nio.file.Files.isDirectory(target)) {
        throw new KnifeException(ErrorCode.FILE_NOT_FOUND, "影像目录 " + target)
            .withHint("用 --dir 指定已存在的目录；默认目录为 Storage SCP 的收图目录 data/received");
      }
      try (QrIndex index = QrIndex.open(ctx.paths().indexDb())) {
        if (reindexOnly) {
          EventSink events = ctx.format() == Format.TEXT ? EventSink.NOOP : ctx.events();
          // Ctrl+C：在下一个批次结束时停止，已提交的批次保留，照常输出 done=false 的结果
          var cancelled = new java.util.concurrent.atomic.AtomicBoolean();
          var finished = new java.util.concurrent.CountDownLatch(1);
          Thread hook = new Thread(() -> {
            cancelled.set(true);
            try {
              finished.await(10, java.util.concurrent.TimeUnit.SECONDS);
            } catch (InterruptedException e) {
              Thread.currentThread().interrupt();
            }
          }, "dcmknife-reindex-stop");
          Runtime.getRuntime().addShutdownHook(hook);
          try {
            IndexProgress p = index.sync(target,
                q -> events.emit(KnifeEvent.of("index_progress", QrScp.progress(q))),
                () -> cancelled.get() || ctx.stop().stopped());
            return CommandResult.success(NAME, p);
          } finally {
            finished.countDown();
            try {
              Runtime.getRuntime().removeShutdownHook(hook);
            } catch (IllegalStateException e) {
              // JVM 正在退出，钩子已在运行
            }
          }
        }
        Settings settings = new SettingsStore(ctx.paths()).load();
        var opts = new QrScpOptions(aet == null ? settings.localAet() : aet, bind,
            port == null ? settings.qrScpPort() : checkPort(port), target, new HashSet<>(acceptCalling));
        ScpExitCondition cond = exit.condition();
        List<KnifeWarning> warnings = new CopyOnWriteArrayList<>();
        EventSink sink = ScpRunner.counting(cond,
            withFirewallCheck(baseSink(ctx), warnings, FirewallAdvisor::checkIfWindows));
        var scp = new QrScp(opts, index, new MoveDestinations(new NodeStore(ctx.paths())), sink,
            new DiagnosisStore(ctx.paths()));
        ScpSummary summary = runWithShutdownHook(List.of(scp), cond, sink, warnings, ctx.stop());
        return CommandResult.success(NAME, summary).withWarnings(summary.warnings());
      }
    }
  }

  static EventSink baseSink(CommandContext ctx) {
    return ctx.format() == Format.TEXT ? ScpTextView.eventPrinter(ctx.output().out(), ctx.err())
        : ctx.events();
  }

  /** 服务端启动后检查防火墙；有警告时发出 {@code warning} 事件并记入汇总。 */
  static EventSink withFirewallCheck(EventSink downstream, List<KnifeWarning> warnings,
      Function<Integer, java.util.Optional<KnifeWarning>> checker) {
    return e -> {
      downstream.emit(e);
      if ("scp_started".equals(e.event()) && e.data().get("port") instanceof Integer p) {
        checker.apply(p).ifPresent(w -> {
          warnings.add(w);
          downstream.emit(KnifeEvent.of("warning", warningData(w)));
        });
      }
    };
  }

  static Map<String, Object> warningData(KnifeWarning w) {
    Map<String, Object> data = new LinkedHashMap<>();
    data.put("code", w.code());
    data.put("message", w.message());
    data.put("hint", w.hint());
    return data;
  }

  /**
   * 运行到退出条件满足；Ctrl+C 或进程内调用方触发 {@code stop} 时以 INTERRUPTED 结束并照常输出汇总。
   * {@code stop} 的回调只发出停止请求、不等待，不阻塞触发方。
   */
  static ScpSummary runWithShutdownHook(List<Startable> scps, ScpExitCondition cond, EventSink sink,
      List<KnifeWarning> warnings, StopSignal stop) {
    var runner = new ScpRunner();
    Thread hook = new Thread(() -> runner.stop(ScpExitCondition.INTERRUPTED, 10_000), "dcmknife-scp-stop");
    Runtime.getRuntime().addShutdownHook(hook);
    Runnable unbind = stop.onStop(() -> runner.stop(ScpExitCondition.INTERRUPTED, 0));
    try {
      return runner.runUntil(scps, cond, sink, warnings);
    } finally {
      unbind.run();
      try {
        Runtime.getRuntime().removeShutdownHook(hook);
      } catch (IllegalStateException e) {
        // JVM 正在退出，钩子已在运行
      }
    }
  }

  static int checkPort(int port) {
    if (port < 0 || port > 65535) {
      throw new KnifeException(ErrorCode.INVALID_ARGUMENT, "--port 必须在 0 到 65535 之间");
    }
    return port;
  }

  static int parseStatus(String text) {
    String s = text.strip().toLowerCase(Locale.ROOT);
    try {
      int v = s.startsWith("0x") ? Integer.parseInt(s.substring(2), 16) : Integer.parseInt(s);
      if (v < 0 || v > 0xFFFF) {
        throw new NumberFormatException();
      }
      return v;
    } catch (NumberFormatException e) {
      throw new KnifeException(ErrorCode.INVALID_ARGUMENT,
          "--respond-status 应为 0x0000–0xFFFF 的状态码，如 0xA700");
    }
  }
}
