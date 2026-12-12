package io.dcmknife.server;

import io.dcmknife.core.result.ErrorCode;
import io.dcmknife.core.result.KnifeException;
import io.javalin.config.JavalinConfig;
import io.javalin.http.Context;
import io.javalin.http.ForbiddenResponse;
import io.javalin.http.UnauthorizedResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/** 口令仅用于登录。每个浏览器会话使用独立的随机凭据，不放入 URL。 */
final class UiAccess {
  private static final String MODE = "/api/session";
  private static final String LOGIN = MODE + "/login";
  private static final long TTL = Duration.ofMinutes(30).toNanos();
  private final Map<String, Long> sessions = new LinkedHashMap<>();
  private final byte[] secret;
  private final boolean remote;

  UiAccess(String listen, String token) {
    remote = "0.0.0.0".equals(listen);
    if (!remote && !"127.0.0.1".equals(listen)) {
      throw new KnifeException(ErrorCode.INVALID_ARGUMENT, "--listen 仅支持 127.0.0.1 或 0.0.0.0");
    }
    if (remote && (token == null || token.isBlank())) {
      throw new KnifeException(ErrorCode.INVALID_ARGUMENT, "对外监听必须设置非空口令 --token");
    }
    if (!remote && token != null) {
      throw new KnifeException(ErrorCode.INVALID_ARGUMENT, "--token 仅用于 --listen 0.0.0.0");
    }
    secret = remote ? token.getBytes(StandardCharsets.UTF_8) : null;
  }

  boolean remote() {
    return remote;
  }

  void register(JavalinConfig cfg) {
    cfg.routes.get(MODE, ctx -> ctx.json(Map.of("remote", remote, "authenticated", !remote || valid(ctx))));
    if (remote) {
      cfg.routes.post(LOGIN, this::login);
      cfg.routes.post(MODE + "/logout", ctx -> {
        synchronized (sessions) {
          sessions.remove(ctx.header("Authorization"));
        }
        ctx.json(Map.of("authenticated", false));
      });
    }
  }

  void check(Context ctx, int port) {
    ctx.header("Cache-Control", "no-store");
    String host = ctx.header("Host");
    String origin = ctx.header("Origin");
    boolean allowed = remote ? host != null && host.matches("[a-zA-Z0-9.-]+" + (port == 80 ? "(:80)?" : ":" + port))
        : ("127.0.0.1:" + port).equals(host);
    if (!allowed || origin != null && !origin.equals("http://" + host)) {
      throw new ForbiddenResponse("请从界面所在地址访问");
    }
    boolean get = "GET".equals(ctx.method().name());
    if (!get && !"1".equals(ctx.header("X-Dcmknife-Request"))) {
      throw new ForbiddenResponse("缺少界面请求标记");
    }
    if (remote && !(get && MODE.equals(ctx.path())) && !LOGIN.equals(ctx.path()) && !valid(ctx)) {
      throw new UnauthorizedResponse("请重新登录");
    }
  }

  private boolean valid(Context ctx) {
    String key = ctx.header("Authorization");
    synchronized (sessions) {
      long now = System.nanoTime();
      sessions.values().removeIf(time -> now - time >= TTL);
      return sessions.replace(key, now) != null;
    }
  }

  private record Login(String token) {}

  private void login(Context ctx) {
    String token = UiServer.body(ctx, Login.class).token();
    if (token == null || !MessageDigest.isEqual(secret, token.getBytes(StandardCharsets.UTF_8))) {
      throw new UnauthorizedResponse("访问口令错误");
    }
    String id = UUID.randomUUID().toString();
    synchronized (sessions) {
      if (sessions.size() >= 32) {
        sessions.remove(sessions.keySet().iterator().next());
      }
      sessions.put("Bearer " + id, System.nanoTime());
    }
    ctx.json(Map.of("session", id));
  }
}
