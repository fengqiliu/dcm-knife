package io.dcmknife.core.hl7;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;

import io.dcmknife.core.result.ErrorCode;
import io.dcmknife.core.result.KnifeException;
import io.dcmknife.testing.TestDicom;
import io.dcmknife.testing.TestHl7;
import java.io.RandomAccessFile;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class Hl7FilesTest {
  private static final String ORDER = TestHl7.order("C1", "UNICODE UTF-8", "张三");
  @TempDir Path dir;

  private static void assertCode(ErrorCode code, org.assertj.core.api.ThrowableAssert.ThrowingCallable call) {
    assertThatExceptionOfType(KnifeException.class).isThrownBy(call).extracting(KnifeException::code)
        .isEqualTo(code);
  }

  @ParameterizedTest
  @ValueSource(strings = {"\r", "\n", "\r\n"})
  void normalizesSegmentSeparators(String eol) {
    assertThat(Hl7Files.split(ORDER.replace("\r", eol).getBytes(UTF_8))).hasSize(1).first()
        .isEqualTo(ORDER.getBytes(UTF_8));
  }

  @Test
  void splitsSeveralMessagesAndIgnoresEnvelopes() {
    String second = TestHl7.order("C2", "UNICODE UTF-8", "李四");
    String batch = "FHS|^~\\&|HIS\rBHS|^~\\&|HIS\r\u000B" + ORDER + "\u001C\r\u000B" + second
        + "\u001C\rBTS|2\rFTS|1\r";
    var messages = Hl7Files.split(batch.getBytes(UTF_8));
    assertThat(messages).containsExactly(ORDER.getBytes(UTF_8), second.getBytes(UTF_8));
  }

  @Test
  void acceptsBomAndLeadingBlankLines() {
    var messages = Hl7Files.split(("\uFEFF\r\n\r\n" + ORDER.replace("\r", "\r\n") + "\r\n\r\n").getBytes(UTF_8));
    assertThat(messages).containsExactly(ORDER.getBytes(UTF_8));
  }

  @Test
  void keepsLoneLineFeedInsideCrSeparatedMessage() {
    String report = ORDER + "OBX|1|TX|||line1\nline2\r";
    assertThat(Hl7Files.split(report.getBytes(UTF_8))).containsExactly(report.getBytes(UTF_8));
  }

  @Test
  void addsTheMissingFinalSeparator() {
    assertThat(Hl7Files.split(ORDER.stripTrailing().getBytes(UTF_8))).containsExactly(ORDER.getBytes(UTF_8));
  }

  @ParameterizedTest
  @ValueSource(strings = {"", "\r\n", "hello", "hello\rMSH|^~\\&|HIS\r", "MSH", "MSHX|a", "<ORM_O01/>"})
  void rejectsOtherContent(String content) {
    assertCode(ErrorCode.NOT_HL7, () -> Hl7Files.split(content.getBytes(UTF_8)));
  }

  @Test
  void readsFilesAndReportsTheProblem() throws Exception {
    Path good = Files.writeString(dir.resolve("a.hl7"), ORDER);
    assertThat(Hl7Files.read(good)).containsExactly(ORDER.getBytes(UTF_8));
    assertCode(ErrorCode.FILE_NOT_FOUND, () -> Hl7Files.read(dir.resolve("missing.hl7")));
    assertThatExceptionOfType(KnifeException.class).isThrownBy(() -> Hl7Files.read(dir)).satisfies(e -> {
      assertThat(e.code()).isEqualTo(ErrorCode.INVALID_ARGUMENT);
      assertThat(e.getMessage()).contains("目录");
    });
    assertCode(ErrorCode.NOT_HL7, () -> Hl7Files.read(TestDicom.ct().write(dir.resolve("a.dcm"))));
    Path huge = dir.resolve("huge.hl7");
    try (var f = new RandomAccessFile(huge.toFile(), "rw")) {
      f.setLength(Hl7Files.MAX_BYTES + 1L);
    }
    assertCode(ErrorCode.INVALID_ARGUMENT, () -> Hl7Files.read(huge));
  }

  /** MLLP 结尾的 0x1C 0x0D 自带一个 CR，不能因此把 LF 分段的消息当成 CR 分段。 */
  @ParameterizedTest
  @ValueSource(strings = {"\u000B%s\u001C\r", "%s\r", "%s\r\n", "\u000B%s\u001C\r\u000B%s\u001C\r"})
  void lfSeparatedMessagesSurviveStrayCarriageReturns(String wrapper) {
    String lf = ORDER.replace("\r", "\n");
    String content = wrapper.replace("%s", lf);
    assertThat(Hl7Files.split(content.getBytes(UTF_8))).isNotEmpty()
        .allSatisfy(m -> assertThat(m).isEqualTo(ORDER.getBytes(UTF_8)));
  }

  @Test
  void separatesMessagesWithDifferentLineEndings() {
    String second = TestHl7.order("C2", "UNICODE UTF-8", "李四");
    assertThat(Hl7Files.split((ORDER.replace("\r", "\n") + second).getBytes(UTF_8)))
        .containsExactly(ORDER.getBytes(UTF_8), second.getBytes(UTF_8));
  }

  @Test
  void separatesFramesWithoutAFinalSegmentTerminator() {
    String bare = ORDER.stripTrailing();
    assertThat(Hl7Files.split(("\u000B" + bare + "\u001C\r\u000B" + bare + "\u001C\r").getBytes(UTF_8)))
        .containsExactly(ORDER.getBytes(UTF_8), ORDER.getBytes(UTF_8));
  }
}
