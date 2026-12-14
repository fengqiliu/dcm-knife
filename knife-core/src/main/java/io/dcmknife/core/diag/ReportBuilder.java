package io.dcmknife.core.diag;

import io.dcmknife.core.diag.AssociationReport.Direction;
import io.dcmknife.core.diag.AssociationReport.Endpoint;
import io.dcmknife.core.diag.AssociationReport.Outcome;
import io.dcmknife.core.diag.AssociationReport.PcRow;
import io.dcmknife.core.diag.AssociationReport.Timings;
import io.dcmknife.core.result.ErrorCode;
import io.dcmknife.core.result.KnifeError;
import java.net.Socket;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import org.dcm4che3.data.UID;
import org.dcm4che3.net.Association;
import org.dcm4che3.net.pdu.AAssociateAC;
import org.dcm4che3.net.pdu.AAssociateRQ;
import org.dcm4che3.net.pdu.PresentationContext;

/** 按关联的各个阶段累积信息，最后生成 {@link AssociationReport}。 */
public final class ReportBuilder {
  static final String NOT_NEGOTIATED = "NOT_NEGOTIATED";

  private final String id = UUID.randomUUID().toString();
  private final Direction direction;
  private final Instant startedAt = Instant.now();
  private final long start = System.nanoTime();
  private final Endpoint local;
  private final Endpoint remote;
  private final AAssociateRQ rq;
  private AAssociateAC ac;
  private Long connectedAt;
  private Long negotiatedAt;
  private Long operationDoneAt;
  private Long releasedAt;
  private KnifeError error;
  private Outcome failedOutcome;
  private List<String> pduLog = List.of();
  private AssociationReport.TlsInfo tls;

  private ReportBuilder(Direction direction, Endpoint local, Endpoint remote, AAssociateRQ rq) {
    this.direction = direction;
    this.local = local;
    this.remote = remote;
    this.rq = rq;
  }

  public static ReportBuilder outbound(Endpoint local, Endpoint remote, AAssociateRQ rq) {
    return new ReportBuilder(Direction.OUTBOUND, local, remote, rq);
  }

  /** 由对方发起的关联：双方信息取自 socket 和关联请求，已协商时记录 AC。 */
  public static ReportBuilder inbound(Association as) {
    Socket s = as.getSocket();
    AAssociateRQ rq = as.getAAssociateRQ();
    String localAet = rq != null ? rq.getCalledAET() : as.getLocalAET();
    String remoteAet = rq != null ? rq.getCallingAET() : as.getRemoteAET();
    var local = new Endpoint(localAet, s == null ? null : s.getLocalAddress().getHostAddress(),
        s == null ? null : s.getLocalPort());
    var remote = new Endpoint(remoteAet, s == null ? null : s.getInetAddress().getHostAddress(),
        s == null ? null : s.getPort());
    var b = new ReportBuilder(Direction.INBOUND, local, remote, rq);
    b.connected();
    if (as.getAAssociateAC() != null) {
      b.negotiated(as.getAAssociateAC());
    }
    return b;
  }

  public ReportBuilder connected() {
    connectedAt = System.nanoTime();
    return this;
  }

  public ReportBuilder negotiated(AAssociateAC ac) {
    this.ac = ac;
    negotiatedAt = System.nanoTime();
    return this;
  }

  public ReportBuilder operationDone() {
    operationDoneAt = System.nanoTime();
    return this;
  }

  public ReportBuilder released() {
    releasedAt = System.nanoTime();
    return this;
  }

  public ReportBuilder pduLog(List<String> lines) {
    pduLog = lines == null ? List.of() : List.copyOf(lines);
    return this;
  }

  /** 记录失败。被拒时 PC 表全部记为 {@code NOT_NEGOTIATED}。 */
  public ReportBuilder failed(Throwable t) {
    error = ErrorClassifier.classify(t);
    String code = error.code();
    if (code.startsWith("ASSOC_REJECTED_")) {
      failedOutcome = Outcome.REJECTED;
      ac = null;
    } else if (code.equals(ErrorCode.ASSOC_ABORTED.name())
        || code.equals(ErrorCode.PEER_CLOSED.name()) && negotiatedAt != null) {
      failedOutcome = Outcome.ABORTED;
    } else {
      failedOutcome = Outcome.FAILED;
    }
    return this;
  }

