package io.dcmknife.cli;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import io.dcmknife.cli.output.JsonlEventSink;
import io.dcmknife.core.event.KnifeEvent;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * jsonl 输出不写值为 null 的字段：事件中可能为 null 的字段在 schema 中不能是必填。按服务端实际产生的数据（含 null）
 * 经真实的 {@link JsonlEventSink} 输出后校验。
 */
class ScpEventNullFieldsContractTest {

  private static JsonNode emit(String event, Map<String, Object> data) throws Exception {
    var buf = new ByteArrayOutputStream();
    new JsonlEventSink(new PrintStream(buf, true, StandardCharsets.UTF_8)).emit(KnifeEvent.of(event, data));
    return CliHarness.MAPPER.readTree(buf.toString(StandardCharsets.UTF_8));
  }

  @Test
  void commitReportWithoutDestination() throws Exception {
    Map<String, Object> m = new LinkedHashMap<>();
    m.put("transactionUid", "1.2.3");
    m.put("succeeded", 0);
    m.put("failed", 0);
    m.put("failures", List.of());
    m.put("failuresTruncated", false);
    m.put("mode", "new");
    m.put("destination", null);
    m.put("ok", false);
    m.put("diagnosis", "不知道把承诺结果发到哪里");
    JsonNode line = emit("commit_report", m);
    assertThat(line.has("destination")).isFalse();
    ContractAssertions.assertEventValid("scp", line);
  }

  @Test
  void commitRequestWithoutTransactionUid() throws Exception {
    Map<String, Object> m = new LinkedHashMap<>();
    m.put("callingAet", "MODALITY");
    m.put("transactionUid", null);
    m.put("count", 1);
    m.put("status", "0x0120");
    m.put("diagnosis", "承诺请求缺少 Transaction UID");
    JsonNode line = emit("commit_request", m);
    assertThat(line.has("transactionUid")).isFalse();
    ContractAssertions.assertEventValid("scp", line);
  }

  @Test
  void mppsReceivedWithoutStatus() throws Exception {
    Map<String, Object> m = new LinkedHashMap<>();
    m.put("op", "set");
    m.put("sopInstanceUid", "1.2.3");
    m.put("status", null);
    m.put("callingAet", "MODALITY");
    m.put("responseStatus", "0x0112");
    m.put("messageZh", "没有这个 MPPS 实例");
    m.put("findings", List.of());
    JsonNode line = emit("mpps_received", m);
    assertThat(line.has("status")).isFalse();
    ContractAssertions.assertEventValid("scp", line);
  }

  @Test
  void qrRetrieveCGetWithoutDestination() throws Exception {
    Map<String, Object> m = new LinkedHashMap<>();
    m.put("callingAet", "VIEWER");
    m.put("op", "C-GET");
    m.put("destination", null);
    m.put("instances", 1);
    m.put("completed", 1);
    m.put("failed", 0);
    m.put("warning", 0);
    m.put("canceled", false);
    JsonNode line = emit("qr_retrieve", m);
    assertThat(line.has("destination")).isFalse();
    ContractAssertions.assertEventValid("scp", line);
  }

  @Test
  void qrQueryWithoutLevel() throws Exception {
    Map<String, Object> m = new LinkedHashMap<>();
    m.put("callingAet", "VIEWER");
    m.put("model", "STUDY_ROOT");
    m.put("level", null);
    m.put("keys", Map.of());
    m.put("matches", 0);
    JsonNode line = emit("qr_query", m);
    assertThat(line.has("level")).isFalse();
    ContractAssertions.assertEventValid("scp", line);
  }

  @Test
  void unscheduledWorklistMatchWithoutByAccessionAndName() throws Exception {
    Map<String, Object> wm = new LinkedHashMap<>();
    wm.put("matched", false);
    wm.put("by", null);
    wm.put("accessionNumber", null);
    wm.put("patientId", null);
    wm.put("patientName", null);
    Map<String, Object> m = new LinkedHashMap<>();
    m.put("op", "create");
    m.put("sopInstanceUid", "1.2.3");
    m.put("status", "IN PROGRESS");
    m.put("callingAet", "MODALITY");
    m.put("responseStatus", "0x0000");
    m.put("worklistMatch", wm);
    m.put("findings", List.of(Map.of("level", "warn", "code", "UNSCHEDULED", "messageZh", "未排程检查")));
    JsonNode line = emit("mpps_received", m);
    assertThat(line.path("worklistMatch").has("by")).isFalse();
    ContractAssertions.assertEventValid("scp", line);
  }
}
