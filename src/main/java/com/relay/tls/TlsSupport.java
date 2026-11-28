package com.relay.tls;

import io.netty.handler.ssl.SslHandler;
import lombok.extern.slf4j.Slf4j;
import reactor.netty.Connection;
import reactor.netty.NettyInbound;

import javax.naming.InvalidNameException;
import javax.naming.ldap.LdapName;
import javax.naming.ldap.Rdn;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLPeerUnverifiedException;
import javax.net.ssl.TrustManagerFactory;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.security.MessageDigest;
import java.security.cert.Certificate;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

@Slf4j
public final class TlsSupport {

    /** 证书剩余有效期少于这个值时打 WARN 日志。 */
    public static final Duration EXPIRY_WARNING = Duration.ofDays(30);

    private TlsSupport() {
    }

    public static KeyStore load(String path, String password, String type) {
        try {
            KeyStore ks = KeyStore.getInstance(type);
            if (path == null || path.isBlank()) {
                // macOS 的 KeychainStore 等不需要文件
                ks.load(null, password == null ? null : password.toCharArray());
                return ks;
            }
            try (InputStream in = Files.newInputStream(Path.of(path))) {
                ks.load(in, password == null ? null : password.toCharArray());
            }
            return ks;
        } catch (Exception e) {
            throw new IllegalStateException("cannot load " + type + " keystore '" + path + "': " + e.getMessage(), e);
        }
    }

    public static KeyManagerFactory keyManagers(TlsProperties t, String label) {
        require(t.getKeyStore(), label + ".key-store");
        try {
            KeyStore ks = load(t.getKeyStore(), t.getKeyStorePassword(), t.getKeyStoreType());
            logExpiry(ks, label + " key-store");
            KeyManagerFactory kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
            kmf.init(ks, t.getKeyStorePassword() == null ? null : t.getKeyStorePassword().toCharArray());
            return kmf;
        } catch (IllegalStateException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalStateException("cannot init key managers for " + label + ": " + e.getMessage(), e);
        }
    }

    public static TrustManagerFactory trustManagers(String path, String password, String type, String label) {
        try {
            KeyStore ts = load(path, password, type);
            // 只列出小的 truststore（relay 自建 CA、公司根证书），整份 cacerts 就不刷屏了
            if (!"KeychainStore".equalsIgnoreCase(type) && ts.size() <= 10) {
                logExpiry(ts, label + " trust-store");
            }
            TrustManagerFactory tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
            tmf.init(ts);
            return tmf;
        } catch (IllegalStateException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalStateException("cannot init trust managers for " + label + ": " + e.getMessage(), e);
        }
    }

    public static TrustManagerFactory trustManagers(TlsProperties t, String label) {
        require(t.getTrustStore(), label + ".trust-store");
        return trustManagers(t.getTrustStore(), t.getTrustStorePassword(), t.getTrustStoreType(), label);
    }

    /** 从 TLS 连接里取出对端证书（握手已完成后调用）。 */
    public static X509Certificate peerCertificate(NettyInbound inbound) {
        List<X509Certificate> chain = peerCertificateChain(inbound);
        return chain.isEmpty() ? null : chain.getFirst();
    }

    /** 对端出示的完整证书链：[0] 是对端证书，后面是 CA。 */
    public static List<X509Certificate> peerCertificateChain(NettyInbound inbound) {
        AtomicReference<List<X509Certificate>> ref = new AtomicReference<>(List.of());
        inbound.withConnection((Connection c) -> {
            SslHandler ssl = c.channel().pipeline().get(SslHandler.class);
            if (ssl == null) {
                return;
            }
            try {
                List<X509Certificate> out = new ArrayList<>();
                for (Certificate cert : ssl.engine().getSession().getPeerCertificates()) {
                    if (cert instanceof X509Certificate x) {
                        out.add(x);
                    }
                }
                ref.set(List.copyOf(out));
            } catch (SSLPeerUnverifiedException ignored) {
                // 没有对端证书
            }
        });
        return ref.get();
    }

