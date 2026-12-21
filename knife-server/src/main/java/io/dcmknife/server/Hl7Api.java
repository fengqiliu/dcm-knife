package io.dcmknife.server;

import io.dcmknife.core.config.Node;
import io.dcmknife.core.config.NodeStore;
import io.dcmknife.core.config.ProductionGuard;
import io.dcmknife.core.hl7.Hl7Files;
import io.dcmknife.core.hl7.Hl7Inspector;
import io.dcmknife.core.hl7.Hl7Message;
import io.dcmknife.core.hl7.Hl7Sender;
import io.dcmknife.core.hl7.Hl7Target;
import io.dcmknife.core.net.Timeouts;
import io.dcmknife.core.result.ErrorCode;
import io.dcmknife.core.result.KnifeException;
import io.javalin.config.JavalinConfig;
import io.javalin.http.Context;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

/** HL7 消息的查看和发送。接收端与其他模拟服务一起由 {@link ScpApi} 管理。 */
final class Hl7Api {
  private final NodeStore nodes;
  private final TaskRegistry tasks;
  private final FileScope scope;

  Hl7Api(NodeStore nodes, TaskRegistry tasks, FileScope scope) {
    this.nodes = nodes;
    this.tasks = tasks;
    this.scope = scope;
  }

  private record InspectBody(String path) {}

  private record SendBody(String target, List<String> inputs, String confirmProduction) {}

  private record FileMessages(String path, List<Hl7Message> messages) {}

  void register(JavalinConfig cfg) {
    cfg.routes.post("/api/hl7/inspect", ctx -> {
      Path file = scope.path(UiServer.body(ctx, InspectBody.class).path());
      ctx.json(new FileMessages(file.toString(), Hl7Files.read(file).stream().map(Hl7Inspector::inspect).toList()));
    });
    cfg.routes.post("/api/tasks/hl7", this::send);
  }

  /** 目标、文件和生产确认在创建任务前检查。需要确认时返回 409 和 {@code confirmationNode}，与其他发送接口一致。 */
  private void send(Context ctx) {
    var body = UiServer.body(ctx, SendBody.class);
    if (body.inputs() == null || body.inputs().isEmpty()) {
      throw new KnifeException(ErrorCode.INVALID_ARGUMENT, "请至少选择一个文件");
    }
    List<Path> files = body.inputs().stream().map(scope::path).toList();
    Node target = Hl7Target.resolve(body.target() == null ? null : body.target().strip(), nodes);
    var saved = nodes.list();
    var production = ProductionGuard.productionHost(target, saved);
    if (production.isPresent() && body.confirmProduction() == null) {
      String expected = production.get().name();
      ctx.status(409).json(Map.of("code", ErrorCode.CONFIRMATION_REQUIRED.name(),
          "message", "目标主机是生产节点 " + expected + "，发送 HL7 消息需要确认", "hint", "请输入生产节点名 " + expected,
          "confirmationNode", expected));
      return;
    }
    ProductionGuard.checkHost(target, saved, body.confirmProduction());
    var messages = Hl7Sender.load(files);
    String address = target.host() + ":" + target.port();
    ctx.status(202).json(tasks.start("hl7", "HL7 " + messages.size() + " 条 → " + address, (events, stop) -> {
      var result = Hl7Sender.send(target, messages, Timeouts.defaults(), events, stop);
      return result.error().<Object>map(e -> new TaskRegistry.FailedResult(result, e)).orElse(result);
    }));
  }
}
