package io.dcmknife.cli.mcp;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.dcmknife.cli.CliHarness;
import io.dcmknife.cli.ContractAssertions;
import io.dcmknife.cli.output.Json;
import io.dcmknife.core.mpps.MppsService;
import io.dcmknife.core.mpps.WorklistLink;
import io.dcmknife.testing.TestDicom;
import io.dcmknife.testing.TestHl7;
import io.dcmknife.testing.TestMllpPeer;
import java.io.OutputStream;
import java.io.PrintStream;
import java.nio.charset.Charset;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.HexFormat;
import java.util.List;
import org.dcm4che3.data.Attributes;
import org.dcm4che3.data.Tag;
import org.dcm4che3.data.VR;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class PhiMaskerTest {
  private static final ObjectMapper M = new ObjectMapper();
  private static final byte[] GB_NAME = "张三".getBytes(Charset.forName("GB18030"));

  @TempDir Path home;

  private CommandTools tools(boolean allowPhi) {
    return new CommandTools(home, List.of(), allowPhi, new PrintStream(OutputStream.nullOutputStream()));
  }

  private ToolResult call(CommandTools tools, String tool, String json) throws Exception {
    return tools.call(tool, M.readTree(json), CommandToolsTest.ctx());
  }

  private Path richFile() {
    TestDicom dicom = TestDicom.ct().charset("ISO_IR 192").patient("张^三", "P123")
        .set(Tag.PatientBirthDate, VR.DA, "19800101")
        .set(Tag.PatientAddress, VR.LO, "北京市某路 1 号")
        .set(Tag.ReferringPhysicianName, VR.PN, "李^医生");
    Attributes attrs = dicom.attributes();
    Attributes other = new Attributes();
    other.setString(Tag.PatientID, VR.LO, "OTHER1");
    other.setString(Tag.IssuerOfPatientID, VR.LO, "HOSP");
    attrs.newSequence(Tag.OtherPatientIDsSequence, 1).add(other);
    Attributes step = new Attributes();
    step.setString(Tag.ScheduledPerformingPhysicianName, VR.PN, "王^技师");
    step.setString(Tag.ScheduledStationAETitle, VR.AE, "CT01");
    attrs.newSequence(Tag.ScheduledProcedureStepSequence, 1).add(step);
    return TestDicom.writeAttributes(home.resolve("data/rich.dcm"), attrs);
  }

  private static void assertNoPhi(String text) {
    assertThat(text).doesNotContain("张", "P123", "19800101", "北京", "李", "OTHER1", "HOSP", "王");
  }

  @Test
  void dumpMasksIdentityButKeepsUidsAndStudyDate() throws Exception {
    Path file = richFile();
    String uid = TestDicom.read(file).getString(Tag.StudyInstanceUID);
    ToolResult r = call(tools(false), "dump", "{\"paths\":[\"" + CommandToolsTest.json(file) + "\"]}");
    String text = r.structured().toString();
    assertNoPhi(text);
    assertThat(text).contains(uid, "20260101", "CT01", "\"***\"");
    assertThat(r.meta().path("dcmknife/masked").asBoolean()).isTrue();
    ContractAssertions.assertValid("dump", r.structured());
  }

  @Test
  void allowPhiReturnsValuesUnchanged() throws Exception {
    Path file = richFile();
    ToolResult r = call(tools(true), "dump", "{\"paths\":[\"" + CommandToolsTest.json(file) + "\"]}");
    assertThat(r.structured().toString()).contains("张^三", "P123", "OTHER1", "王^技师");
    assertThat(r.meta()).isNull();
  }

  private Path rawGbFile() {
    return TestDicom.writeRawText(home.resolve("data/gb.dcm"), null, Tag.PatientName, VR.PN, GB_NAME);
  }

  private static void assertCharsetFieldMasked(JsonNode field) {
    String hex = HexFormat.ofDelimiter(" ").withUpperCase().formatHex(GB_NAME);
    assertThat(field.path("rawHex").asText()).doesNotContain(hex).startsWith("***");
    field.path("decodings").forEach(d -> assertThat(d.asText()).isEqualTo("***"));
    assertThat(field.path("validIn").toString()).contains("GB18030");
  }

  @Test
  void dumpCharsetCheckKeepsConclusionOnly() throws Exception {
    Path file = rawGbFile();
    ToolResult r = call(tools(false), "dump", "{\"paths\":[\"" + CommandToolsTest.json(file)
        + "\"],\"charset_check\":true}");
    JsonNode charset = r.structured().at("/result/charset");
    assertThat(charset.path("verdict").asText()).isNotEmpty();
    assertCharsetFieldMasked(charset.at("/fields/0"));
    assertThat(r.structured().toString()).doesNotContain("张");
    ContractAssertions.assertValid("dump", r.structured());
  }

  @Test
  void charsetCheckKeepsConclusionOnly() throws Exception {
    Path file = rawGbFile();
    ToolResult r = call(tools(false), "charset_check", "{\"paths\":[\"" + CommandToolsTest.json(file) + "\"]}");
    JsonNode report = r.structured().at("/result/files/0/report");
    assertThat(report.path("verdict").asText()).isEqualTo("UNDECLARED_NON_ASCII");
    assertThat(report.path("suggested").asText()).isNotEmpty();
    assertCharsetFieldMasked(report.at("/fields/0"));
    assertThat(r.structured().toString()).doesNotContain("张");
    ContractAssertions.assertValid("charset", r.structured());
  }

  @Test
  void findMasksKeywordKeyedObjectsAndNestedSequences() throws Exception {
    var cli = CliHarness.withHome(home);
    cli.run("scp", "mwl", "--init-sample");
    var mwl = cli.runAsync("scp", "mwl", "--port", "0", "--bind", "127.0.0.1", "--format", "jsonl",
        "--max-associations", "1");
    int port = mwl.awaitEvent("scp_started").path("port").asInt();
    ToolResult r = call(tools(false), "find", "{\"node\":\"DCMKNIFE@127.0.0.1:" + port + "\",\"level\":\"MWL\"}");
    String text = r.structured().toString();
    assertThat(r.structured().at("/result/count").asInt()).as(text).isPositive();
    assertThat(text).doesNotContain("张三", "\"P0001\"", "19800101", "李医生");
    assertThat(text).contains("ACC0001");
    assertThat(r.structured().at("/result/matches/0/PatientName").asText()).isEqualTo("***");
    ContractAssertions.assertValid("find", r.structured());
    mwl.await(Duration.ofSeconds(40));
  }

  @Test
  void mppsAndCommitEventsAreMasked() throws Exception {
    ObjectNode mpps = (ObjectNode) M.readTree("{\"event\":\"mpps_received\",\"op\":\"create\","
        + "\"sopInstanceUid\":\"1.2.3\",\"worklistMatch\":{\"matched\":true,\"by\":\"accessionNumber\","
        + "\"accessionNumber\":\"ACC1\",\"patientId\":\"P9\",\"patientName\":\"张^三\"},\"findings\":[]}");
    assertThat(PhiMasker.mask(mpps)).isTrue();
    assertThat(mpps.at("/worklistMatch/patientId").asText()).isEqualTo("***");
    assertThat(mpps.at("/worklistMatch/patientName").asText()).isEqualTo("***");
    assertThat(mpps.at("/worklistMatch/accessionNumber").asText()).isEqualTo("ACC1");
    ObjectNode commit = (ObjectNode) M.readTree("{\"event\":\"commit_report\",\"transactionUid\":\"1.2\","
        + "\"failures\":[{\"sopInstanceUid\":\"1.2.3\",\"reason\":\"0x0112\"}],\"ok\":true}");
    assertThat(PhiMasker.mask(commit)).as("承诺事件不含身份信息").isFalse();
  }

  /** 患者 ID、姓名不一致的 MPPS：遮蔽后整条事件（含 findings）不再出现任何一方的值。 */
  @Test
  void mppsMismatchFindingsLeakNoPhi() throws Exception {
    Attributes mppsDs = new Attributes();
    mppsDs.setString(Tag.SpecificCharacterSet, VR.CS, "ISO_IR 192");
    mppsDs.setString(Tag.PatientID, VR.LO, "P9999");
    mppsDs.setString(Tag.PatientName, VR.PN, "李^四");
    Attributes step = new Attributes();
    step.setString(Tag.AccessionNumber, VR.SH, "ACC1");
    step.setString(Tag.StudyInstanceUID, VR.UI, "1.2.3.4");
    mppsDs.newSequence(Tag.ScheduledStepAttributesSequence, 1).add(step);
    Attributes entry = new Attributes();
    entry.setString(Tag.SpecificCharacterSet, VR.CS, "ISO_IR 192");
    entry.setString(Tag.AccessionNumber, VR.SH, "ACC1");
    entry.setString(Tag.PatientID, VR.LO, "P0001");
    entry.setString(Tag.PatientName, VR.PN, "张^三");
    entry.setString(Tag.StudyInstanceUID, VR.UI, "1.2.3.4");
    var match = WorklistLink.match(mppsDs, List.of(entry));
    assertThat(match.findings()).hasSize(2);

    ObjectNode event = (ObjectNode) M.readTree("{\"event\":\"mpps_received\",\"ts\":\"2026-12-13T00:00:00Z\","
        + "\"op\":\"create\",\"sopInstanceUid\":\"1.2.3\",\"status\":\"IN PROGRESS\",\"callingAet\":\"CT01\","
        + "\"responseStatus\":\"0x0000\"}");
    event.set("findings", Json.MAPPER.valueToTree(match.findings().stream().map(MppsService::findingData)
        .toList()));
    ContractAssertions.assertEventValid("scp", event);
    assertThat(event.toString()).contains("P9999", "P0001");

    assertThat(PhiMasker.mask(event)).isTrue();
    assertThat(event.toString()).doesNotContain("P9999", "P0001", "李", "张");
    assertThat(event.at("/findings/0/code").asText()).isEqualTo("PATIENT_ID_MISMATCH");
    ContractAssertions.assertEventValid("scp", event);
  }

  @Test
  void eventFieldsNamedLikeKeywordsAreMasked() throws Exception {
    ObjectNode event = (ObjectNode) M.readTree("{\"event\":\"file_stored\",\"patientId\":\"P9\","
        + "\"sopInstanceUid\":\"1.2.3\",\"callingAet\":\"CT01\"}");
    assertThat(PhiMasker.mask(event)).isTrue();
    assertThat(event.path("patientId").asText()).isEqualTo("***");
    assertThat(event.path("sopInstanceUid").asText()).isEqualTo("1.2.3");
    assertThat(PhiMasker.mask(event)).as("已遮蔽的结构再次处理不算改动").isFalse();
  }

  @Test
  void receivedFilePathsHidePatientIdDirectory() throws Exception {
    ObjectNode event = (ObjectNode) M.readTree("{\"event\":\"file_stored\",\"patientId\":\"P9\","
        + "\"path\":\"D:\\\\recv\\\\P9\\\\1.2\\\\1.2.3\\\\1.2.3.4.dcm\",\"sopInstanceUid\":\"1.2.3.4\"}");
    assertThat(PhiMasker.mask(event)).isTrue();
    assertThat(event.path("path").asText()).isEqualTo("D:\\recv\\***\\1.2\\1.2.3\\1.2.3.4.dcm");

    ObjectNode envelope = (ObjectNode) M.readTree("{\"ok\":true,\"command\":\"get\",\"result\":{"
        + "\"operation\":\"get\",\"level\":\"STUDY\",\"completed\":1,\"failed\":0,\"warning\":0,"
        + "\"remaining\":0,\"failedSopInstanceUids\":[],\"outputDir\":\"/data/retrieved\","
        + "\"storedFiles\":[\"/data/retrieved/PID 7/1.2/1.2.3/1.2.3.4.dcm\"]}}");
    assertThat(PhiMasker.mask(envelope)).isTrue();
    assertThat(envelope.at("/result/storedFiles/0").asText()).isEqualTo("/data/retrieved/***/1.2/1.2.3/1.2.3.4.dcm");
    assertThat(envelope.at("/result/outputDir").asText()).isEqualTo("/data/retrieved");
    assertThat(PhiMasker.mask(envelope)).as("已遮蔽的路径再次处理不算改动").isFalse();
  }

  private static JsonNode hl7Field(JsonNode message, String path) {
    for (JsonNode segment : message.path("segments")) {
      for (JsonNode f : segment.path("fields")) {
        if (f.path("hl7Path").asText().equals(path)) {
          return f;
        }
      }
    }
    throw new AssertionError("没有字段 " + path + "：" + message);
  }

  /** HL7 消息正文全部遮蔽，只留 MSH 中用于路由的字段；折行的正文也不能从段名漏出去。 */
  @Test
  void hl7ContentIsMaskedExceptRoutingHeaders() throws Exception {
    Files.createDirectories(home.resolve("data"));
    Path file = Files.write(home.resolve("data/a.hl7"),
        (TestHl7.order("C1", "UNICODE UTF-8", "张三") + "北京市某路\r").getBytes(TestHl7.GB18030));
    String args = "{\"paths\":[\"" + CommandToolsTest.json(file) + "\"]}";
    ToolResult r = call(tools(false), "hl7_dump", args);
    String text = r.structured().toString();
    assertThat(text).doesNotContain("张", TestHl7.PATIENT_ID, "19800101", "CHEST", "1.2.3.4", "北京",
        HexFormat.ofDelimiter(" ").withUpperCase().formatHex(GB_NAME));
    JsonNode message = r.structured().at("/result/files/0/messages/0");
    assertThat(hl7Field(message, "MSH-9").path("value").asText()).isEqualTo("ORM^O01");
    assertThat(hl7Field(message, "MSH-3").path("value").asText()).isEqualTo("HIS");
    assertThat(hl7Field(message, "PID-5").path("value").asText()).isEqualTo("***");
    assertThat(hl7Field(message, "PID-5").path("name").asText()).isEqualTo("患者姓名");
    assertThat(message.at("/charset/suggested").asText()).isEqualTo("GB18030");
    assertCharsetFieldMasked(message.at("/charset/fields/0"));
    assertThat(r.meta().path("dcmknife/masked").asBoolean()).isTrue();
    ContractAssertions.assertValid("hl7", r.structured());

    assertThat(call(tools(true), "hl7_dump", args).structured().toString()).contains("张三", TestHl7.PATIENT_ID);
  }

  @Test
  void hl7SendMasksAckText() throws Exception {
    Files.createDirectories(home.resolve("data"));
    Path file = Files.writeString(home.resolve("data/a.hl7"), TestHl7.order("C1", "UNICODE UTF-8", "张三"));
    try (var peer = TestMllpPeer.start((n, message, socket) -> TestMllpPeer.send(socket,
        TestMllpPeer.ack("AE", "C1|patient 张三 P1001 not found") + "ERR|PID^1^5^张三\r"))) {
      ToolResult r = call(tools(false), "hl7_send", "{\"target\":\"127.0.0.1:" + peer.port()
          + "\",\"paths\":[\"" + CommandToolsTest.json(file) + "\"]}");
      assertThat(r.structured().at("/result/items/0/ack/code").asText()).isEqualTo("AE");
      assertThat(r.structured().at("/error/code").asText()).isEqualTo("HL7_REJECTED");
      assertThat(r.structured().toString()).doesNotContain("张", TestHl7.PATIENT_ID, "not found");
      ContractAssertions.assertValid("hl7", r.structured());
    }
  }

  /** 残缺消息的字段可能错位，落到平时不遮蔽的 MSH 字段和编码声明里。 */
  @Test
  void shiftedHl7ContentInHeaderFieldsIsMasked() throws Exception {
    Files.createDirectories(home.resolve("data"));
    Path file = Files.writeString(home.resolve("data/a.hl7"),
        "MSH|^~\\&|HIS|H1|RIS|R1|2026||ORM^O01|C1|P|2.4||||||张三\rPID|1||P1001\r"
        + "MSH|^~\\&|HIS|H1|李四|R1|2026||ORM^O01|王五|P|2.4||||||ZHANG SAN\rPID|1||P1001\r");
    ToolResult r = call(tools(false), "hl7_dump", "{\"paths\":[\"" + CommandToolsTest.json(file) + "\"]}");
    assertThat(r.structured().toString()).doesNotContain("张三", "李四", "王五", "ZHANG", TestHl7.PATIENT_ID);
    ContractAssertions.assertValid("hl7", r.structured());
  }

  /** 审查中发现的泄漏路径：LF 分段加 MLLP 封包时各段曾并入 MSH。 */
  @Test
  void lfSeparatedMllpCaptureIsMasked() throws Exception {
    Files.createDirectories(home.resolve("data"));
    Path file = Files.writeString(home.resolve("data/a.hl7"),
        "\u000BMSH|^~\\&|HIS|H1|RIS|R1|2026||ORM^O01|C1|P|2.4|\nPID|1||P1001||张三\n\u001C\r");
    ToolResult r = call(tools(false), "hl7_dump", "{\"paths\":[\"" + CommandToolsTest.json(file) + "\"]}");
    assertThat(r.structured().toString()).doesNotContain("张三", TestHl7.PATIENT_ID).contains("PID-5");
  }
}