  /** 记录一个不来自异常的错误（如没有任何 PC 被接受）。 */
  public ReportBuilder failed(KnifeError e) {
    error = e;
    failedOutcome = Outcome.FAILED;
    return this;
  }

  public KnifeError error() {
    return error;
  }

  /** 记录 TLS 信息。 */
  public ReportBuilder tls(AssociationReport.TlsInfo info) {
    tls = info;
    return this;
  }

  public AssociationReport build() {
    Outcome outcome = failedOutcome != null ? failedOutcome
        : negotiatedAt != null ? Outcome.ESTABLISHED : Outcome.FAILED;
    long end = System.nanoTime();
    var timings = new Timings(
        span(start, connectedAt),
        span(connectedAt, negotiatedAt),
        span(negotiatedAt, operationDoneAt),
        span(operationDoneAt, releasedAt),
        (end - start) / 1_000_000);
    return new AssociationReport(id, direction, startedAt, local, remote,
        rq == null ? null : rq.getMaxPDULength(),
        ac == null ? null : ac.getMaxPDULength(),
        ac == null ? null : ac.getImplClassUID(),
        ac == null ? null : ac.getImplVersionName(),
        rows(), outcome, error, timings, pduLog, tls);
  }

  private List<PcRow> rows() {
    if (rq == null) {
      return List.of();
    }
    List<PcRow> rows = new ArrayList<>();
    for (PresentationContext pc : rq.getPresentationContexts()) {
      String as = pc.getAbstractSyntax();
      String name = UID.nameOf(as);
      List<String> proposed = Arrays.asList(pc.getTransferSyntaxes());
      PresentationContext acPc = ac == null ? null : ac.getPresentationContext(pc.getPCID());
      if (acPc == null) {
        String result = ac == null ? NOT_NEGOTIATED : "NO_REASON";
        rows.add(new PcRow(pc.getPCID(), as, name, proposed, result, null,
            ac == null ? "关联未建立，没有协商" : "对方没有回应这个表示上下文"));
        continue;
      }
      String result = resultName(acPc.getResult());
      String acceptedTs = acPc.isAccepted() ? acPc.getTransferSyntax() : null;
      rows.add(new PcRow(pc.getPCID(), as, name, proposed, result, acceptedTs,
          explain(result, name, acceptedTs)));
    }
    return rows;
  }

  static String resultName(int result) {
    return switch (result) {
      case PresentationContext.ACCEPTANCE -> "ACCEPTED";
      case PresentationContext.USER_REJECTION -> "USER_REJECTION";
      case PresentationContext.ABSTRACT_SYNTAX_NOT_SUPPORTED -> "ABSTRACT_SYNTAX_NOT_SUPPORTED";
      case PresentationContext.TRANSFER_SYNTAX_NOT_SUPPORTED -> "TRANSFER_SYNTAX_NOT_SUPPORTED";
      default -> "NO_REASON";
    };
  }

  private static String explain(String result, String sopName, String acceptedTs) {
    return switch (result) {
      case "ACCEPTED" -> "已接受，传输语法：" + UID.nameOf(acceptedTs);
      case "USER_REJECTION" -> "对方拒绝（用户拒绝），通常是对方没有开通该 SOP 类：" + sopName;
      case "ABSTRACT_SYNTAX_NOT_SUPPORTED" -> "对方不支持该 SOP 类：" + sopName + "，请对方开通";
      case "TRANSFER_SYNTAX_NOT_SUPPORTED" ->
          "对方支持该 SOP 类，但不接受提议的传输语法；可改用显式或隐式小端";
      default -> "对方拒绝，没有给出原因";
    };
  }

  private static Long span(Long from, Long to) {
    return from == null || to == null ? null : (to - from) / 1_000_000;
  }
}
