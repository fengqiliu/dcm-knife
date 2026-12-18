package io.dcmknife.core.scu;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.dcmknife.core.config.Node;
import io.dcmknife.core.diag.StatusInfo.Category;
import io.dcmknife.core.dicom.TagPath;
import io.dcmknife.core.event.KnifeEvent;
import io.dcmknife.core.net.ScuConnector;
import io.dcmknife.core.net.StorageSopClasses;
import io.dcmknife.core.net.Timeouts;
import io.dcmknife.core.result.ErrorCode;
import io.dcmknife.core.scp.StorageScp;
import io.dcmknife.core.scp.StorageScpOptions;
import io.dcmknife.testing.TestDicom;
import io.dcmknife.testing.TestRetrieveScp;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import org.dcm4che3.data.Tag;
import org.dcm4che3.data.UID;
import org.dcm4che3.data.VR;
import org.dcm4che3.data.Attributes;
import org.dcm4che3.net.Association;
import org.dcm4che3.net.pdu.PresentationContext;
import org.dcm4che3.net.service.BasicCGetSCP;
import org.dcm4che3.net.service.RetrieveTask;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class RetrieveServiceIT {
  static final String PRIVATE_SOP_CLASS = "1.2.826.0.1.3680043.10.1234.999.1";

  @TempDir Path t;
  private final List<AutoCloseable> closeables = new ArrayList<>();
  private final List<KnifeEvent> events = new CopyOnWriteArrayList<>();

  @AfterEach
  void cleanup() throws Exception {
    for (AutoCloseable c : closeables) {
      c.close();
    }
  }

  private static ScuConnector connector() {
    return new ScuConnector("DCMKNIFE", Timeouts.defaults(), false, null);
  }

  private static Node node(int port) {
    return new Node(null, "PACS", "127.0.0.1", port, false, null, null);
  }

  private List<Path> files(int n) {
    return IntStream.range(0, n)
        .mapToObj(i -> TestDicom.ct().patient("张三", "P1").study("1.2.3.4").write(t.resolve("src/f" + i + ".dcm")))
        .toList();
  }

  private TestRetrieveScp pacs(List<Path> files, Map<String, Node> destinations) {
    var scp = TestRetrieveScp.start("PACS", files, destinations);
    closeables.add(scp::close);
    return scp;
  }

  static RetrieveRequest request(Node node, String dest, Path out, String confirm, List<String> extra) {
    return new RetrieveRequest(node, Level.STUDY, Map.of(TagPath.parse("StudyInstanceUID"), "1.2.3.4"), dest, out,
        confirm, extra);
  }

  private static long count(Path dir) throws IOException {
    try (Stream<Path> s = Files.walk(dir)) {
      return s.filter(p -> p.toString().endsWith(".dcm")).count();
    }
  }

  @Test
  void moveToOurStorageScp() throws Exception {
    var dest = new StorageScp(new StorageScpOptions("DEST", "127.0.0.1", 0, t.resolve("recv"), Set.of(), Set.of(),
        Set.of(), null), e -> { }, null);
    dest.start();
    closeables.add(dest::stop);
    var scp = pacs(files(3), Map.of("DEST", new Node(null, "DEST", "127.0.0.1", dest.port(), false, null, null)));
    try (var c = connector()) {
      var r = new RetrieveService().move(c, request(node(scp.port()), "DEST", null, null, List.of()));
      assertThat(r.error()).isNull();
      assertThat(r.completed()).isEqualTo(3);
      assertThat(r.failed()).isZero();
      assertThat(r.remaining()).isZero();
      assertThat(r.finalStatus().category()).isEqualTo(Category.SUCCESS);
      assertThat(r.storedFiles()).isEmpty();
      assertThat(r.report().outcome().name()).isEqualTo("ESTABLISHED");
    }
    assertThat(count(t.resolve("recv"))).isEqualTo(3);
  }

  @Test
  void moveUnknownDestinationExplained() {
    var scp = pacs(files(1), Map.of());
    try (var c = connector()) {
      var r = new RetrieveService().move(c, request(node(scp.port()), "NOPE", null, null, List.of()));
      assertThat(r.finalStatus().hex()).isEqualTo("0xA801");
      assertThat(r.finalStatus().messageZh()).contains("目标 AE");
      assertThat(r.completed()).isZero();
      assertThat(r.error().code()).isEqualTo("DIMSE_FAILURE");
      assertThat(r.error().hint()).contains("目标 AE");
    }
  }

  @Test
  void getReceivesOnSameAssociation() throws Exception {
    var scp = pacs(files(3), Map.of());
    Path out = t.resolve("out");
    try (var c = connector()) {
      var r = new RetrieveService().get(c, request(node(scp.port()), null, out, null, List.of()), events::add);
      assertThat(r.error()).isNull();
      assertThat(r.completed()).isEqualTo(3);
      assertThat(r.failed()).isZero();
      assertThat(r.storedFiles()).hasSize(3).allSatisfy(f -> {
        assertThat(Path.of(f)).startsWith(out);
        assertThat(Files.exists(Path.of(f))).isTrue();
      });
      assertThat(r.storedFiles().getFirst()).contains("P1");
    }
    assertThat(count(out)).isEqualTo(3);
    var stored = events.stream().filter(e -> e.event().equals("file_stored")).toList();
    assertThat(stored).hasSize(3);
    assertThat(stored.getFirst().data()).containsKeys("path", "sopClassUid", "sopInstanceUid", "transferSyntaxUid",
        "callingAet", "patientId", "duplicate");
    assertThat(stored.getFirst().data()).containsEntry("sopClassUid", UID.CTImageStorage)
        .containsEntry("duplicate", false);
  }

  @Test
  void getWithUnlistedSopClassFailsSubOp() throws Exception {
    Path file = TestDicom.ct().patient("张三", "P1").study("1.2.3.4").set(Tag.SOPClassUID, VR.UI, PRIVATE_SOP_CLASS)
        .write(t.resolve("src/private.dcm"));
    var scp = pacs(List.of(file), Map.of());
    Path out = t.resolve("out");
    try (var c = connector()) {
      var r = new RetrieveService().get(c, request(node(scp.port()), null, out, null, List.of()), events::add);
      assertThat(r.failed()).isEqualTo(1);
      assertThat(r.completed()).isZero();
      assertThat(r.storedFiles()).isEmpty();
      assertThat(r.failedSopInstanceUids()).hasSize(1);
      assertThat(r.finalStatus().category()).isNotEqualTo(Category.SUCCESS);
    }
    assertThat(Files.exists(out) ? count(out) : 0).isZero();
  }

  @Test
  void getWithExtraSopClassSucceeds() throws Exception {
    Path file = TestDicom.ct().patient("张三", "P1").study("1.2.3.4").set(Tag.SOPClassUID, VR.UI, PRIVATE_SOP_CLASS)
        .write(t.resolve("src/private.dcm"));
    var scp = pacs(List.of(file), Map.of());
    Path out = t.resolve("out");
    try (var c = connector()) {
      var r = new RetrieveService().get(c,
          request(node(scp.port()), null, out, null, List.of(PRIVATE_SOP_CLASS)), events::add);
      assertThat(r.error()).isNull();
      assertThat(r.completed()).isEqualTo(1);
      assertThat(r.storedFiles()).hasSize(1);
    }
  }

  @Test
  void moveToProductionNeedsConfirm() {
    var prod = new Node("prod-pacs", "PACS", "127.0.0.1", 1, true, null, null);
    try (var c = connector()) {
      var service = new RetrieveService();
      assertThatThrownBy(() -> service.move(c, request(prod, "DEST", null, null, List.of())))
          .extracting("code").isEqualTo(ErrorCode.CONFIRMATION_REQUIRED);
      assertThatThrownBy(() -> service.move(c, request(prod, "DEST", null, "other", List.of())))
          .extracting("code").isEqualTo(ErrorCode.PRODUCTION_CONFIRMATION_MISMATCH);
    }
  }

  @Test
  void moveToProductionWithConfirmGoesThrough() {
    var dest = new StorageScp(new StorageScpOptions("DEST", "127.0.0.1", 0, t.resolve("recv"), Set.of(), Set.of(),
        Set.of(), null), e -> { }, null);
    dest.start();
    closeables.add(dest::stop);
    var scp = pacs(files(1), Map.of("DEST", new Node(null, "DEST", "127.0.0.1", dest.port(), false, null, null)));
    var prod = new Node("prod-pacs", "PACS", "127.0.0.1", scp.port(), true, null, null);
    try (var c = connector()) {
      var r = new RetrieveService().move(c, request(prod, "DEST", null, "prod-pacs", List.of()));
      assertThat(r.completed()).isEqualTo(1);
    }
  }

  @Test
  void invalidRequestsAreRejectedBeforeConnecting() {
    var n = node(1);
    try (var c = connector()) {
      var service = new RetrieveService();
      var patient = new RetrieveRequest(n, Level.PATIENT, Map.of(), "DEST", null, null, List.of());
      assertThatThrownBy(() -> service.move(c, patient)).extracting("code").isEqualTo(ErrorCode.INVALID_ARGUMENT);
      assertThatThrownBy(() -> service.move(c, request(n, null, null, null, List.of())))
          .extracting("code").isEqualTo(ErrorCode.INVALID_ARGUMENT);
      assertThatThrownBy(() -> service.get(c, request(n, null, t, null, List.of("not-a-uid")), events::add))
          .extracting("code").isEqualTo(ErrorCode.INVALID_ARGUMENT);
      // 1 个 GET PC + 默认存储 PC + 额外 SOP 类 超过 128 个
      List<String> many = IntStream.range(0, 128).mapToObj(i -> "1.2.3." + i).toList();
      assertThatThrownBy(() -> service.get(c, request(n, null, t, null, many), events::add))
          .extracting("code").isEqualTo(ErrorCode.INVALID_ARGUMENT);
    }
  }

  @Test
  void defaultStorageSopClassesProposeScpRoleAndTransferSyntaxes() {
    assertThat(StorageSopClasses.DEFAULT).contains(UID.CTImageStorage, UID.MRImageStorage,
        UID.EncapsulatedPDFStorage, UID.VLPhotographicImageStorage);
    assertThat(StorageSopClasses.DEFAULT).doesNotHaveDuplicates();
    assertThat(StorageSopClasses.TRANSFER_SYNTAXES).containsExactly(UID.ExplicitVRLittleEndian,
        UID.ImplicitVRLittleEndian, UID.JPEGBaseline8Bit, UID.JPEGLosslessSV1, UID.JPEG2000Lossless, UID.JPEG2000,
        UID.JPEGLSLossless, UID.RLELossless, UID.JPEGXLLossless);
    var rq = new org.dcm4che3.net.pdu.AAssociateRQ();
    StorageSopClasses.addTo(rq, List.of());
    assertThat(rq.getNumberOfPresentationContexts()).isEqualTo(StorageSopClasses.DEFAULT.size());
    var rs = rq.getRoleSelectionFor(UID.CTImageStorage);
    assertThat(rs.isSCU()).isFalse();
    assertThat(rs.isSCP()).isTrue();
  }

  @Test
  void retrieveStatusB000MeansSubOperationFailures() {
    var s = RetrieveService.explain(0xB000);
    assertThat(s.hex()).isEqualTo("0xB000");
    assertThat(s.category()).isEqualTo(Category.WARNING);
    assertThat(s.messageZh()).contains("子操作").doesNotContain("数据元素");
    assertThat(RetrieveService.explain(0xA801).messageZh()).contains("目标 AE");
  }

  @Test
  @Timeout(10)
  void peerAbortDoesNotReportSuccess() throws Exception {
    checkMissingFinalResponse(true);
  }

  @Test
  @Timeout(10)
  void silentPeerHitsRetrieveTimeout() throws Exception {
    checkMissingFinalResponse(false);
  }

  private void checkMissingFinalResponse(boolean abort) throws Exception {
    var received = new java.util.concurrent.CountDownLatch(1);
    var peer = new BasicCGetSCP(UID.StudyRootQueryRetrieveInformationModelGet) {
      @Override
      protected RetrieveTask calculateMatches(Association as, PresentationContext pc, Attributes rq, Attributes keys) {
        return new RetrieveTask() {
          public void onCancelRQ(Association association) {}

          public void run() {
            received.countDown();
            if (abort) as.abort();
          }
        };
      }
    };
    var timeouts = new Timeouts(2000, 2000, 2000, 500, 1000);
    try (var scp = io.dcmknife.testing.TestScp.start("PACS").withService(peer);
        var connector = new ScuConnector("DCMKNIFE", timeouts, false, null)) {
      var result = new RetrieveService().get(connector,
          request(node(scp.port()), null, t.resolve("out"), null, List.of()), events::add);
      assertThat(received.getCount()).isZero();
      assertThat(result.finalStatus()).isNull();
      assertThat(result.error()).isNotNull();
      assertThat(result.report().error()).isNotNull();
      assertThat(result.storedFiles()).isEmpty();
    }
  }

  @Test
  void connectionFailureIsReportedNotThrown() {
    try (var c = connector()) {
      var r = new RetrieveService().get(c, request(node(io.dcmknife.testing.TestScp.freePort()), null,
          t.resolve("out"), null, List.of()), events::add);
      assertThat(r.error()).isNotNull();
      assertThat(r.finalStatus()).isNull();
      assertThat(r.report()).isNotNull();
    }
  }
}
