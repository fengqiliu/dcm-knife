package io.dcmknife.server;

import io.dcmknife.core.anon.AnonOptions;
import io.dcmknife.core.anon.AnonService;
import io.dcmknife.core.charset.CharsetCandidates;
import io.dcmknife.core.charset.CharsetFixer;
import io.dcmknife.core.config.AppPaths;
import io.dcmknife.core.config.Node;
import io.dcmknife.core.config.NodeStore;
import io.dcmknife.core.config.ProductionGuard;
import io.dcmknife.core.config.SettingsStore;
import io.dcmknife.core.diag.DiagnosisStore;
import io.dcmknife.core.dicom.BatchRewriter;
import io.dcmknife.core.dicom.TagPath;
import io.dcmknife.core.edit.EditRequest;
import io.dcmknife.core.edit.EditService;
import io.dcmknife.core.event.KnifeEvent;
import io.dcmknife.core.gen.Generator;
import io.dcmknife.core.image.TranscodeService;
import io.dcmknife.core.mpps.MppsClient;
import io.dcmknife.core.net.ScuConnector;
import io.dcmknife.core.net.Timeouts;
import io.dcmknife.core.result.ErrorCode;
import io.dcmknife.core.result.KnifeException;
import io.dcmknife.core.scu.JobStore;
import io.dcmknife.core.scu.NodeSummary;
import io.dcmknife.core.scu.StoreRequest;
import io.dcmknife.core.scu.StoreService;
import io.dcmknife.core.stgcmt.CommitClient;
import io.javalin.config.JavalinConfig;
import io.javalin.http.Context;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 后台任务接口。参数在启动前同步校验，出错时不创建任务。 */
final class TaskApi {
  private static final String TASKS = "/api/tasks";
  static final int MAX_PARALLEL = 8;

  private final AppPaths paths;
  private final TaskRegistry tasks;
  private final NodeStore nodes;
  private final SettingsStore settings;
  private final DiagnosisStore reports;

  private final FileScope scope;

  TaskApi(AppPaths paths, TaskRegistry tasks, FileScope scope) {
    this.scope = scope;
    this.paths = paths;
    this.tasks = tasks;
    this.nodes = new NodeStore(paths);
    this.settings = new SettingsStore(paths);
    this.reports = new DiagnosisStore(paths);
  }

  record StoreBody(String node, List<String> inputs, Integer parallel, String confirmProduction, String resumeJobId) {}

  record CommitBody(String node, List<String> inputs, Integer reportTimeout, Integer listenPort,
      String confirmProduction) {}

  record MppsBody(String node, List<String> inputs, String status, String confirmProduction) {}

  record EditBody(List<String> inputs, Map<String, String> sets, List<String> deletes, String outputDir,
      boolean inPlace) {}

  record AnonBody(List<String> inputs, String outputDir, boolean keepUids, String patientNamePattern,
      String patientIdPattern, boolean keepPrivate) {}

  record CharsetFixBody(List<String> inputs, String from, String to, String outputDir, boolean inPlace) {}

  record TranscodeBody(List<String> inputs, String outputDir, String to) {}

  record GenBody(String template, String outputDir, int studies, int series, int instances,
      String patientId, String patientName) {}

