package io.dcmknife.cli.mcp;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.dcmknife.cli.CliHarness;
import io.dcmknife.cli.ContractAssertions;
import io.dcmknife.testing.TestDicom;
import java.io.OutputStream;
import java.io.PrintStream;
import java.nio.charset.Charset;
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
}
