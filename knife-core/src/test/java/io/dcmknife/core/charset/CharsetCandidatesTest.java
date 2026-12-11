package io.dcmknife.core.charset;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.dcmknife.core.result.KnifeException;
import java.nio.charset.Charset;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class CharsetCandidatesTest {
  @ParameterizedTest
  @CsvSource({"utf8,ISO_IR 192", "UTF8,ISO_IR 192", "gb18030,GB18030", "gbk,GBK", "ir58,ISO 2022 IR 58",
      "latin1,ISO_IR 100", "ISO_IR 192,ISO_IR 192", "iso_ir 100,ISO_IR 100",
      "ISO 2022 IR 58,ISO 2022 IR 58"})
  void normalize(String alias, String expected) {
    assertThat(CharsetCandidates.normalize(alias)).isEqualTo(expected);
  }

  @Test
  void unknownAliasIsInvalid() {
    assertThatThrownBy(() -> CharsetCandidates.normalize("big5")).isInstanceOf(KnifeException.class);
  }

  @Test
  void dicomValues() {
    assertThat(CharsetCandidates.dicomValue("ISO 2022 IR 58")).containsExactly("", "ISO 2022 IR 58");
    assertThat(CharsetCandidates.dicomValue("GB18030")).containsExactly("GB18030");
  }

  @Test
  void strictValidity() {
    byte[] gb = "张三".getBytes(Charset.forName("GB18030"));
    byte[] utf8 = "张三".getBytes(UTF_8);
    assertThat(CharsetCandidates.strictlyValid("GB18030", gb)).isTrue();
    assertThat(CharsetCandidates.strictlyValid("ISO_IR 192", gb)).isFalse();
    assertThat(CharsetCandidates.strictlyValid("ISO_IR 192", utf8)).isTrue();
    assertThat(CharsetCandidates.strictlyValid("ISO_IR 100", utf8)).isFalse(); // 含 0x80–0x9F
    assertThat(CharsetCandidates.strictlyValid("ISO_IR 100", gb)).isTrue();
    assertThat(CharsetCandidates.strictlyValid("ISO 2022 IR 58", gb)).isFalse(); // 没有转义序列
    assertThat(CharsetCandidates.decode("GB18030", gb)).isEqualTo("张三");
  }
}
