package io.dcmknife.core.diag;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

class PduLogCaptureTest {
  @Test
  void collectsOnlyLinesOfTheAssociation() {
    var log = LoggerFactory.getLogger("org.dcm4che3.net.Association");
    var capture = PduLogCapture.start("DCMKNIFE->PACS(");
    log.debug("{} << A-ASSOCIATE-RQ", "DCMKNIFE->PACS(12)");
    log.debug("{} << A-ASSOCIATE-RQ", "OTHER->PACS(13)");
    log.info("{} >> A-ASSOCIATE-AC", "DCMKNIFE->PACS(12)");
    var lines = capture.stop();
    assertThat(lines).hasSize(2);
    assertThat(lines.get(0)).contains("A-ASSOCIATE-RQ");
    log.debug("{} after stop", "DCMKNIFE->PACS(12)");
    assertThat(capture.stop()).hasSize(2);
  }
}