  void register(JavalinConfig cfg) {
    cfg.routes.post(TASKS + "/gen", ctx -> {
      GenBody body = UiServer.body(ctx, GenBody.class);
      String template = required(body.template(), "模板");
      if (!template.startsWith("builtin:")) template = scope.path(template).toString();
      var req = new Generator.Request(template, scope.path(body.outputDir()), body.studies(), body.series(),
          body.instances(), body.patientId(), body.patientName());
      ctx.status(202).json(tasks.start("gen", "生成 " + req.total() + " 个测试实例", (events, stop) -> {
        var result = new Generator().run(req, events, stop);
        return result.failed() == 0 ? result : new TaskRegistry.FailedResult(result,
            ErrorCode.PARTIAL_FAILURE.toError(result.failed() + " 个文件生成失败"));
      }));
    });
    cfg.routes.get(TASKS, ctx -> ctx.json(tasks.list()));
    cfg.routes.get(TASKS + "/{id}", ctx -> ctx.json(tasks.get(ctx.pathParam("id"))));
    cfg.routes.post(TASKS + "/{id}/stop", ctx -> ctx.json(tasks.stop(ctx.pathParam("id"))));
    cfg.routes.post(TASKS + "/store", ctx -> ctx.status(202).json(store(UiServer.body(ctx, StoreBody.class))));
    cfg.routes.post(TASKS + "/commit", this::commit);
    cfg.routes.post(TASKS + "/mpps", this::mpps);
    cfg.routes.post(TASKS + "/edit", ctx -> ctx.status(202).json(edit(UiServer.body(ctx, EditBody.class))));
    cfg.routes.post(TASKS + "/anon", ctx -> ctx.status(202).json(anon(UiServer.body(ctx, AnonBody.class))));
    cfg.routes.post(TASKS + "/transcode",
        ctx -> ctx.status(202).json(transcode(UiServer.body(ctx, TranscodeBody.class))));
    cfg.routes.post(TASKS + "/charset-fix",
        ctx -> ctx.status(202).json(charsetFix(UiServer.body(ctx, CharsetFixBody.class))));
  }

  private void commit(Context ctx) {
    var body = UiServer.body(ctx, CommitBody.class);
    int timeout = body.reportTimeout() == null ? 60 : body.reportTimeout();
    if (timeout < 1 || timeout > 86_400) {
      throw new KnifeException(ErrorCode.INVALID_ARGUMENT, "回报超时须在 1 到 86400 秒之间");
    }
    var saved = settings.load();
    Integer listenPort = body.listenPort() != null ? body.listenPort() : saved.commitListenPort();
    if (listenPort != null && (listenPort < 0 || listenPort > 65_535)) {
      throw new KnifeException(ErrorCode.INVALID_ARGUMENT, "回连端口须在 0 到 65535 之间");
    }
    var inputs = existing(body.inputs());
    String name = required(body.node(), "目标节点");
    Node node = confirmedNode(ctx, name, body.confirmProduction(), "请求存储承诺需要确认生产节点");
    if (node == null) return;
    String localAet = saved.localAet();
    ctx.status(202).json(tasks.start("commit", "存储承诺 → " + name, (events, stop) -> {
      try (var connector = new ScuConnector(localAet, Timeouts.defaults(), false, reports)) {
        var response = CommitClient.request(connector, node, inputs, timeout, listenPort, stop, events);
        events.emit(KnifeEvent.of("association", Map.of("report", response.diagnosis())));
        var error = response.diagnosis().error();
        return error == null ? response.result() : new TaskRegistry.FailedResult(response.result(), error);
      }
    }));
  }

  private void mpps(Context ctx) {
    var body = UiServer.body(ctx, MppsBody.class);
    String status = MppsClient.parseStatus(body.status() == null ? MppsClient.COMPLETED : body.status());
    var inputs = existing(body.inputs());
    String name = required(body.node(), "目标节点");
    Node node = confirmedNode(ctx, name, body.confirmProduction(), "上报 MPPS 需要确认生产节点");
    if (node == null) return;
    String localAet = settings.load().localAet();
    ctx.status(202).json(tasks.start("mpps", "MPPS " + status + " → " + name, (events, stop) -> {
      try (var connector = new ScuConnector(localAet, Timeouts.defaults(), false, reports)) {
        var response = MppsClient.report(connector, node, inputs, status, stop);
        events.emit(KnifeEvent.of("association", Map.of("report", response.diagnosis())));
        var error = response.diagnosis().error();
        return error == null ? response.result() : new TaskRegistry.FailedResult(response.result(), error);
      }
    }));
  }

