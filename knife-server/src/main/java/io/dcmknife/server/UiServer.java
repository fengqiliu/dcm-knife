package io.dcmknife.server;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.module.SimpleModule;
import com.fasterxml.jackson.databind.ser.std.ToStringSerializer;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import io.dcmknife.core.config.AppPaths;
import io.dcmknife.core.config.Node;
import io.dcmknife.core.config.NodeStore;
import io.dcmknife.core.config.SettingsStore;
import io.dcmknife.core.diag.DiagnosisStore;
import io.dcmknife.core.net.ScuConnector;
import io.dcmknife.core.net.Timeouts;
import io.dcmknife.core.result.ErrorCode;
import io.dcmknife.core.result.KnifeException;
import io.dcmknife.core.scu.EchoService;
import io.javalin.Javalin;
import io.javalin.http.Context;
import io.javalin.json.JavalinJackson;
import java.io.IOException;
import java.net.BindException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Map;

/** 便携工具的 HTTP 入口。文件和网络操作由 core 执行。 */
public final class UiServer implements AutoCloseable {
  private static final String LOOPBACK = "127.0.0.1";
  private static final String NODES = "/api/nodes";
  private static final ObjectMapper JSON = new ObjectMapper()
      .registerModule(new JavaTimeModule())
      .registerModule(new SimpleModule().addSerializer(Path.class, new ToStringSerializer(Path.class)))
      .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
      .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS)
      .setSerializationInclusion(JsonInclude.Include.NON_NULL);

  private final Javalin app;
  private final TaskRegistry tasks = new TaskRegistry();
  private final ScpApi scps;
  private final UiAccess access;

  public static UiServer start(AppPaths paths, int port) {
    return start(paths, port, LOOPBACK, null, null);
  }

  public static UiServer start(AppPaths paths, int port, String listen, String token, Path root) {
    var access = new UiAccess(listen, token);
    var scope = new FileScope(paths, access.remote(), root);
    if (port < 0 || port > 65535) {
      throw new KnifeException(ErrorCode.INVALID_ARGUMENT, "界面端口须在 0–65535 范围内");
    }
    try {
      var server = new UiServer(paths, access, scope);
      server.app.start(listen, port);
      return server;
    } catch (RuntimeException e) {
      for (Throwable cause = e; cause != null; cause = cause.getCause()) {
        if (cause instanceof BindException) {
          throw new KnifeException(ErrorCode.PORT_IN_USE, "界面端口 " + port, e);
        }
      }
      throw new KnifeException(ErrorCode.IO_ERROR, "无法启动界面服务", e);
    }
  }

  private UiServer(AppPaths paths, UiAccess access, FileScope scope) {
    this.access = access;
    var nodes = new NodeStore(paths);
    var settings = new SettingsStore(paths);
    var reports = new DiagnosisStore(paths);
    scps = new ScpApi(paths, reports, scope);
    var files = new FileApi(scope);
    var taskApi = new TaskApi(paths, tasks, scope);
    app = Javalin.create(cfg -> {
      cfg.startup.showJavalinBanner = false;
      cfg.http.maxRequestSize = 1_048_576L;
      cfg.jsonMapper(new JavalinJackson(JSON, false));
      cfg.staticFiles.add("/web");
      cfg.routes.before("/api/*", this::checkApiRequest);
      access.register(cfg);
      new TransferApi(scope).register(cfg);
      cfg.routes.exception(KnifeException.class,
          (error, ctx) -> ctx.status(statusOf(error.code())).json(error.toError()));
      DiagnosisApi.register(cfg, reports);
      QueryApi.register(cfg, nodes, settings, reports, tasks, scope, paths.data().resolve("retrieved"));
      files.register(cfg);
      taskApi.register(cfg);
      new Hl7Api(nodes, tasks, scope).register(cfg);
      scps.register(cfg);
      cfg.routes.get("/api/activity", ctx -> {
        var running = new ArrayList<>(scps.running());
        running.addAll(tasks.running());
        ctx.json(Map.of("running", running));
      });
      cfg.routes.get(NODES, ctx -> ctx.json(nodes.list()));
      cfg.routes.post(NODES, ctx -> ctx.status(201).json(nodes.add(body(ctx, Node.class), false)));
      cfg.routes.put(NODES, ctx -> ctx.json(nodes.update(body(ctx, Node.class))));
      cfg.routes.delete(NODES, ctx -> ctx.json(nodes.remove(body(ctx, NodeName.class).name())));
      cfg.routes.post(NODES + "/echo", ctx -> {
        String name = body(ctx, NodeName.class).name();
        Node node = nodes.find(name).orElseThrow(() -> new KnifeException(ErrorCode.NODE_NOT_FOUND, name));
        try (var connector = new ScuConnector(settings.load().localAet(), Timeouts.defaults(), false, reports)) {
          ctx.json(new EchoService().echo(connector, node));
        }
      });
    });
  }

  private void checkApiRequest(Context ctx) {
    access.check(ctx, app.port());
  }

  static int statusOf(ErrorCode code) {
    return switch (code) {
      case NODE_NOT_FOUND, FILE_NOT_FOUND, TASK_NOT_FOUND, JOB_NOT_FOUND -> 404;
      case CONFIRMATION_REQUIRED, PRODUCTION_CONFIRMATION_MISMATCH, JOB_BUSY -> 409;
      case NODE_EXISTS, PORT_IN_USE -> 409;
      case INVALID_ARGUMENT -> 400;
      case NOT_DICOM, NO_PIXEL_DATA, PREVIEW_UNSUPPORTED, SKIPPED_DICOMDIR, CODEC_UNAVAILABLE, NOT_HL7 -> 422;
      default -> 500;
    };
  }

  static <T> T body(Context ctx, Class<T> type) {
    try {
      T value = JSON.readValue(ctx.bodyAsBytes(), type);
      if (value != null) {
        return value;
      }
    } catch (JsonProcessingException e) {
      if (e.getCause() instanceof KnifeException argument) {
        throw argument;
      }
    } catch (IOException e) {
      throw new KnifeException(ErrorCode.IO_ERROR, "无法读取请求数据", e);
    }
    throw new KnifeException(ErrorCode.INVALID_ARGUMENT, "请求须包含有效的 JSON 对象");
  }

  private record NodeName(String name) {}

  public String url() {
    return "http://" + LOOPBACK + ":" + app.port();
  }

  @Override
  public void close() {
    scps.close();
    tasks.close();
    app.stop();
  }
}
