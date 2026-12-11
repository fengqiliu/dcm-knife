package io.dcmknife.core.diag;

import static org.assertj.core.api.Assertions.assertThat;

import io.dcmknife.core.diag.StatusInfo.Category;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class StatusExplainerTest {
  @Test
  void statusA801() {
    var s = StatusExplainer.explain(0xA801);
    assertThat(s.hex()).isEqualTo("0xA801");
    assertThat(s.category()).isEqualTo(Category.FAILURE);
    assertThat(s.messageZh()).contains("目标 AE");
  }

  @Test
  void statusRangeFallback() {
    assertThat(StatusExplainer.explain(0xA7FE).messageZh()).contains("存储空间");
    assertThat(StatusExplainer.explain(0xA9FE).messageZh()).contains("SOP 类");
    assertThat(StatusExplainer.explain(0xC123).category()).isEqualTo(Category.FAILURE);
    assertThat(StatusExplainer.explain(0xB123).category()).isEqualTo(Category.WARNING);
    assertThat(StatusExplainer.explain(0xFF01).category()).isEqualTo(Category.PENDING);
    assertThat(StatusExplainer.explain(0xFE00).category()).isEqualTo(Category.CANCEL);
    assertThat(StatusExplainer.explain(0x0000).category()).isEqualTo(Category.SUCCESS);
    assertThat(StatusExplainer.explain(0x1234).category()).isEqualTo(Category.FAILURE);
  }

  @ParameterizedTest
  @ValueSource(ints = {0x0000, 0x0001, 0x0105, 0x0106, 0x0110, 0x0111, 0x0117, 0x0122, 0x0124, 0x0211,
      0x0212, 0x0213, 0xA700, 0xA701, 0xA702, 0xA801, 0xA900, 0xB000, 0xB006, 0xB007, 0xC000, 0xFE00,
      0xFF00, 0xFF01})
  void tsvCoversRequiredCodes(int status) {
    assertThat(StatusExplainer.isKnown(status)).as(Integer.toHexString(status)).isTrue();
    var s = StatusExplainer.explain(status);
    assertThat(s.messageZh()).matches("(?s).*\\p{IsHan}.*");
    assertThat(s.hintZh()).isNotNull();
  }
}
