package io.dcmknife.core.net;

import io.dcmknife.core.result.ErrorCode;
import io.dcmknife.core.result.KnifeException;
import java.io.IOException;
import java.io.InputStream;
import java.net.Socket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.cert.Certificate;
import java.security.cert.CertificateException;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.stream.Stream;
import javax.net.ssl.KeyManager;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.TrustManagerFactory;
import javax.net.ssl.X509ExtendedTrustManager;
import javax.net.ssl.X509TrustManager;

/**
 * 客户端 TLS 的证书材料：信任 JDK 自带根证书和 {@code config/tls/ca/} 下的证书；有 {@code config/tls/client.p12}
 * 时作为客户端证书，密码取环境变量 {@value #PASSWORD_ENV}（未设置时为空密码）。
 */
public final class TlsMaterial {
  public static final String PASSWORD_ENV = "DCMKNIFE_TLS_PASSWORD";
  /** 启用的协议：BCP 195 推荐的 TLS 1.3 和 1.2。 */
  static final String[] PROTOCOLS = {"TLSv1.3", "TLSv1.2"};

  private final Path dir;
  private final List<X509Certificate> extraCas;
  private final KeyManager keyManager;
  private final X509TrustManager defaultTrust;

  private TlsMaterial(Path dir, List<X509Certificate> extraCas, KeyManager keyManager) {
    this.dir = dir;
    this.extraCas = List.copyOf(extraCas);
    this.keyManager = keyManager;
    this.defaultTrust = trustManager(extraCas);
  }

  /** 只信任 JDK 根证书、没有客户端证书。 */
  public static TlsMaterial jdkDefaults() {
    return new TlsMaterial(null, List.of(), null);
  }

  /**
   * 读取 {@code tlsDir}（通常为便携目录下的 {@code config/tls}）。目录不存在时与 {@link #jdkDefaults()} 相同。
   *
   * @throws KnifeException 证书或客户端证书文件无法读取时
   */
  public static TlsMaterial load(Path tlsDir) {
    return load(tlsDir, System.getenv(PASSWORD_ENV));
  }

  /** 与 {@link #load(Path)} 相同，客户端证书的密码由调用方给出（null 为空密码）。 */
  public static TlsMaterial load(Path tlsDir, String clientPassword) {
    if (tlsDir == null || !Files.isDirectory(tlsDir)) {
      return new TlsMaterial(tlsDir, List.of(), null);
    }
    return new TlsMaterial(tlsDir, readCas(tlsDir.resolve("ca")),
        readClientKey(tlsDir.resolve("client.p12"), clientPassword));
  }

  /** 证书目录，没有时为 null。 */
  public Path dir() {
    return dir;
  }

  public int extraCaCount() {
    return extraCas.size();
  }

  /** 客户端证书，没有时为 null。 */
  public KeyManager keyManager() {
    return keyManager;
  }

  /** 校验对方证书并记下对方出示的证书链的信任管理器；跳过校验时只记录。 */
  RecordingTrustManager recordingTrustManager() {
    return new RecordingTrustManager(defaultTrust);
  }

  private static List<X509Certificate> readCas(Path caDir) {
    if (!Files.isDirectory(caDir)) {
      return List.of();
    }
    List<X509Certificate> out = new ArrayList<>();
    try (Stream<Path> files = Files.list(caDir)) {
      for (Path f : files.sorted().toList()) {
        String name = f.getFileName().toString().toLowerCase(Locale.ROOT);
        if (!(name.endsWith(".pem") || name.endsWith(".crt") || name.endsWith(".cer"))) {
          continue;
        }
        try (InputStream in = Files.newInputStream(f)) {
          for (Certificate c : CertificateFactory.getInstance("X.509").generateCertificates(in)) {
            if (c instanceof X509Certificate x) {
              out.add(x);
            }
          }
        } catch (IOException | CertificateException e) {
          throw new KnifeException(ErrorCode.INVALID_ARGUMENT, "无法读取 CA 证书 " + f + "：" + e.getMessage()
              + "；请放入 PEM 或 DER 格式的证书", e);
        }
      }
    } catch (IOException e) {
      throw new KnifeException(ErrorCode.IO_ERROR, "无法读取证书目录 " + caDir + "：" + e.getMessage(), e);
    }
    return out;
  }

