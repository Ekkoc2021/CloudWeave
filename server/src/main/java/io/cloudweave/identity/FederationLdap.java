package io.cloudweave.identity;

import io.cloudweave.common.Fault;

import java.net.URI;
import java.util.*;

import javax.naming.*;
import javax.naming.directory.*;
import javax.naming.ldap.*;

/** Search with a read-only identity, then require a second bind with the exact returned DN. */
final class FederationLdap {
    @FunctionalInterface
    interface Binder {
        DirContext open(String url, String dn, String password) throws NamingException;
    }

    private final FederationSettings.Ldap config;
    private final Binder binder;
    private final URI server;
    private final LdapName base;
    private final String login, subject, display, objectClass;
    private final int maxEntries;

    FederationLdap(FederationSettings.Ldap config) {
        this(config, FederationLdap::bind);
    }

    FederationLdap(FederationSettings.Ldap config, Binder binder) {
        this.config = config;
        this.binder = binder;
        server = Federation.endpoint(config.url(), "ldaps");
        if (!(server.getPath().isEmpty() || server.getPath().equals("/"))
                || config.bindDn() == null
                || config.bindDn().isBlank()
                || config.bindPassword() == null
                || config.bindPassword().isBlank()
                || config.baseDn() == null
                || config.baseDn().isBlank()
                || Boolean.getBoolean("com.sun.jndi.ldap.object.disableEndpointIdentification"))
            throw new IllegalArgumentException(
                    "LDAP requires LDAPS, base DN and read-only bind identity");
        try {
            base = new LdapName(config.baseDn());
        } catch (InvalidNameException e) {
            throw new IllegalArgumentException("Invalid LDAP base DN");
        }
        login = attribute(config.loginAttribute(), "uid");
        subject = attribute(config.subjectAttribute(), "entryUUID");
        display = attribute(config.displayAttribute(), "displayName");
        objectClass = attribute(config.objectClass(), "person");
        maxEntries = config.maxEntries() == null ? 500 : config.maxEntries();
        if (maxEntries < 1 || maxEntries > 1000 || subject.equalsIgnoreCase(login))
            throw new IllegalArgumentException(
                    "Require a stable directory ID and 1 to 1000 entries");
    }

    Federation.Subject login(String username, String password) {
        if (!loginName(username)
                || password == null
                || password.isBlank()
                || password.length() > 1024
                || password.indexOf('\0') >= 0) throw Federation.denied();
        var rows = search(username);
        if (rows.size() != 1) throw Federation.denied();
        var match = rows.getFirst();
        try {
            DirContext user = binder.open(config.url(), match.dn(), password);
            try {
                // A recycled DN between search and bind must not inherit the prior account.
                var attrs = user.getAttributes(new LdapName(match.dn()), new String[] {subject});
                String id = value(attrs, subject);
                if (id == null || !match.entry().subject().equals(subjectId(id)))
                    throw Federation.denied();
                return new Federation.Subject("LDAP", match.entry().subject());
            } finally {
                user.close();
            }
        } catch (AuthenticationException invalid) {
            throw Federation.denied();
        } catch (NamingException unavailable) {
            throw Federation.offline();
        }
    }

    List<Federation.Entry> directory() {
        return search(null).stream()
                .map(Row::entry)
                .sorted(Comparator.comparing(Federation.Entry::username))
                .toList();
    }

    private record Row(String dn, Federation.Entry entry) {}

    private List<Row> search(String username) {
        try {
            DirContext reader = binder.open(config.url(), config.bindDn(), config.bindPassword());
            try {
                boolean sync = username == null;
                int limit = sync ? maxEntries : 1;
                var controls =
                        new SearchControls(
                                SearchControls.SUBTREE_SCOPE,
                                limit + 1,
                                5000,
                                new String[] {login, subject, display},
                                false,
                                false);
                String filter =
                        "(&(objectClass="
                                + objectClass
                                + ")("
                                + login
                                + "="
                                + (sync ? "*" : "{0}")
                                + "))";
                var results =
                        reader.search(
                                base,
                                filter,
                                sync ? new Object[0] : new Object[] {username},
                                controls);
                try {
                    return collect(results, limit, sync);
                } finally {
                    results.close();
                }
            } finally {
                reader.close();
            }
        } catch (SizeLimitExceededException e) {
            throw username == null ? invalidDirectory() : Federation.denied();
        } catch (NamingException unavailable) {
            throw Federation.offline();
        }
    }

