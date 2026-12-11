package io.dcmknife.core.scp;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.time.Instant;
import org.junit.jupiter.api.Test;

class ScpExitConditionTest {
  @Test
  void maxFiles() {
    var c = new ScpExitCondition(2, null, null, null);
    c.onFileStored();
    assertThat(c.reached(Instant.now())).isEmpty();
    c.onFileStored();
    assertThat(c.reached(Instant.now())).contains("MAX_FILES");
  }

  @Test
  void maxAssociations() {
    var c = new ScpExitCondition(null, 1, null, null);
    c.onAssociationClosed();
    assertThat(c.reached(Instant.now())).contains("MAX_ASSOCIATIONS");
  }

  @Test
  void idle() {
    var c = new ScpExitCondition(null, null, Duration.ofSeconds(1), null);
    assertThat(c.reached(Instant.now())).isEmpty();
    assertThat(c.reached(Instant.now().plusSeconds(2))).contains("IDLE_TIMEOUT");
    c.onFileStored();
    assertThat(c.reached(Instant.now())).isEmpty();
  }

  @Test
  void duration() {
    var c = new ScpExitCondition(null, null, null, Duration.ofSeconds(5));
    assertThat(c.reached(Instant.now())).isEmpty();
    assertThat(c.reached(Instant.now().plusSeconds(6))).contains("DURATION");
  }

  @Test
  void noLimitsNeverReached() {
    assertThat(new ScpExitCondition(null, null, null, null).reached(Instant.now().plusSeconds(99999))).isEmpty();
  }
}
