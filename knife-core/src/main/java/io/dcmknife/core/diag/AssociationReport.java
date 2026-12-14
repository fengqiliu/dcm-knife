package io.dcmknife.core.diag;

import io.dcmknife.core.result.KnifeError;
import java.time.Instant;
import java.util.List;

/** 一次关联的诊断报告：双方信息、PC 协商结果、结论、各阶段耗时和 PDU 日志。 */
public record AssociationReport(
    String id,
    Direction direction,
    Instant startedAt,
    Endpoint local,
    Endpoint remote,
    Integer proposedMaxPdu,
    Integer acceptedMaxPdu,
    String remoteImplClassUid,
    String remoteImplVersionName,
    List<PcRow> presentationContexts,
    Outcome outcome,
    KnifeError error,
    Timings timings,
    List<String> pduLog,
    TlsInfo tls) {

  public AssociationReport {
    presentationContexts = presentationContexts == null ? List.of() : List.copyOf(presentationContexts);
    pduLog = pduLog == null ? List.of() : List.copyOf(pduLog);
  }

  /** 明文关联的报告。 */
  public AssociationReport(String id, Direction direction, Instant startedAt, Endpoint local, Endpoint remote,
      Integer proposedMaxPdu, Integer acceptedMaxPdu, String remoteImplClassUid, String remoteImplVersionName,
      List<PcRow> presentationContexts, Outcome outcome, KnifeError error, Timings timings, List<String> pduLog) {
    this(id, direction, startedAt, local, remote, proposedMaxPdu, acceptedMaxPdu, remoteImplClassUid,
        remoteImplVersionName, presentationContexts, outcome, error, timings, pduLog, null);
  }

  /**
   * TLS 连接的信息；明文关联为 null。握手失败时 {@code protocol}、{@code cipherSuite} 为 null，对方出示过证书时仍记录。
   *
   * @param peerSubject 对方证书的主题，没有收到证书时为 null
   * @param peerNotAfter 对方证书的有效期止（ISO-8601）
   * @param insecure 是否跳过了证书校验
   */
  public record TlsInfo(String protocol, String cipherSuite, String peerSubject, String peerIssuer,
      String peerNotAfter, boolean insecure) {}

  public enum Direction {
    OUTBOUND,
    INBOUND
  }

  public enum Outcome {
    ESTABLISHED,
    REJECTED,
    ABORTED,
    FAILED
  }

  /** 一端的信息；host 和 port 不知道时为 null。 */
  public record Endpoint(String aet, String host, Integer port) {}

  /**
   * PC 对照表的一行。
   *
   * @param result {@code ACCEPTED}、{@code USER_REJECTION}、{@code NO_REASON}、
   *     {@code ABSTRACT_SYNTAX_NOT_SUPPORTED}、{@code TRANSFER_SYNTAX_NOT_SUPPORTED}，关联未建立时为
   *     {@code NOT_NEGOTIATED}
   * @param acceptedTs 被接受时的传输语法，否则为 null
   */
  public record PcRow(
      int pcid,
      String abstractSyntax,
      String abstractSyntaxName,
      List<String> proposedTs,
      String result,
      String acceptedTs,
      String explanationZh) {}

  /** 各阶段耗时（毫秒），没有经历的阶段为 null。 */
  public record Timings(Long connectMs, Long negotiateMs, Long operationMs, Long releaseMs, long totalMs) {}
}
