package io.dcmknife.server;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.dcmknife.core.config.AppPaths;
import io.dcmknife.testing.TestDicom;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;
import org.dcm4che3.data.Tag;
import org.dcm4che3.data.UID;
import org.dcm4che3.data.VR;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class FileApiTest {
  private static final ObjectMapper MAPPER = new ObjectMapper();

  @TempDir Path home;
  @TempDir Path data;

  private UiServer server;
  private HttpClient http;

  @BeforeEach
  void start() {
    server = UiServer.start(AppPaths.resolve(home, null), 0);
    http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
  }

  @AfterEach
  void stop() {
    http.close();
    server.close();
  }

  @Test
  void listsRootsAndDirectory() throws Exception {
    TestDicom.ct().write(data.resolve("a.dcm"));

    JsonNode roots = json(get("/api/files/roots"));
    assertThat(roots.get(0).path("label").asText()).isEqualTo("便携目录");

    JsonNode listing = json(get("/api/files?path=" + enc(data)));
    assertThat(listing.path("entries").get(0).path("name").asText()).isEqualTo("a.dcm");
    assertThat(listing.path("truncated").asBoolean()).isFalse();
  }

  @Test
  void handlesChineseAndSpacePaths() throws Exception {
    Path dir = data.resolve("现场 数据");
    Path file = TestDicom.ct().patient("张三", "P1").charset("ISO_IR 192").write(dir.resolve("张三.dcm"));

    var listing = get("/api/files?path=" + enc(dir));
    assertThat(listing.statusCode()).isEqualTo(200);
    assertThat(json(listing).path("entries").get(0).path("name").asText()).isEqualTo("张三.dcm");
    var inspect = get("/api/files/inspect?path=" + enc(file));
    assertThat(inspect.statusCode()).isEqualTo(200);
    assertThat(json(inspect).path("path").asText()).isEqualTo(file.toString());
    var thumb = http.send(request("/api/files/thumbnail?path=" + enc(file)).GET().build(),
        HttpResponse.BodyHandlers.ofByteArray());
    assertThat(thumb.statusCode()).isEqualTo(200);
    assertThat(thumb.headers().firstValue("Content-Type")).hasValueSatisfying(v -> assertThat(v).startsWith("image/png"));
  }

  @Test
  void inspectReturnsUntruncatedTreeAndCharset() throws Exception {
    Path file = TestDicom.ct().patient("A".repeat(100), "P1").write(data.resolve("a.dcm"));

    JsonNode result = json(get("/api/files/inspect?path=" + enc(file)));

    JsonNode name = null;
    for (JsonNode node : result.path("dataset")) {
      if ("(0010,0010)".equals(node.path("tag").asText())) {
        name = node;
      }
    }
    assertThat(name).isNotNull();
    assertThat(name.path("values").get(0).asText()).hasSize(100);
    assertThat(result.at("/charset/verdict").asText()).isNotEmpty();
  }

  @Test
  void inspectNotDicomReturns422() throws Exception {
    Path text = Files.writeString(data.resolve("a.txt"), "not a dicom file at all");

    var notDicom = get("/api/files/inspect?path=" + enc(text));
    assertThat(notDicom.statusCode()).isEqualTo(422);
    assertThat(json(notDicom).path("code").asText()).isEqualTo("NOT_DICOM");
    assertThat(get("/api/files/inspect?path=" + enc(data.resolve("none.dcm"))).statusCode()).isEqualTo(404);
  }

  @Test
  void thumbnailUnsupportedReturns422() throws Exception {
    Path file = TestDicom.writeEncapsulated(data.resolve("j2k.dcm"), TestDicom.ct().attributes(),
        UID.JPEG2000, new byte[] {(byte) 0xFF, 0x4F, (byte) 0xFF, 0x51});

    var response = get("/api/files/thumbnail?path=" + enc(file));

    assertThat(response.statusCode()).isEqualTo(422);
    assertThat(json(response).path("code").asText()).isEqualTo("PREVIEW_UNSUPPORTED");
    assertThat(json(response).path("message").asText()).startsWith("此平台不支持该压缩格式预览");
  }

  @Test
  void editWritesNewFileByDefault() throws Exception {
    Path file = TestDicom.ct().write(data.resolve("a.dcm"));
    byte[] before = Files.readAllBytes(file);
    Path out = data.resolve("out");

    var response = post("/api/files/edit", Map.of("path", file.toString(),
        "sets", Map.of("(0010,0020):LO", "NEW1"), "outputDir", out.toString()));

    assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
    assertThat(json(response).path("output").asText()).isEqualTo(out.resolve("a.dcm").toString());
    assertThat(json(response).has("backup")).isFalse();
    assertThat(TestDicom.read(out.resolve("a.dcm")).getString(Tag.PatientID)).isEqualTo("NEW1");
    assertThat(Files.readAllBytes(file)).isEqualTo(before);
  }

  @Test
  void editIntoFolderWithSameNameKeepsExistingFile() throws Exception {
    Path file = TestDicom.ct().patient("A", "P1").write(data.resolve("series1/IM00001"));
    Path other = TestDicom.ct().patient("B", "P9").write(data.resolve("series2/IM00001"));

    var response = post("/api/files/edit", Map.of("path", file.toString(),
        "sets", Map.of("(0010,0020):LO", "NEW1"), "outputDir", data.resolve("series2").toString()));

    assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
    Path backup = data.resolve("series2/IM00001.bak");
    assertThat(json(response).path("backup").asText()).isEqualTo(backup.toString());
    assertThat(TestDicom.read(backup).getString(Tag.PatientID)).isEqualTo("P9");
    assertThat(TestDicom.read(other).getString(Tag.PatientID)).isEqualTo("NEW1");
  }

  @Test
  void editRefusesToOverwriteOriginal() throws Exception {
    Path file = TestDicom.ct().write(data.resolve("a.dcm"));
    byte[] before = Files.readAllBytes(file);

    var response = post("/api/files/edit", Map.of("path", file.toString(),
        "sets", Map.of("(0010,0020):LO", "NEW1"), "outputDir", data.toString()));

    assertThat(response.statusCode()).isEqualTo(400);
    assertThat(Files.readAllBytes(file)).isEqualTo(before);
  }

  @Test
  void editInPlaceKeepsBackup() throws Exception {
    Path file = TestDicom.ct().write(data.resolve("a.dcm"));

    var response = post("/api/files/edit", Map.of("path", file.toString(),
        "sets", Map.of("(0010,0020):LO", "NEW1"), "deletes", java.util.List.of("(0008,0050)"),
        "inPlace", true));

    assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
    assertThat(json(response).path("backup").asText()).isEqualTo(data.resolve("a.dcm.bak").toString());
    assertThat(data.resolve("a.dcm.bak")).exists();
    var edited = TestDicom.read(file);
    assertThat(edited.getString(Tag.PatientID)).isEqualTo("NEW1");
    assertThat(edited.contains(Tag.AccessionNumber)).isFalse();
  }

  @Test
  void editRejectsUnrepresentableValue() throws Exception {
    Path file = TestDicom.ct().charset("ISO_IR 100").write(data.resolve("a.dcm"));
    Path out = data.resolve("out");

    var response = post("/api/files/edit", Map.of("path", file.toString(),
        "sets", Map.of("(0010,0010):PN", "张三"), "outputDir", out.toString()));

    assertThat(response.statusCode()).isEqualTo(400);
    assertThat(json(response).path("message").asText()).contains("charset fix");
    assertThat(out.resolve("a.dcm")).doesNotExist();
  }

  @Test
  void charsetFixRewritesAsUtf8() throws Exception {
    Path file = TestDicom.writeRawText(data.resolve("a.dcm"), "ISO_IR 100", Tag.PatientName, VR.PN,
        "张三".getBytes(Charset.forName("GB18030")));
    Path out = data.resolve("out");

    var response = post("/api/files/charset-fix", Map.of("path", file.toString(),
        "from", "gb18030", "to", "utf8", "outputDir", out.toString()));

    assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
    var fixed = TestDicom.read(out.resolve("a.dcm"));
    assertThat(fixed.getString(Tag.SpecificCharacterSet)).isEqualTo("ISO_IR 192");
    assertThat(fixed.getString(Tag.PatientName)).isEqualTo("张三");
  }

  @Test
  void charsetFixRejectsUnknownTarget() throws Exception {
    Path file = TestDicom.ct().write(data.resolve("a.dcm"));

    var response = post("/api/files/charset-fix", Map.of("path", file.toString(),
        "from", "gb18030", "to", "latin1", "outputDir", data.resolve("out").toString()));

    assertThat(response.statusCode()).isEqualTo(400);
  }

  @Test
  void mutatingRequestsNeedUiHeader() throws Exception {
    Path file = TestDicom.ct().write(data.resolve("a.dcm"));
    String body = MAPPER.writeValueAsString(Map.of("path", file.toString(), "inPlace", true,
        "sets", Map.of("(0010,0020):LO", "X")));
    var request = HttpRequest.newBuilder(URI.create(server.url() + "/api/files/edit"))
        .header("Content-Type", "application/json")
        .POST(HttpRequest.BodyPublishers.ofString(body)).build();

    assertThat(http.send(request, HttpResponse.BodyHandlers.discarding()).statusCode()).isEqualTo(403);
    assertThat(data.resolve("a.dcm.bak")).doesNotExist();
  }

  private HttpResponse<String> get(String path) throws Exception {
    return http.send(request(path).GET().build(), HttpResponse.BodyHandlers.ofString());
  }

  private HttpResponse<String> post(String path, Object body) throws Exception {
    var request = request(path).header("Content-Type", "application/json")
        .POST(HttpRequest.BodyPublishers.ofString(MAPPER.writeValueAsString(body))).build();
    return http.send(request, HttpResponse.BodyHandlers.ofString());
  }

  private HttpRequest.Builder request(String path) {
    return HttpRequest.newBuilder(URI.create(server.url() + path))
        .timeout(Duration.ofSeconds(10)).header("X-Dcmknife-Request", "1");
  }

  private static String enc(Path path) {
    return URLEncoder.encode(path.toString(), StandardCharsets.UTF_8);
  }

  private static JsonNode json(HttpResponse<String> response) throws Exception {
    return MAPPER.readTree(response.body());
  }
}