  /**
   * 已保存的目标节点。目标或同地址节点为生产节点且尚未确认时，返回 HTTP 409 和 {@code confirmationNode} 并返回 null；
   * 已确认时按命令行相同的规则核对节点名。
   */
  private Node confirmedNode(Context ctx, String name, String confirmProduction, String message) {
    var saved = nodes.list();
    var node = saved.stream().filter(n -> name.equals(n.name())).findFirst()
        .orElseThrow(() -> new KnifeException(ErrorCode.NODE_NOT_FOUND, name));
    var production = ProductionGuard.productionNode(node, saved);
    if (production.isPresent() && confirmProduction == null) {
      String expected = production.get().name();
      ctx.status(409).json(Map.of("code", ErrorCode.CONFIRMATION_REQUIRED.name(),
          "message", message, "hint", "请输入生产节点名 " + expected, "confirmationNode", expected));
      return null;
    }
    ProductionGuard.check(node, saved, confirmProduction);
    return node;
  }

  private TaskSnapshot store(StoreBody body) {
    boolean resume = body.resumeJobId() != null && !body.resumeJobId().isBlank();
    Node node = resume ? jobNode(body) : savedNode(required(body.node(), "目标节点"));
    ProductionGuard.check(node, body.confirmProduction());
    int parallel = body.parallel() == null ? 1 : body.parallel();
    if (parallel < 1 || parallel > MAX_PARALLEL) {
      throw new KnifeException(ErrorCode.INVALID_ARGUMENT, "并发数须在 1–" + MAX_PARALLEL + " 之间");
    }
    List<Path> inputs;
    String title;
    if (resume) {
      inputs = List.of();
      title = "继续发送任务 " + body.resumeJobId() + " → " + (node.name() != null ? node.name() : node.aet());
    } else {
      inputs = existing(body.inputs());
      title = "发送 " + inputs.size() + " 个路径 → " + node.name();
    }
    var request = new StoreRequest(node, inputs, parallel, body.resumeJobId(), body.confirmProduction());
    String localAet = settings.load().localAet();
    return tasks.start("store", title, resume ? body.resumeJobId() : null, (events, stop) -> new StoreService(paths,
        () -> new ScuConnector(localAet, Timeouts.defaults(), false, reports)).run(request, events, stop));
  }

  private Node savedNode(String name) {
    return nodes.find(name).orElseThrow(() -> new KnifeException(ErrorCode.NODE_NOT_FOUND, name));
  }

  /**
   * 继续发送只发往任务原来的节点：请求里另指节点时拒绝。节点若仍保存在配置中且已被标记为生产，也按生产节点确认。
   */
  private Node jobNode(StoreBody body) {
    NodeSummary target;
    try (var jobs = new JobStore(paths)) {
      var job = jobs.load(body.resumeJobId());
      job.inputs().forEach(input -> scope.tree(input.toString()));
      target = job.node();
    }
    if (body.node() != null && !body.node().isBlank() && !body.node().equals(target.name())) {
      throw new KnifeException(ErrorCode.INVALID_ARGUMENT, "任务 " + body.resumeJobId() + " 的目标是 "
          + (target.name() != null ? target.name() : target.aet() + "@" + target.host() + ":" + target.port())
          + "，继续发送不能改发到 " + body.node());
    }
    boolean production = target.production()
        || target.name() != null && nodes.find(target.name()).map(Node::production).orElse(false);
    return new Node(target.name(), target.aet(), target.host(), target.port(), production, null, target.tls());
  }

