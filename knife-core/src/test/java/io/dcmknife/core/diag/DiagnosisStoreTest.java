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
