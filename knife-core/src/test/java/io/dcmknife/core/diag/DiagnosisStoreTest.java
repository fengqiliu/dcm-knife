package io.dcmknife.core.diag;

import static org.assertj.core.api.Assertions.assertThat;

import io.dcmknife.core.config.AppPaths;
import java.nio.file.Files;
import java.nio.file.Path;
import org.dcm4che3.net.pdu.AAssociateRQ;
import org.dcm4che3.net.pdu.PresentationContext;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class DiagnosisStoreTest {
  @Test
  void historySortsFiltersAndSkipsDamagedReports(@TempDir Path t) throws Exception {
    var store = new DiagnosisStore(AppPaths.resolve(t, null));
    var day = java.time.LocalDate.of(2026, 12, 12);
    var midnight = day.atStartOfDay(java.time.ZoneId.systemDefault()).toInstant();
    var local = new AssociationReport.Endpoint("LOCAL", null, null);
    var remote = new AssociationReport.Endpoint("CT01", "127.0.0.1", 104);
    var timing = new AssociationReport.Timings(null, null, null, null, 7);
    for (int i = 0; i < 3; i++) {
      var report = new AssociationReport("abcdef0" + i, AssociationReport.Direction.INBOUND,
          midnight.plusSeconds(i - 1), local, remote, null, null, null, null, null,
          AssociationReport.Outcome.REJECTED, null, timing, null);
      Path path = store.save(report);
      Files.writeString(path.resolveSibling("111111-aaaaaaaa.json"), "broken");
      Files.writeString(path.resolveSibling("ignored.json.part"), "{}");
    }
    var filter = new DiagnosisStore.Filter(day, day, "ct0", AssociationReport.Direction.INBOUND,
        AssociationReport.Outcome.REJECTED);
    var first = store.history(filter, 1, 1);
    assertThat(first.total()).isEqualTo(2);
    assertThat(first.skipped()).isEqualTo(2);
    assertThat(store.detail(first.items().getFirst().key()).id()).isEqualTo("abcdef02");
    assertThat(store.history(filter, 2, 1).items().getFirst().startedAt()).isEqualTo(midnight);
    assertThat(store.history(filter, Integer.MAX_VALUE, 100).items()).isEmpty();
    assertThat(store.history(new DiagnosisStore.Filter(null, null, "local", null, null), 1, 10).total())
        .isEqualTo(3);
  }

  @Test
  void storeWritesDatedJson(@TempDir Path t) throws Exception {
    var paths = AppPaths.resolve(t.resolve("影像 home"), null);
    var rq = new AAssociateRQ();
    rq.setCallingAET("DCMKNIFE");
    rq.setCalledAET("PACS");
    rq.addPresentationContext(new PresentationContext(1, "1.2.840.10008.1.1", "1.2.840.10008.1.2"));
    var report = ReportBuilder.outbound(new AssociationReport.Endpoint("DCMKNIFE", null, null),
        new AssociationReport.Endpoint("PACS", "127.0.0.1", 104), rq).build();
    Path path = new DiagnosisStore(paths).save(report);
    assertThat(path).startsWith(paths.diagnosis());
    assertThat(path.getParent().getFileName().toString()).matches("\\d{8}");
    assertThat(path.getFileName().toString()).matches("\\d{6}-" + report.id().substring(0, 8) + "\\.json");
    String json = Files.readString(path);
    assertThat(json).contains("\"remote\"").contains("PACS").contains("\"startedAt\"");
  }
}
