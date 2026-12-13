package io.dcmknife.core.qr;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.dcmknife.core.config.AppPaths;
import io.dcmknife.core.config.Node;
import io.dcmknife.core.config.NodeStore;
import org.dcm4che3.net.Status;
import org.dcm4che3.net.service.DicomServiceException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class MoveDestinationsTest {
  @TempDir java.nio.file.Path home;
  NodeStore nodes;
  MoveDestinations destinations;

  @BeforeEach
  void setUp() {
    nodes = new NodeStore(AppPaths.resolve(home, null));
    destinations = new MoveDestinations(nodes);
  }

  @Test
  void resolvesByAetIgnoringPadding() throws Exception {
    nodes.add(new Node("ws", "WS1", "10.0.0.5", 104, false, null, null), false);
    assertThat(destinations.resolve("WS1 ").host()).isEqualTo("10.0.0.5");
  }

  @Test
  void picksUpNodesAddedLater() throws Exception {
    assertThatThrownBy(() -> destinations.resolve("WS1")).isInstanceOf(DicomServiceException.class);
    nodes.add(new Node("ws", "WS1", "10.0.0.5", 104, false, null, null), false);
    assertThat(destinations.resolve("WS1").port()).isEqualTo(104);
  }

  @Test
  void unknownAet() {
    assertThatThrownBy(() -> destinations.resolve("NOPE"))
        .isInstanceOfSatisfying(DicomServiceException.class, e -> {
          assertThat(e.getStatus()).isEqualTo(Status.MoveDestinationUnknown);
          assertThat(e.getMessage()).contains("NOPE").contains("节点");
        });
  }

  @Test
  void productionNodeRefused() {
    nodes.add(new Node("prod", "PACS", "10.0.0.9", 104, true, null, null), false);
    assertThatThrownBy(() -> destinations.resolve("PACS"))
        .isInstanceOfSatisfying(DicomServiceException.class, e -> {
          assertThat(e.getStatus()).isEqualTo(Status.MoveDestinationUnknown);
          assertThat(e.getMessage()).contains("生产");
        });
  }

  @Test
  void nonProductionEntryAtProductionAddressRefused() {
    nodes.add(new Node("prod", "PACS", "10.0.0.9", 104, true, null, null), false);
    nodes.add(new Node("alias", "WS", "10.0.0.9", 104, false, null, null), false);
    assertThatThrownBy(() -> destinations.resolve("WS"))
        .isInstanceOfSatisfying(DicomServiceException.class, e -> {
          assertThat(e.getStatus()).isEqualTo(Status.MoveDestinationUnknown);
          assertThat(e.getMessage()).contains("生产").contains("10.0.0.9:104");
        });
  }

  @ParameterizedTest
  @ValueSource(strings = {"127.000.000.001", "127.1", "2130706433", "127.0.0.1.", "LOCALHOST"})
  void alternativeSpellingOfProductionAddressRefused(String host) {
    nodes.add(new Node("prod", "PACS", host.equals("LOCALHOST") ? "localhost" : "127.0.0.1", 11112, true, null, null),
        false);
    nodes.add(new Node("alias", "WS", host, 11112, false, null, null), false);
    assertThatThrownBy(() -> destinations.resolve("WS"))
        .isInstanceOfSatisfying(DicomServiceException.class, e -> assertThat(e.getMessage()).contains("生产"));
  }

  @Test
  void sameHostOtherPortIsNotProduction() throws Exception {
    nodes.add(new Node("prod", "PACS", "10.0.0.9", 104, true, null, null), false);
    nodes.add(new Node("ws", "WS", "10.0.0.9", 11112, false, null, null), false);
    assertThat(destinations.resolve("WS").port()).isEqualTo(11112);
  }

  @Test
  void conflictingAddressesRefused() {
    nodes.add(new Node("a", "WS", "10.0.0.1", 104, false, null, null), false);
    nodes.add(new Node("b", "WS", "10.0.0.2", 104, false, null, null), false);
    assertThatThrownBy(() -> destinations.resolve("WS"))
        .isInstanceOfSatisfying(DicomServiceException.class, e -> assertThat(e.getMessage()).contains("冲突"));
  }

  @Test
  void sameAddressTwiceIsFine() throws Exception {
    nodes.add(new Node("a", "WS", "10.0.0.1", 104, false, null, null), false);
    nodes.add(new Node("b", "WS", "10.0.0.1", 104, false, null, null), false);
    assertThat(destinations.resolve("WS").host()).isEqualTo("10.0.0.1");
  }
}