  private static KeyManager readClientKey(Path p12, String clientPassword) {
    if (!Files.isRegularFile(p12)) {
      return null;
    }
    char[] password = clientPassword == null ? new char[0] : clientPassword.toCharArray();
    try (InputStream in = Files.newInputStream(p12)) {
      KeyStore ks = KeyStore.getInstance("PKCS12");
      ks.load(in, password);
      KeyManagerFactory kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
      kmf.init(ks, password);
      return kmf.getKeyManagers()[0];
    } catch (IOException | GeneralSecurityException e) {
      throw new KnifeException(ErrorCode.INVALID_ARGUMENT, "无法读取客户端证书 " + p12 + "：" + e.getMessage()
          + "；请确认是 PKCS#12 文件，密码通过环境变量 " + PASSWORD_ENV + " 提供", e);
    }
  }

  /** JDK 根证书加上额外的 CA。 */
  private static X509TrustManager trustManager(List<X509Certificate> extra) {
    try {
      TrustManagerFactory jdk = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
      jdk.init((KeyStore) null);
      X509TrustManager jdkTrust = (X509TrustManager) jdk.getTrustManagers()[0];
      if (extra.isEmpty()) {
        return jdkTrust;
      }
      KeyStore ks = KeyStore.getInstance(KeyStore.getDefaultType());
      ks.load(null, null);
      int i = 0;
      for (X509Certificate c : jdkTrust.getAcceptedIssuers()) {
        ks.setCertificateEntry("jdk-" + i++, c);
      }
      for (X509Certificate c : extra) {
        ks.setCertificateEntry("extra-" + i++, c);
      }
      TrustManagerFactory tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
      tmf.init(ks);
      return (X509TrustManager) tmf.getTrustManagers()[0];
    } catch (GeneralSecurityException | IOException e) {
      throw new KnifeException(ErrorCode.INTERNAL_ERROR, "初始化 TLS 信任证书失败：" + e.getMessage(), e);
    }
  }

  /**
   * 校验服务端证书并记下对方出示的证书链。{@link #insecure(boolean)} 为 true 时只记录不校验。一个连接器同一时间只建立
   * 一个关联，状态按连接器保存即可。
   */
  static final class RecordingTrustManager extends X509ExtendedTrustManager {
    private final X509TrustManager delegate;
    private volatile boolean insecure;
    private volatile X509Certificate[] lastChain;

    RecordingTrustManager(X509TrustManager delegate) {
      this.delegate = delegate;
    }

    void insecure(boolean value) {
      insecure = value;
      lastChain = null;
    }

    boolean insecure() {
      return insecure;
    }

    /** 最近一次握手中对方出示的证书链，没有时为 null。 */
    X509Certificate[] lastChain() {
      return lastChain;
    }

    @Override
    public void checkServerTrusted(X509Certificate[] chain, String authType) throws CertificateException {
      lastChain = chain;
      if (!insecure) {
        delegate.checkServerTrusted(chain, authType);
      }
    }

    @Override
    public void checkServerTrusted(X509Certificate[] chain, String authType, Socket socket)
        throws CertificateException {
      checkServerTrusted(chain, authType);
    }

    @Override
    public void checkServerTrusted(X509Certificate[] chain, String authType, SSLEngine engine)
        throws CertificateException {
      checkServerTrusted(chain, authType);
    }

    @Override
    public void checkClientTrusted(X509Certificate[] chain, String authType) throws CertificateException {
      delegate.checkClientTrusted(chain, authType);
    }

    @Override
    public void checkClientTrusted(X509Certificate[] chain, String authType, Socket socket)
        throws CertificateException {
      checkClientTrusted(chain, authType);
    }

    @Override
    public void checkClientTrusted(X509Certificate[] chain, String authType, SSLEngine engine)
        throws CertificateException {
      checkClientTrusted(chain, authType);
    }

    @Override
    public X509Certificate[] getAcceptedIssuers() {
      return delegate.getAcceptedIssuers();
    }
  }
}
