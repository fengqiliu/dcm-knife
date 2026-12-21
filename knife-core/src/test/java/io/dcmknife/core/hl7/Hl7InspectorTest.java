package io.dcmknife.core.hl7;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;

import io.dcmknife.core.charset.CharsetReport.Verdict;
import io.dcmknife.core.hl7.Hl7Message.Field;
import io.dcmknife.core.hl7.Hl7Message.Finding;
import io.dcmknife.core.hl7.Hl7Message.Segment;
import io.dcmknife.testing.TestHl7;
import java.nio.charset.Charset;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class Hl7InspectorTest {
  private static final Charset GB = TestHl7.GB18030;

  private static Hl7Message inspect(String declared, String name, Charset actual) {
    return Hl7Inspector.inspect(TestHl7.order("C1", declared, name).getBytes(actual));
  }

  private static Field field(Hl7Message m, String path) {
    return m.segments().stream().flatMap(s -> s.fields().stream()).filter(f -> f.hl7Path().equals(path))
        .findFirst().orElseThrow(() -> new AssertionError("没有字段 " + path));
  }

  @Test
  void decodesBeforeSplitting() {
    String name = TestHl7.gbkCharsEndingIn('|', '^', '\\', '~');
    var m = inspect("GB 18030-2000", name, GB);
    assertThat(m.value("PID-5")).contains(name);
    assertThat(m.value("PID-3")).contains(TestHl7.PATIENT_ID);
    assertThat(m.charset().verdict()).isEqualTo(Verdict.OK);
  }

  @Test
  void findsTheDeclarationAfterMultibyteHeaderFields() {
    // 发送应用名含第二字节为 | 的汉字：按字节拆分会让 MSH-18 错位
    String text = TestHl7.order("C1", "GB 18030-2000", "张三")
        .replace("|HIS|", "|" + TestHl7.gbkCharsEndingIn('|') + "|");
    var m = Hl7Inspector.inspect(text.getBytes(GB));
    assertThat(m.charset().declared()).isEqualTo("GB 18030-2000");
    assertThat(m.charset().verdict()).isEqualTo(Verdict.OK);
    assertThat(m.controlId()).isEqualTo("C1");
  }

  @Test
  void readsHeaderAndNumbersMshFields() {
    var m = inspect("UNICODE UTF-8", "张三", UTF_8);
    assertThat(m.type()).isEqualTo("ORM^O01");
    assertThat(m.controlId()).isEqualTo("C1");
    assertThat(m.version()).isEqualTo("2.4");
    assertThat(m.value("MSH-1")).contains("|");
    assertThat(m.value("MSH-2")).contains("^~\\&");
    assertThat(m.value("MSH-3")).contains("HIS");
    assertThat(m.value("MSH-18")).contains("UNICODE UTF-8");
    assertThat(m.charset().verdict()).isEqualTo(Verdict.OK);
    assertThat(m.charset().used()).isEqualTo("ISO_IR 192");
    assertThat(m.findings()).isEmpty();
  }

  @Test
  void honorsOtherFieldSeparators() {
    var m = Hl7Inspector.inspect(TestHl7.order("C1", "UNICODE UTF-8", "张三").replace('|', '#').getBytes(UTF_8));
    assertThat(m.value("MSH-1")).contains("#");
    assertThat(m.type()).isEqualTo("ORM^O01");
    assertThat(m.value("PID-5")).contains("张三");
  }

  @Test
  void reportsWrongDeclarationAndShowsReadableText() {
    var m = inspect("UNICODE UTF-8", "张三", GB);
    assertThat(m.charset().verdict()).isEqualTo(Verdict.MISMATCH_SUSPECTED);
    assertThat(m.charset().suggested()).isEqualTo("GB18030");
    assertThat(m.charset().used()).isEqualTo("GB18030");
    assertThat(m.value("PID-5")).contains("张三");
    assertThat(m.charset().fields()).singleElement().satisfies(f -> {
      assertThat(f.hl7Path()).isEqualTo("PID-5");
      assertThat(f.rawHex()).isEqualTo("D5 C5 C8 FD");
      assertThat(f.decodings()).containsOnlyKeys("ISO_IR 192", "GB18030", "GBK", "ISO_IR 100")
          .containsEntry("GB18030", "张三");
      assertThat(f.validIn()).contains("GB18030", "GBK").doesNotContain("ISO_IR 192");
    });
    assertThat(m.charset().messageZh()).contains("GB18030").doesNotContain("张三");
  }

  @ParameterizedTest
  @CsvSource({"8859/1,GB18030", "ASCII,GB18030", "XYZ,GB18030", "GB 18030-2000,UTF-8", "8859/1,UTF-8"})
  void suspectsOtherWrongDeclarations(String declared, String actual) {
    var m = inspect(declared, "张三丰", Charset.forName(actual));
    assertThat(m.charset().verdict()).as(declared).isEqualTo(Verdict.MISMATCH_SUSPECTED);
    assertThat(m.value("PID-5")).contains("张三丰");
  }

  @ParameterizedTest
  @CsvSource({"UNICODE UTF-8,UTF-8", "utf-8,UTF-8", "UTF8,UTF-8", "GB 18030-2000,GB18030", "GB 18030,GB18030",
      "GB18030,GB18030", "GB18030-2000,GB18030", "GB 18030-2005,GB18030", "UNICODE UTF8,UTF-8", "GB-2312,GBK", "GBK,GBK", "GB2312,GBK", "~GBK,GBK"})
  void acceptsUsualDeclarations(String declared, String actual) {
    assertThat(inspect(declared, "张三", Charset.forName(actual)).charset().verdict()).isEqualTo(Verdict.OK);
  }

  @Test
  void latin1TextIsAccepted() {
    var m = inspect("8859/1", "Müller", java.nio.charset.StandardCharsets.ISO_8859_1);
    assertThat(m.charset().verdict()).isEqualTo(Verdict.OK);
    assertThat(m.value("PID-5")).contains("Müller");
  }

  @Test
  void reportsUndeclaredAndAsciiOnly() {
    var undeclared = inspect("", "张三", GB);
    assertThat(undeclared.charset().verdict()).isEqualTo(Verdict.UNDECLARED_NON_ASCII);
    assertThat(undeclared.charset().declared()).isNull();
    assertThat(undeclared.charset().suggested()).isEqualTo("GB18030");
    assertThat(inspect("", "张三", UTF_8).charset().messageZh()).contains("UTF-8").doesNotContain("ISO_IR");
    assertThat(inspect("", "ZHANG^SAN", UTF_8).charset().verdict()).isEqualTo(Verdict.NO_NON_ASCII);
  }

  @Test
  void namesFieldsInChinese() {
    var m = Hl7Inspector.inspect((TestHl7.order("C1", "UNICODE UTF-8", "张三") + "ZZZ|x\r").getBytes(UTF_8));
    assertThat(field(m, "PID-5").name()).isEqualTo("患者姓名");
    assertThat(field(m, "MSH-10").name()).isEqualTo("消息控制 ID");
    assertThat(field(m, "ZDS-1").name()).isEqualTo("检查实例 UID");
    assertThat(field(m, "ZZZ-1").name()).isNull();
  }

  @Test
  void omitsEmptyFieldsAndCountsRepeatedSegments() {
    var m = Hl7Inspector.inspect((TestHl7.order("C1", "", "A") + "OBX|1|TX|||one\rOBX|2|TX|||two\nlines\r")
        .getBytes(UTF_8));
    assertThat(m.segments().stream().filter(s -> s.name().equals("OBX")).map(Segment::index)).containsExactly(1, 2);
    var last = m.segments().getLast();
    assertThat(last.fields()).extracting(Field::hl7Path).containsExactly("OBX-1", "OBX-2", "OBX-5");
    assertThat(last.fields().getLast().value()).isEqualTo("two\nlines");
  }

  @Test
  void reportsMissingHeaderFieldsWithoutValues() {
    var m = Hl7Inspector.inspect("MSH|^~\\&|HIS\rPID|1||P1001||张三\r".getBytes(UTF_8));
    assertThat(m.findings()).extracting(Finding::code)
        .containsExactly("MISSING_MESSAGE_TYPE", "MISSING_CONTROL_ID", "MISSING_VERSION");
    assertThat(m.findings().toString()).doesNotContain("P1001", "张三");
    assertThat(m.type()).isNull();
  }

  /** 段名直接出现在结果里（不带 hl7Path，不会被遮蔽），不能把折行的正文当成段名。 */
  @Test
  void linesThatAreNotSegmentsNeverBecomeSegmentNames() {
    var m = Hl7Inspector.inspect((TestHl7.order("C1", "UNICODE UTF-8", "张三") + "患者张三|x\r").getBytes(UTF_8));
    var last = m.segments().getLast();
    assertThat(last.name()).isEqualTo("???");
    assertThat(last.fields()).singleElement().satisfies(f -> {
      assertThat(f.hl7Path()).isEqualTo("???-0");
      assertThat(f.value()).isEqualTo("患者张三|x");
    });
    assertThat(m.findings()).extracting(Finding::code).containsExactly("INVALID_SEGMENT");
    assertThat(m.findings().toString()).doesNotContain("张三");
  }

  /** “通”的 GBK 字节恰好也是合法的双字节 UTF-8，不能因此判为 UTF-8。 */
  @Test
  void shortGbTextThatIsAlsoValidUtf8IsNotMistaken() {
    assertThat(inspect("GB 18030-2000", "通", GB).charset().verdict()).isEqualTo(Verdict.OK);
    assertThat(inspect("", "通", GB).charset().suggested()).isEqualTo("GB18030");
  }

  /** 按字节数截断的字段会留下半个 UTF-8 字符：问题是截断，不是编码声明错误，后面的字段也不能错位。 */
  @Test
  void truncatedUtf8IsReportedAsTruncation() {
    byte[] name = "欧阳测试".getBytes(UTF_8);
    for (int cut = 1; cut <= 2; cut++) {
      String latin = new String(name, 0, name.length - cut, java.nio.charset.StandardCharsets.ISO_8859_1);
      byte[] raw = TestHl7.order("C1", "UNICODE UTF-8", latin).getBytes(java.nio.charset.StandardCharsets.ISO_8859_1);
      var m = Hl7Inspector.inspect(raw);
      assertThat(m.charset().verdict()).isEqualTo(Verdict.OK);
      assertThat(m.charset().used()).isEqualTo("ISO_IR 192");
      assertThat(m.value("PID-5").orElseThrow()).startsWith("欧阳测");
      assertThat(m.value("PID-7")).contains("19800101");
      assertThat(m.findings()).singleElement().satisfies(f -> {
        assertThat(f.code()).isEqualTo("BROKEN_CHARACTER");
        assertThat(f.messageZh()).contains("PID-5", "截断").doesNotContain("欧阳");
      });
      assertThat(m.charset().fields().getFirst().rawHex()).startsWith("E6 AC A7").doesNotContain("EF BF BD");
    }
  }

  @Test
  void truncatedUtf8WithoutDeclarationStillSuggestsUtf8() {
    byte[] name = "欧阳测试样本".getBytes(UTF_8);
    String latin = new String(name, 0, name.length - 1, java.nio.charset.StandardCharsets.ISO_8859_1);
    var m = Hl7Inspector.inspect(TestHl7.order("C1", "", latin).getBytes(java.nio.charset.StandardCharsets.ISO_8859_1));
    assertThat(m.charset().verdict()).isEqualTo(Verdict.UNDECLARED_NON_ASCII);
    assertThat(m.charset().suggested()).isEqualTo("ISO_IR 192");
  }

  @Test
  void unrecognizedDeclarationIsNotRepeatedInTheExplanation() {
    var m = inspect("张三", "李四", UTF_8);
    assertThat(m.charset().verdict()).isEqualTo(Verdict.MISMATCH_SUSPECTED);
    assertThat(m.charset().messageZh()).contains("无法识别").doesNotContain("张三");
  }
}