    // Never return a truncated snapshot or silently select the first matching account.
    private List<Row> collect(NamingEnumeration<SearchResult> results, int limit, boolean sync)
            throws NamingException {
        List<Row> rows = new ArrayList<>();
        Set<String> names = new HashSet<>(), ids = new HashSet<>();
        while (results.hasMore()) {
            if (rows.size() >= limit) throw sync ? invalidDirectory() : Federation.denied();
            var item = results.next();
            var name = new LdapName(item.getNameInNamespace());
            if (!name.startsWith(base)) throw invalidDirectory();
            var entry = entry(item.getAttributes(), name);
            if (!names.add(entry.username().toLowerCase(Locale.ROOT)) || !ids.add(entry.subject()))
                throw invalidDirectory();
            rows.add(new Row(name.toString(), entry));
        }
        return rows;
    }

    private Federation.Entry entry(Attributes attrs, LdapName name) throws NamingException {
        String username = value(attrs, login);
        String id = value(attrs, subject);
        if (!loginName(username) || id == null || id.isBlank() || id.length() > 512)
            throw invalidDirectory();
        String title = value(attrs, display);
        if (title == null || title.isBlank()) title = username;
        var hierarchy = new ArrayList<String>();
        for (Rdn part : name.getRdns()) {
            if (!part.getType().equalsIgnoreCase("ou")) continue;
            String segment = part.getValue().toString().strip();
            if (segment.isEmpty()
                    || segment.contains("/")
                    || segment.equals(".")
                    || segment.equals("..")) throw invalidDirectory();
            hierarchy.add(segment);
        }
        var department = hierarchy.isEmpty() ? "未分组" : String.join("/", hierarchy);
        if (title.length() > 128
                || department.length() > 256
                || title.chars().anyMatch(Character::isISOControl)
                || department.chars().anyMatch(Character::isISOControl)) throw invalidDirectory();
        return new Federation.Entry(username, title, department, subjectId(id));
    }

    private String subjectId(String id) {
        return Federation.subject(server, subject.toLowerCase(Locale.ROOT) + "\0" + id);
    }

    private static String value(Attributes attrs, String key) throws NamingException {
        var attr = attrs.get(key);
        if (attr == null) return null;
        if (attr.size() != 1) throw invalidDirectory();
        Object value = attr.get();
        if (value instanceof byte[] bytes) return Base64.getEncoder().encodeToString(bytes);
        return value.toString();
    }

    private static Fault invalidDirectory() {
        return Fault.invalid("目录超出范围、用户重复或属性不可用，未应用不完整快照");
    }

    private static boolean loginName(String username) {
        return username != null && username.matches("[A-Za-z0-9][A-Za-z0-9._@-]{0,127}");
    }

    private static String attribute(String configured, String fallback) {
        if (configured == null) return fallback;
        if (!configured.matches("[A-Za-z][A-Za-z0-9-]{0,63}"))
            throw new IllegalArgumentException("Invalid LDAP attribute or object class");
        return configured;
    }

    private static DirContext bind(String url, String dn, String password) throws NamingException {
        var env = new Hashtable<String, String>();
        env.put(Context.INITIAL_CONTEXT_FACTORY, "com.sun.jndi.ldap.LdapCtxFactory");
        env.put(Context.PROVIDER_URL, url);
        env.put(Context.REFERRAL, "throw");
        env.put(Context.SECURITY_AUTHENTICATION, "simple");
        env.put(Context.SECURITY_PRINCIPAL, dn);
        env.put(Context.SECURITY_CREDENTIALS, password);
        env.put("com.sun.jndi.ldap.connect.timeout", "3000");
        env.put("com.sun.jndi.ldap.read.timeout", "5000");
        env.put("java.naming.ldap.attributes.binary", "objectGUID");
        return new InitialLdapContext(env, null);
    }
}
