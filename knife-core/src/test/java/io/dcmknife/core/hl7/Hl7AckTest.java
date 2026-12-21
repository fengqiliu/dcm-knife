package io.dcmknife.core.hl7;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;

import io.dcmknife.testing.TestHl7;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

class Hl7AckTest {
  private static final String ORDER = TestHl7.order("C1", "UNICODE UTF-8", "张三");

  private static Hl7Message ack(byte[] received, String code) {
    return Hl7Inspector.inspect(Hl7Files.split(Hl7Ack.build(received, code, "DCMKNIFE")).getFirst());
  }

  @Test
  void swapsPartiesAndEchoesControlId() {
    byte[] raw = Hl7Ack.build(ORDER.getBytes(UTF_8), "AA", "DCMKNIFE");
    var m = Hl7Inspector.inspect(raw);
    assertThat(m.value("MSH-3")).contains("RIS");
    assertThat(m.value("MSH-4")).contains("R1");
    assertThat(m.value("MSH-5")).contains("HIS");
    assertThat(m.value("MSH-6")).contains("H1");
    assertThat(m.value("MSH-7").orElseThrow()).matches("\\d{14}");
    assertThat(m.type()).isEqualTo("ACK");
    assertThat(m.controlId()).isNotBlank().isNotEqualTo("C1");
    assertThat(m.value("MSH-11")).contains("P");
    assertThat(m.version()).isEqualTo("2.4");
    assertThat(m.value("MSA-1")).contains("AA");
    assertThat(m.value("MSA-2")).contains("C1");
    assertThat(new String(raw, UTF_8)).endsWith("\r").doesNotContain("张三");
  }

  @Test
  void keepsTheSenderDelimitersAndNames() {
    byte[] gb = ORDER.replace('|', '#').replace("#RIS#", "#" + TestHl7.gbkCharsEndingIn('|') + "#")
        .replace("UNICODE UTF-8", "GB 18030-2000").getBytes(TestHl7.GB18030);
    byte[] raw = Hl7Ack.build(gb, "AE", "DCMKNIFE");
    String text = new String(raw, TestHl7.GB18030);
    assertThat(text).startsWith("MSH#^~\\&#" + TestHl7.gbkCharsEndingIn('|') + "#R1#HIS#H1#");
    assertThat(text).contains("\rMSA#AE#C1\r");
  }

  @Test
  void usesOwnNameWhenTheReceiverIsMissing() {
    assertThat(ack(ORDER.replace("|RIS|R1|", "|||").getBytes(UTF_8), "AA").value("MSH-3")).contains("DCMKNIFE");
  }

  @Test
  void answersContentThatIsNotHl7() {
    var m = ack("hello 张三".getBytes(StandardCharsets.UTF_8), "AR");
    assertThat(m.value("MSH-3")).contains("DCMKNIFE");
    assertThat(m.version()).isEqualTo("2.4");
    assertThat(m.value("MSA-1")).contains("AR");
    assertThat(m.value("MSA-2")).isEmpty();
  }
}
