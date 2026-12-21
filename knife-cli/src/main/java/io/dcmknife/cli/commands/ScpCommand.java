package io.dcmknife.cli.commands;

import io.dcmknife.cli.CommandContext;
import io.dcmknife.cli.GlobalOptions;
import io.dcmknife.cli.KnifeCommand;
import io.dcmknife.cli.Runner;
import io.dcmknife.cli.output.Format;
import io.dcmknife.cli.text.ScpTextView;
import io.dcmknife.core.config.NodeRef;
import io.dcmknife.core.config.Settings;
import io.dcmknife.core.config.SettingsStore;
import io.dcmknife.core.diag.DiagnosisStore;
import io.dcmknife.core.event.EventSink;
import io.dcmknife.core.event.KnifeEvent;
import io.dcmknife.core.event.StopSignal;
import io.dcmknife.core.hl7.Hl7Receiver;
import io.dcmknife.core.hl7.Hl7ReceiverOptions;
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
import io.dcmknife.core.stgcmt.CommitFaults;
import io.dcmknife.core.stgcmt.CommitOptions;
import io.dcmknife.core.stgcmt.CommitService;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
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

@Command(name = "scp", description = "模拟服务端（Storage SCP 收图、MWL SCP 提供工作列表、QR SCP 提供查询和获取，HL7 接收消息）",
    mixinStandardHelpOptions = true, subcommands = {ScpCommand.Store.class, ScpCommand.Mwl.class,
        ScpCommand.Qr.class, ScpCommand.Hl7.class})
public final class ScpCommand implements Callable<Integer> {
  static final String NAME = "scp";
  /** 停止时等待承诺回报在 --commit-delay 之外的上限（取 core 的默认值）。 */
  static final long COMMIT_STOP_EXTRA_MS = CommitService.Timing.DEFAULT.stopExtra().toMillis();
  /** 启用存储承诺时在 stderr 输出的提示。 */
  static final String COMMIT_WARNING = "设备收到成功的存储承诺后可能删除本地影像，测试时请确认设备的自动删除设置。";

  @ParentCommand KnifeCommand parent;
  @Mixin GlobalOptions global;

  @Override
  public Integer call() {
    return Runner.execute(context(), NAME, ctx -> {
      throw new KnifeException(ErrorCode.INVALID_ARGUMENT, "请选择 scp store、scp mwl、scp qr 或 scp hl7");
    }, null);
  }

  CommandContext context() {
    return parent.context(global);
  }

  /** 各服务端共用的自动退出选项。 */
  public static class ExitOptions {
    @Option(names = "--max-files", paramLabel = "<N>", description = "收到 N 个文件（scp hl7 为消息）后退出")
    Integer maxFiles;

    @Option(names = "--max-associations", paramLabel = "<N>", description = "处理 N 个关联（scp hl7 为连接）后退出")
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

    @Option(names = "--no-commit", description = "不提供存储承诺（模拟不支持存储承诺的 PACS，表示上下文会被拒绝）")
    boolean noCommit;

    @Option(names = "--commit-reply", paramLabel = "<方式>", defaultValue = "auto",
        description = "存储承诺结果的回报方式：auto（原关联还在就用原关联，否则新开关联，默认）、same（只用原关联）、"
            + "new（总是新开关联）")
    String commitReply;

    @Option(names = "--commit-reply-to", paramLabel = "<节点名|AE@主机:端口>",
        description = "新开关联回报的目标（默认按对方 Calling AE 查节点表，再用 --commit-reply-port）")
    String commitReplyTo;

    @Option(names = "--commit-reply-port", paramLabel = "<端口>",
        description = "新开关联回报到请求方 IP 的这个端口（--commit-reply-to 和节点表都找不到时使用）")
    Integer commitReplyPort;

    @Option(names = "--commit-fail-uid", paramLabel = "<UID>", description = "故障模拟：这些实例一律回承诺失败，可重复")
    List<String> commitFailUids = new ArrayList<>();

    @Option(names = "--commit-fail-every", paramLabel = "<N>",
        description = "故障模拟：每个承诺请求中第 N、2N、3N… 个实例回失败")
    Integer commitFailEvery;

    @Option(names = "--commit-fail-reason", paramLabel = "<状态码>",
        description = "故障模拟的失败原因（默认 0x0110 Processing failure）")
    String commitFailReason;

    @Option(names = "--commit-delay", paramLabel = "<秒>",
        description = "承诺结果就绪前等待的秒数（默认 0，最多 300），配合 auto 可测设备先断开、再新开关联回报")
    Integer commitDelaySeconds;

