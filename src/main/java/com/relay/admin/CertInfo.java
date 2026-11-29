package com.relay.admin;

import com.relay.tls.TlsSupport;

import java.security.cert.X509Certificate;
import java.time.Duration;
import java.time.Instant;

/** 证书摘要（管理页面展示用）。 */
public record CertInfo(String role, String source, String subject, String issuer, Instant notBefore, Instant notAfter,
                       long daysLeft, boolean ca, String fingerprint) {

    public static CertInfo of(String role, String source, X509Certificate c) {
        Instant notAfter = c.getNotAfter().toInstant();
        return new CertInfo(role, source, c.getSubjectX500Principal().getName(), c.getIssuerX500Principal().getName(),
                c.getNotBefore().toInstant(), notAfter, Duration.between(Instant.now(), notAfter).toDays(),
                TlsSupport.isCa(c), TlsSupport.fingerprint(c));
    }
}
