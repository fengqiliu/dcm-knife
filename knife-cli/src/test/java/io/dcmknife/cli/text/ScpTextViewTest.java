package io.dcmknife.cli.text;

import static org.assertj.core.api.Assertions.assertThat;

import io.dcmknife.core.event.KnifeEvent;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class ScpTextViewTest {

  /** text 模式在本机终端显示：不一致的两边值从结构化字段取出，附在说明后。 */
  @Test
  void mppsMismatchShowsBothValues() {
    var out = new ByteArrayOutputStream();
    var ps = new PrintStream(out, true, StandardCharsets.UTF_8);
    ScpTextView.eventPrinter(ps, ps).emit(KnifeEvent.of("mpps_received", Map.of("op", "create",
        "sopInstanceUid", "1.2.3", "status", "IN PROGRESS", "callingAet", "CT01", "responseStatus", "0x0000",
        "findings", List.of(Map.of("level", "error", "code", "PATIENT_ID_MISMATCH",
            "messageZh", "MPPS 中的患者 ID与工作列表不一致", "patientId", Map.of("mpps", "P9", "worklist", "P1"))))));

    assertThat(out.toString(StandardCharsets.UTF_8)).contains("PATIENT_ID_MISMATCH", "MPPS：P9，工作列表：P1");
  }
}