    @Override
    public Integer call() {
      return Runner.execute(parent.context(), NAME, this::run, ScpTextView::summary);
    }

    CommitOptions commitOptions() {
      CommitOptions.ReplyMode mode = switch (commitReply == null ? "auto" : commitReply.strip()
          .toLowerCase(Locale.ROOT)) {
        case "auto" -> CommitOptions.ReplyMode.AUTO;
        case "same" -> CommitOptions.ReplyMode.SAME;
        case "new" -> CommitOptions.ReplyMode.NEW;
        default -> throw new KnifeException(ErrorCode.INVALID_ARGUMENT,
            "--commit-reply 只能是 auto、same 或 new，当前为 '" + commitReply + "'");
      };
      if (commitReplyTo != null) {
        try {
          NodeRef.parse(commitReplyTo);
        } catch (KnifeException e) {
          throw new KnifeException(ErrorCode.INVALID_ARGUMENT,
              "--commit-reply-to 应为节点名或 AE@主机:端口：" + e.getMessage());
        }
      }
      if (commitReplyPort != null && (commitReplyPort < 1 || commitReplyPort > 65535)) {
        throw new KnifeException(ErrorCode.INVALID_ARGUMENT, "--commit-reply-port 必须在 1 到 65535 之间");
      }
      if (commitFailEvery != null && commitFailEvery <= 0) {
        throw new KnifeException(ErrorCode.INVALID_ARGUMENT, "--commit-fail-every 必须大于 0");
      }
      if (commitDelaySeconds != null && commitDelaySeconds < 0) {
        throw new KnifeException(ErrorCode.INVALID_ARGUMENT, "--commit-delay 不能为负数");
      }
      if (commitDelaySeconds != null && commitDelaySeconds > CommitOptions.MAX_DELAY_SECONDS) {
        throw new KnifeException(ErrorCode.INVALID_ARGUMENT,
            "--commit-delay 最多 " + CommitOptions.MAX_DELAY_SECONDS + " 秒");
      }
      int reason = commitFailReason == null ? CommitFaults.DEFAULT_REASON
          : parseStatus("--commit-fail-reason", commitFailReason, "0x0110");
      return new CommitOptions(!noCommit, mode, commitReplyTo, commitReplyPort,
          new CommitFaults(new LinkedHashSet<>(commitFailUids), commitFailEvery, reason),
          Duration.ofSeconds(commitDelaySeconds == null ? 0 : commitDelaySeconds));
    }

    private CommandResult run(CommandContext ctx) {
      Settings settings = new SettingsStore(ctx.paths()).load();
      CommitOptions commit = commitOptions();
      if (commit.enabled() && commit.replyTo() != null) {
        // 节点名在启动时就核对，不等到回报时才发现不存在
        NodeRef ref = NodeRef.parse(commit.replyTo());
        if (!ref.isAdHoc() && new NodeStore(ctx.paths()).find(ref.name()).isEmpty()) {
          throw new KnifeException(ErrorCode.NODE_NOT_FOUND, ref.name())
              .withHint("--commit-reply-to 指定的节点不在节点表中：用 dcmknife node add 添加，或改用 AE@主机:端口");
        }
      }
      var opts = new StorageScpOptions(aet == null ? settings.localAet() : aet, bind,
          port == null ? settings.storeScpPort() : checkPort(port), dir == null ? ctx.paths().received() : dir,
          new HashSet<>(acceptCalling), new HashSet<>(acceptSopClasses), new HashSet<>(acceptTs),
          respondStatus == null ? null : parseStatus(respondStatus), commit);
      if (commit.enabled()) {
        ctx.err().println("提示：" + COMMIT_WARNING);
        ctx.err().flush();
      }
      ScpExitCondition cond = exit.condition();
      List<KnifeWarning> warnings = new CopyOnWriteArrayList<>();
      EventSink sink = ScpRunner.counting(cond,
          withFirewallCheck(baseSink(ctx), warnings, FirewallAdvisor::checkIfWindows));
      if (commit.enabled() && (exit.maxFiles != null || exit.maxAssociations != null)) {
        var w = new KnifeWarning("COMMIT_STOPS_AT_LIMIT", (exit.maxFiles != null ? "--max-files" : "--max-associations")
            + " 到数后立即停止监听；多数设备在收图之后另开关联发存储承诺请求（N-ACTION），届时已收不到",
            "测试存储承诺时改用 --idle-timeout 或 --duration 控制退出");
        warnings.add(w);
        sink.emit(KnifeEvent.of("warning", warningData(w)));
      }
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
        var scp = new StorageScp(opts, sink, new DiagnosisStore(ctx.paths()), index, new NodeStore(ctx.paths()));
        ScpSummary summary = runWithShutdownHook(List.of(scp), cond, sink, warnings, ctx.stop(),
            commit.enabled() ? commit.delay().toMillis() + COMMIT_STOP_EXTRA_MS : 0);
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

    @Option(names = "--no-mpps", description = "不接收 MPPS（模拟不支持 MPPS 的 RIS，表示上下文会被拒绝）")
    boolean noMpps;

    @Option(names = "--mpps-dir", paramLabel = "<目录>", description = "MPPS 的保存目录（默认 便携目录/data/mpps）")
    Path mppsDir;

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
          port == null ? settings.mwlScpPort() : checkPort(port), file, new HashSet<>(acceptCalling), !noMpps,
          mppsDir == null ? ctx.paths().data().resolve("mpps") : mppsDir);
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