  private TaskSnapshot edit(EditBody body) {
    List<Path> inputs = existing(body.inputs());
    Map<TagPath, String> sets = new LinkedHashMap<>();
    if (body.sets() != null) {
      body.sets().forEach((k, v) -> sets.put(TagPath.parse(k), v));
    }
    List<TagPath> deletes = new ArrayList<>();
    if (body.deletes() != null) {
      body.deletes().forEach(d -> deletes.add(TagPath.parse(d)));
    }
    if (sets.isEmpty() && deletes.isEmpty()) {
      throw new KnifeException(ErrorCode.INVALID_ARGUMENT, "请至少设置或删除一个 tag");
    }
    Path outputDir = outputDir(body.outputDir(), body.inPlace());
    BatchRewriter.validate(new BatchRewriter.Target(inputs, outputDir, body.inPlace()));
    var request = new EditRequest(inputs, sets, deletes, outputDir, body.inPlace());
    return tasks.start("edit", "批量修改 " + inputs.size() + " 个路径",
        (events, stop) -> new EditService().run(request, events, stop));
  }

  private TaskSnapshot anon(AnonBody body) {
    List<Path> inputs = existing(body.inputs());
    Path outputDir = scope.tree(required(body.outputDir(), "输出目录"));
    var options = new AnonOptions(outputDir, body.keepUids(), blankToNull(body.patientNamePattern()),
        blankToNull(body.patientIdPattern()), body.keepPrivate(), null);
    BatchRewriter.validate(new BatchRewriter.Target(inputs, outputDir, false));
    return tasks.start("anon", "脱敏 " + inputs.size() + " 个路径",
        (events, stop) -> new AnonService(paths).run(inputs, options, events, stop));
  }

  private TaskSnapshot charsetFix(CharsetFixBody body) {
    List<Path> inputs = existing(body.inputs());
    String source = CharsetCandidates.normalize(required(body.from(), "源编码"));
    String target = CharsetCandidates.normalize(required(body.to(), "目标编码"));
    CharsetFixer.checkCodes(source, target);
    var rewriteTarget = new BatchRewriter.Target(inputs, outputDir(body.outputDir(), body.inPlace()),
        body.inPlace());
    BatchRewriter.validate(rewriteTarget);
    return tasks.start("charset-fix", "字符集修复 " + inputs.size() + " 个路径",
        (events, stop) -> BatchRewriter.run(rewriteTarget, ds -> CharsetFixer.fix(ds, source, target),
            (dir, rel, result) -> dir.resolve(rel), events, stop));
  }

  private TaskSnapshot transcode(TranscodeBody body) {
    List<Path> inputs = existing(body.inputs());
    Path outputDir = scope.tree(required(body.outputDir(), "输出目录"));
    String to = required(body.to(), "目标格式");
    var service = new TranscodeService();
    service.check(to, inputs, outputDir);
    return tasks.start("transcode", "JPEG XL 无损压缩 " + inputs.size() + " 个路径", (events, stop) -> {
      var result = service.run(to, inputs, outputDir, events, stop);
      return result.failed() == 0 ? result : new TaskRegistry.FailedResult(result,
          ErrorCode.PARTIAL_FAILURE.toError(result.failed() + " 个文件压缩失败"));
    });
  }

  private List<Path> existing(List<String> inputs) {
    if (inputs == null || inputs.isEmpty()) {
      throw new KnifeException(ErrorCode.INVALID_ARGUMENT, "请至少选择一个文件或目录");
    }
    List<Path> paths = new ArrayList<>(inputs.size());
    for (String input : inputs) {
      Path p = scope.tree(input);
      if (!Files.exists(p)) {
        throw new KnifeException(ErrorCode.FILE_NOT_FOUND, input);
      }
      paths.add(p);
    }
    return paths;
  }

  private Path outputDir(String outputDir, boolean inPlace) {
    if (inPlace) {
      return null;
    }
    return scope.tree(required(outputDir, "输出目录，或选择原地修改（会保留 .bak 备份）"));
  }

  private static String required(String value, String name) {
    if (value == null || value.isBlank()) {
      throw new KnifeException(ErrorCode.INVALID_ARGUMENT, "请指定" + name);
    }
    return value;
  }

  private static String blankToNull(String value) {
    return value == null || value.isBlank() ? null : value;
  }
}
