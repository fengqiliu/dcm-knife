package io.dcmknife.core.dicom;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class PathNamesTest {
  @ParameterizedTest
  @CsvSource(delimiter = '|', quoteCharacter = '\'', value = {
      "张三^李四|张三^李四",
      "a<b>c:d\"e/f\\g?h*i|a_b_c_d_e_f_g_h_i",
      "'  name. . '|name",
      "'   '|_EMPTY_",
      "'...'|_EMPTY_",
      "'tab\there'|tab_here"})
  void safeSegment(String in, String expected) {
    assertThat(PathNames.safeSegment(in)).isEqualTo(expected);
  }

  @org.junit.jupiter.api.Test
  void pipeIsReplaced() {
    assertThat(PathNames.safeSegment("a|b")).isEqualTo("a_b");
    assertThat(PathNames.safeSegment(null)).isEqualTo("_EMPTY_");
  }
}