  @Command(name = "hl7", description = "HL7 接收端：模拟 RIS 或 PACS 的 HL7 v2 接口，保存收到的消息并应答",
      mixinStandardHelpOptions = true)
  public static final class Hl7 implements Callable<Integer> {
    @ParentCommand ScpCommand parent;
    @Mixin ExitOptions exit;

    @Option(names = "--aet", paramLabel = "<名称>",
        description = "本机应用名，来信没写接收应用时用于应答（默认取设置中的 localAet）")
    String aet;

    @Option(names = "--port", paramLabel = "<端口>", description = "监听端口（默认 2575；0 表示由系统分配）")
    Integer port;

    @Option(names = "--bind", paramLabel = "<地址>", defaultValue = "0.0.0.0", description = "监听地址（默认 0.0.0.0）")
    String bind;

    @Option(names = "--dir", paramLabel = "<目录>",
        description = "消息的保存目录（默认 便携目录/data/hl7），内容含患者信息")
    Path dir;

    @Option(names = "--ack", paramLabel = "<方式>", defaultValue = "aa",
        description = "应答方式：aa 接受（默认）、ae 处理出错、ar 拒收、none 不应答；各种方式都会保存消息")
    String ack;

    @Option(names = "--ack-delay", paramLabel = "<秒>", description = "保存后等待这么多秒再应答（默认 0，最多 300）")
    Integer ackDelaySeconds;

    @Override
    public Integer call() {
      return Runner.execute(parent.context(), NAME, this::run, ScpTextView::hl7Summary);
    }

    private CommandResult run(CommandContext ctx) {
      var opts = new Hl7ReceiverOptions(aet == null ? new SettingsStore(ctx.paths()).load().localAet() : aet, bind,
          port == null ? Hl7ReceiverOptions.DEFAULT_PORT : checkPort(port),
          dir == null ? ctx.paths().data().resolve("hl7") : dir, Hl7ReceiverOptions.AckMode.parse(ack),
          Duration.ofSeconds(ackDelaySeconds == null ? 0 : ackDelaySeconds));
      ScpExitCondition cond = exit.condition();
      List<KnifeWarning> warnings = new CopyOnWriteArrayList<>();
      EventSink sink = ScpRunner.counting(cond,
          withFirewallCheck(baseSink(ctx), warnings, FirewallAdvisor::checkIfWindows));
      ScpSummary summary = runWithShutdownHook(List.of(new Hl7Receiver(opts, sink)), cond, sink, warnings, ctx.stop());
      return CommandResult.success(NAME, summary).withWarnings(summary.warnings());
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
    return runWithShutdownHook(scps, cond, sink, warnings, stop, 0);
  }

  /** {@code extraStopMs}：Ctrl+C 时在默认 10 秒之外再等的时间（如存储承诺的 --commit-delay）。 */
  static ScpSummary runWithShutdownHook(List<Startable> scps, ScpExitCondition cond, EventSink sink,
      List<KnifeWarning> warnings, StopSignal stop, long extraStopMs) {
    var runner = new ScpRunner();
    Thread hook = new Thread(() -> runner.stop(ScpExitCondition.INTERRUPTED, 10_000 + extraStopMs),
        "dcmknife-scp-stop");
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
    return parseStatus("--respond-status", text, "0xA700");
  }

  static int parseStatus(String option, String text, String example) {
    String s = text.strip().toLowerCase(Locale.ROOT);
    try {
      int v = s.startsWith("0x") ? Integer.parseInt(s.substring(2), 16) : Integer.parseInt(s);
      if (v < 0 || v > 0xFFFF) {
        throw new NumberFormatException();
      }
      return v;
    } catch (NumberFormatException e) {
      throw new KnifeException(ErrorCode.INVALID_ARGUMENT,
          option + " 应为 0x0000–0xFFFF 的状态码，如 " + example);
    }
  }
}
