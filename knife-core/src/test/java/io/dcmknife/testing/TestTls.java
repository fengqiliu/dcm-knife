package io.dcmknife.testing;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import javax.net.ssl.KeyManager;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.TrustManager;
import javax.net.ssl.TrustManagerFactory;

/** 测试用的证书：用 JDK 的 keytool 生成自签名的 PKCS#12 密钥对并导出 PEM 证书。 */
public final class TestTls {
  public static final String PASSWORD = "changeit";

  private TestTls() {}

  /** 生成自签名密钥对 {@code dir/<name>.p12}，主题为 {@code CN=<cn>}。 */
  public static Path keypair(Path dir, String name, String cn) {
    Path p12 = dir.resolve(name + ".p12");
    keytool("-genkeypair", "-alias", name, "-keyalg", "RSA", "-keysize", "2048", "-validity", "3",
        "-dname", "CN=" + cn, "-ext", "SAN=ip:127.0.0.1", "-storetype", "PKCS12",
        "-keystore", p12.toString(), "-storepass", PASSWORD, "-keypass", PASSWORD);
    return p12;
  }

  /** 把 {@code p12} 中的证书导出为 PEM 文件。 */
  public static Path exportPem(Path p12, Path pem) {
    try {
      Files.createDirectories(pem.getParent());
    } catch (IOException e) {
      throw new IllegalStateException(e);
    }
    String alias = p12.getFileName().toString().replaceFirst("\\.p12$", "");
    keytool("-exportcert", "-rfc", "-alias", alias, "-keystore", p12.toString(), "-storetype", "PKCS12",
        "-storepass", PASSWORD, "-file", pem.toString());
    return pem;
  }

  public static X509Certificate certificate(Path pem) {
    try (InputStream in = Files.newInputStream(pem)) {
      return (X509Certificate) CertificateFactory.getInstance("X.509").generateCertificate(in);
    } catch (IOException | GeneralSecurityException e) {
      throw new IllegalStateException(e);
    }
  }

  static KeyManager keyManager(Path p12) throws IOException, GeneralSecurityException {
    KeyStore ks = KeyStore.getInstance("PKCS12");
    try (InputStream in = Files.newInputStream(p12)) {
      ks.load(in, PASSWORD.toCharArray());
    }
    KeyManagerFactory kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
    kmf.init(ks, PASSWORD.toCharArray());
    return kmf.getKeyManagers()[0];
  }

  /** 只信任 {@code trusted}；为 null 时信任 JDK 根证书（不要求客户端证书时不会用到）。 */
  static TrustManager trustManager(X509Certificate trusted) throws IOException, GeneralSecurityException {
    TrustManagerFactory tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
    if (trusted == null) {
      tmf.init((KeyStore) null);
    } else {
      KeyStore ks = KeyStore.getInstance(KeyStore.getDefaultType());
      ks.load(null, null);
      ks.setCertificateEntry("client", trusted);
      tmf.init(ks);
    }
    return tmf.getTrustManagers()[0];
  }

  private static void keytool(String... args) {
    List<String> cmd = new ArrayList<>();
    cmd.add(Path.of(System.getProperty("java.home"), "bin", "keytool").toString());
    cmd.addAll(List.of(args));
    try {
      Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
      String out = new String(p.getInputStream().readAllBytes());
      if (!p.waitFor(60, TimeUnit.SECONDS) || p.exitValue() != 0) {
        throw new IllegalStateException("keytool 失败：" + out);
      }
    } catch (IOException e) {
      throw new IllegalStateException(e);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException(e);
    }
  }
}
