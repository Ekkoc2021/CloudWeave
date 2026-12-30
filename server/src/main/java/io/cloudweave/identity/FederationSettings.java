package io.cloudweave.identity;

import org.springframework.boot.context.properties.ConfigurationProperties;

/** Private deployment settings. No login request may select a server, tree, key or callback URL. */
@ConfigurationProperties("cw.federation")
record FederationSettings(Oidc oidc, Ldap ldap) {
    record Oidc(
            boolean enabled,
            String issuer,
            String authorizationUri,
            String tokenUri,
            String redirectUri,
            String clientId,
            String clientSecret,
            String publicKey) {
        @Override
        public String toString() {
            return "Oidc[enabled=" + enabled + "]";
        }
    }

    record Ldap(
            boolean enabled,
            String url,
            String baseDn,
            String bindDn,
            String bindPassword,
            String loginAttribute,
            String subjectAttribute,
            String displayAttribute,
            String objectClass,
            Integer maxEntries) {
        @Override
        public String toString() {
            return "Ldap[enabled=" + enabled + "]";
        }
    }
}
