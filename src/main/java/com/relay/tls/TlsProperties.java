package com.relay.tls;

import lombok.Data;

/** 一对 keystore + truststore 的配置（PKCS12）。 */
@Data
public class TlsProperties {
    /** 本端证书 + 私钥（server.p12 / agent.p12）。 */
    private String keyStore;
    private String keyStorePassword;
    private String keyStoreType = "PKCS12";

    /** 只包含自建 CA 证书的 truststore（truststore.p12）。 */
    private String trustStore;
    private String trustStorePassword;
    private String trustStoreType = "PKCS12";
}
