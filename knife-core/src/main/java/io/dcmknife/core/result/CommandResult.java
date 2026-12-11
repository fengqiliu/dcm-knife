package io.dcmknife.core.result;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonPropertyOrder;
import java.util.List;

/** 所有命令统一的外层结果，对应 JSON 的 {@code dcmknife/v1} 结构。 */
@JsonPropertyOrder({"schema", "command", "ok", "result", "diagnosis", "error", "warnings"})
public record CommandResult(
    String schema,
    String command,
    boolean ok,
    @JsonInclude(JsonInclude.Include.NON_NULL) Object result,
    @JsonInclude(JsonInclude.Include.NON_NULL) Object diagnosis,
    @JsonInclude(JsonInclude.Include.NON_NULL) KnifeError error,
    @JsonInclude(JsonInclude.Include.ALWAYS) List<KnifeWarning> warnings) {

  public static final String SCHEMA = "dcmknife/v1";

  public CommandResult {
    warnings = warnings == null ? List.of() : List.copyOf(warnings);
  }

  public static CommandResult success(String command, Object result) {
    return new CommandResult(SCHEMA, command, true, result, null, null, List.of());
  }

  public static CommandResult failure(String command, KnifeError error, Object result) {
    return new CommandResult(SCHEMA, command, false, result, null, error, List.of());
  }

  public CommandResult withDiagnosis(Object diagnosis) {
    return new CommandResult(schema, command, ok, result, diagnosis, error, warnings);
  }

  public CommandResult withWarnings(List<KnifeWarning> warnings) {
    return new CommandResult(schema, command, ok, result, diagnosis, error, warnings);
  }

  /** 成功为 0，否则按错误码映射。 */
  @JsonIgnore
  public int exitCode() {
    if (ok) {
      return 0;
    }
    return ErrorCode.valueOf(error.code()).exitCode();
  }
}
