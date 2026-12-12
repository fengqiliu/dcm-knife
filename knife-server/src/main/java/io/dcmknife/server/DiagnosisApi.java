package io.dcmknife.server;

import io.dcmknife.core.diag.AssociationReport.Direction;
import io.dcmknife.core.diag.AssociationReport.Outcome;
import io.dcmknife.core.diag.DiagnosisStore;
import io.dcmknife.core.diag.StatusExplainer;
import io.dcmknife.core.result.ErrorCode;
import io.dcmknife.core.result.KnifeException;
import io.javalin.config.JavalinConfig;
import io.javalin.http.Context;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;

final class DiagnosisApi {
  private static final String BASE = "/api/diagnosis";

  private DiagnosisApi() {}

  static void register(JavalinConfig cfg, DiagnosisStore store) {
    cfg.routes.get(BASE, ctx -> {
      try {
        String direction = param(ctx, "direction");
        String outcome = param(ctx, "outcome");
        var filter = new DiagnosisStore.Filter(date(ctx, "from"), date(ctx, "to"), ctx.queryParam("aet"),
            direction == null ? null : Direction.valueOf(direction), outcome == null ? null : Outcome.valueOf(outcome));
        ctx.json(store.history(filter, number(ctx, "page", 1), number(ctx, "size", 20)));
      } catch (DateTimeParseException | IllegalArgumentException e) {
        throw new KnifeException(ErrorCode.INVALID_ARGUMENT, "请检查日期、方向、关联结果和分页参数", e);
      }
    });
    cfg.routes.get(BASE + "/detail", ctx -> ctx.json(store.detail(ctx.queryParam("key"))));
    cfg.routes.get(BASE + "/status", ctx -> {
      String code = param(ctx, "code");
      if (code == null || !code.matches("(?i)(0x)?[0-9a-f]{4}")) {
        throw new KnifeException(ErrorCode.INVALID_ARGUMENT, "请输入四位十六进制状态码，例如 A700");
      }
      ctx.json(StatusExplainer.explain(Integer.parseInt(code.substring(code.length() - 4), 16)));
    });
  }

  private static String param(Context ctx, String name) {
    String value = ctx.queryParam(name);
    return value == null || value.isBlank() ? null : value.strip();
  }

  private static LocalDate date(Context ctx, String name) {
    String value = param(ctx, name);
    return value == null ? null : LocalDate.parse(value);
  }

  private static int number(Context ctx, String name, int fallback) {
    String value = param(ctx, name);
    return value == null ? fallback : Integer.parseInt(value);
  }
}