    /** keystore 里所有证书（含证书链和受信任证书条目），按出现顺序。 */
    public static List<X509Certificate> certificates(KeyStore ks) {
        List<X509Certificate> out = new ArrayList<>();
        try {
            for (String alias : Collections.list(ks.aliases())) {
                Certificate[] chain = ks.getCertificateChain(alias);
                if (chain != null) {
                    for (Certificate c : chain) {
                        if (c instanceof X509Certificate x) {
                            out.add(x);
                        }
                    }
                } else if (ks.getCertificate(alias) instanceof X509Certificate x) {
                    out.add(x);
                }
            }
        } catch (Exception e) {
            log.warn("cannot read certificates from keystore: {}", e.toString());
        }
        return out;
    }

    /** JDK 默认信任库：和 JSSE 默认 TrustManager 的查找顺序一致。 */
    public record TrustSource(String description, KeyStore store) {
    }

    /**
     * 按 JSSE 的规则找到 JDK 默认信任库：-Djavax.net.ssl.trustStore 指定的文件，
     * 否则 $JAVA_HOME/lib/security/jssecacerts（存在时），否则 $JAVA_HOME/lib/security/cacerts。
     */
    public static TrustSource jvmDefaultTrust() {
        String prop = System.getProperty("javax.net.ssl.trustStore");
        Path file;
        if (prop != null && !prop.isBlank() && !"NONE".equals(prop)) {
            file = Path.of(prop);
        } else {
            Path sec = Path.of(System.getProperty("java.home"), "lib", "security");
            file = Files.exists(sec.resolve("jssecacerts")) ? sec.resolve("jssecacerts") : sec.resolve("cacerts");
        }
        String type = System.getProperty("javax.net.ssl.trustStoreType", KeyStore.getDefaultType());
        String password = System.getProperty("javax.net.ssl.trustStorePassword");
        KeyStore ks;
        try {
            ks = load(file.toString(), password == null ? "changeit" : password, type);
        } catch (IllegalStateException e) {
            ks = load(file.toString(), null, type);   // 不校验完整性，只读证书
        }
        int size;
        try {
            size = ks.size();
        } catch (Exception e) {
            size = -1;
        }
        return new TrustSource(file.toAbsolutePath() + " (" + size + " certificates)", ks);
    }

    public static boolean isCa(X509Certificate cert) {
        return cert.getBasicConstraints() >= 0;
    }

    public static String fingerprint(X509Certificate cert) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(cert.getEncoded()));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    public static String commonName(X509Certificate cert) {
        if (cert == null) {
            return null;
        }
        try {
            for (Rdn rdn : new LdapName(cert.getSubjectX500Principal().getName()).getRdns()) {
                if ("CN".equalsIgnoreCase(rdn.getType())) {
                    return String.valueOf(rdn.getValue());
                }
            }
        } catch (InvalidNameException ignored) {
            // fall through
        }
        return null;
    }

    public static void warnIfExpiringSoon(X509Certificate cert, String label) {
        if (cert == null) {
            return;
        }
        Duration left = Duration.between(Instant.now(), cert.getNotAfter().toInstant());
        if (left.isNegative()) {
            log.error("{} certificate '{}' EXPIRED at {}", label, cert.getSubjectX500Principal().getName(), cert.getNotAfter());
        } else if (left.compareTo(EXPIRY_WARNING) < 0) {
            log.warn("{} certificate '{}' expires in {} days ({}), please renew", label,
                    cert.getSubjectX500Principal().getName(), left.toDays(), cert.getNotAfter());
        }
    }

    /** 启动时打印 keystore / truststore 里每张证书（包括证书链上的 CA）的有效期。 */
    private static void logExpiry(KeyStore ks, String label) {
        for (X509Certificate x : certificates(ks)) {
            String kind = isCa(x) ? "CA" : "certificate";
            log.info("{} {}: '{}' valid until {}", label, kind, x.getSubjectX500Principal().getName(), x.getNotAfter());
            warnIfExpiringSoon(x, isCa(x) ? label + " CA" : label);
        }
    }

    private static void require(String value, String name) {
        if (value == null || value.isBlank()) {
            throw new IllegalStateException("missing required config: " + name);
        }
    }
}
