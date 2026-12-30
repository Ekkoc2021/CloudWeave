package io.cloudweave.identity;

import io.cloudweave.common.Fault;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.util.*;

/**
 * Verifies identity only. The controller must resolve the exact external key and enforce local
 * status, MFA and project grants. A matching display name, e-mail or username is never a binding.
 */
@Component
public final class Federation {
    public record Subject(String provider, String subject) {}

    public record Entry(String username, String displayName, String department, String subject) {}

    private final FederationOidc oidc;
    private final FederationLdap ldap;

    Federation(FederationSettings settings, JdbcTemplate db, PlatformTransactionManager tx) {
        oidc =
                settings.oidc() != null && settings.oidc().enabled()
                        ? new FederationOidc(settings.oidc(), db, tx)
                        : null;
        ldap =
                settings.ldap() != null && settings.ldap().enabled()
                        ? new FederationLdap(settings.ldap())
                        : null;
    }

    public boolean oidcEnabled() {
        return oidc != null;
    }

    public boolean ldapEnabled() {
        return ldap != null;
    }

    public String begin(String binding) {
        if (!oidcEnabled()) throw Fault.forbidden();
        return oidc.begin(binding);
    }

    public Subject callback(String code, String state, String binding) {
        if (!oidcEnabled()) throw Fault.forbidden();
        return oidc.callback(code, state, binding);
    }

    public Subject ldap(String username, String password) {
        if (!ldapEnabled()) throw Fault.forbidden();
        return ldap.login(username, password);
    }

    public List<Entry> directory() {
        if (!ldapEnabled()) throw Fault.forbidden();
        return ldap.directory();
    }

    static URI endpoint(String value, String scheme) {
        try {
            URI uri = URI.create(value);
            if (scheme.equals(uri.getScheme())
                    && uri.getHost() != null
                    && uri.getUserInfo() == null
                    && uri.getRawQuery() == null
                    && uri.getRawFragment() == null
                    && uri.getPort() != 0
                    && uri.getPort() <= 65535) return uri;
        } catch (IllegalArgumentException | NullPointerException ignored) {
            // Never echo a partially configured endpoint or embedded credential.
        }
        throw new IllegalArgumentException("Expected a fixed " + scheme + " endpoint");
    }

    static String subject(URI domain, String id) {
        // Delimiters cannot occur in the URI. Keep opaque IDs case sensitive and issuer scoped.
        return domain.getHost().toLowerCase(Locale.ROOT) + ":" + digest(domain + "\0" + id);
    }

    static String digest(String value) {
        try {
            byte[] hash =
                    MessageDigest.getInstance("SHA-256")
                            .digest(value.getBytes(StandardCharsets.UTF_8));
            return Base64.getUrlEncoder().withoutPadding().encodeToString(hash);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    static Fault denied() {
        return new Fault(401, "FEDERATION_DENIED", "企业身份验证失败，请重新登录");
    }

    static Fault offline() {
        return new Fault(503, "FEDERATION_UNAVAILABLE", "企业身份源暂不可用，请联系管理员");
    }
}
