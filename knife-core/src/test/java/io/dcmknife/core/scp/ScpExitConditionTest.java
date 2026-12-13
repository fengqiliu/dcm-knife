package io.dcmknife.core.scp;

import static org.assertj.core.api.Assertions.assertThat;

import io.dcmknife.core.event.KnifeEvent;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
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
  void activityRefreshesIdleOnly() throws Exception {
    var c = new ScpExitCondition(1, 1, Duration.ofMillis(300), null);
    Thread.sleep(200);
    c.onActivity();
    assertThat(c.reached(Instant.now().plusMillis(200))).isEmpty();
    assertThat(c.reached(Instant.now().plusMillis(400))).contains("IDLE_TIMEOUT");
  }

  @Test
  void countingTreatsCommitAndMppsEventsAsActivityAndSkipsOutboundAssociations() {
    var c = new ScpExitCondition(null, 1, Duration.ofSeconds(1), null);
    var sink = ScpRunner.counting(c, e -> {});
    Instant later = Instant.now().plusMillis(1500);
    sink.emit(KnifeEvent.of("association", Map.of("outbound", true)));
    assertThat(c.reached(Instant.now())).isEmpty();
    assertThat(c.reached(later)).contains("IDLE_TIMEOUT"); // 出站关联不刷新空闲计时
    for (String name : new String[] {"commit_request", "commit_report", "mpps_received"}) {
      var d = new ScpExitCondition(null, null, Duration.ofSeconds(1), null);
      Instant before = Instant.now().plusMillis(1100);
      try {
        Thread.sleep(150);
      } catch (InterruptedException e) {
        throw new IllegalStateException(e);
      }
      ScpRunner.counting(d, e -> {}).emit(KnifeEvent.of(name, Map.of()));
      assertThat(d.reached(before)).as(name).isEmpty();
    }
    sink.emit(KnifeEvent.of("association", Map.of()));
    assertThat(c.reached(Instant.now())).contains("MAX_ASSOCIATIONS");
  }

  @Test
  void noLimitsNeverReached() {
    assertThat(new ScpExitCondition(null, null, null, null).reached(Instant.now().plusSeconds(99999))).isEmpty();
  }
}
