package io.cloudweave.identity;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import io.cloudweave.common.Fault;

import org.junit.jupiter.api.Test;

import java.util.*;

import javax.naming.*;
import javax.naming.directory.*;

class FederationLdapTest {
    private static final String BASE = "dc=example,dc=org";
    private static final String TREE = "ou=专线,ou=政企," + BASE;
    private static final String URL = "ldaps://directory.example:636";
    private static final String BIND = "cn=reader," + BASE;
    private static final String USER = "lin.wei";

    @Test
    void directoryImportAndUserBindIdentifyTheSameStableSubject() throws Exception {
        var binder = mock(FederationLdap.Binder.class);
        var first = directory(row(USER, "id-1"));
        var second = directory(row(USER, "id-1"));
        var user = mock(DirContext.class);
        when(user.getAttributes(any(Name.class), any(String[].class)))
                .thenReturn(row(USER, "id-1").getAttributes());
        when(binder.open(URL, BIND, "fixture-read")).thenReturn(first, second);
        when(binder.open(URL, "uid=" + USER + "," + TREE, "fixture-user")).thenReturn(user);
        var ldap = new FederationLdap(settings(500), binder);
        var entry = ldap.directory().getFirst();
        assertThat(entry.username()).isEqualTo(USER);
        assertThat(entry.department()).isEqualTo("政企/专线");
        assertThat(entry.displayName()).isEqualTo("林伟");
        var subject = ldap.login(USER, "fixture-user");
        assertThat(subject.provider()).isEqualTo("LDAP");
        assertThat(subject.subject()).isEqualTo(entry.subject()).startsWith("directory.example:");
        verify(first).close();
        verify(second).close();
        verify(user).close();
    }

    @Test
    void blankPasswordAndInvalidIdentifiersNeverContactDirectory() {
        var binder = mock(FederationLdap.Binder.class);
        var ldap = new FederationLdap(settings(500), binder);
        assertThatThrownBy(() -> ldap.login(USER, " ")).isInstanceOf(Fault.class);
        assertThatThrownBy(() -> ldap.login("unknown member", "fixture")).isInstanceOf(Fault.class);
        verifyNoInteractions(binder);
        assertThat(settings(500).toString()).doesNotContain("fixture-read");
    }

    @Test
    void rejectDuplicateIdentityOrPartialSnapshot() throws Exception {
        for (var rows :
                List.of(
                        directory(row("one", "same"), row("two", "same")),
                        directory(row("same", "one"), row("SAME", "two")),
                        directory(row("one", "id-1"), row("two", "id-2"), row("three", "id-3")))) {
            var ldap = new FederationLdap(settings(2), (url, dn, pw) -> rows);
            assertThatThrownBy(ldap::directory).isInstanceOf(Fault.class);
            verify(rows).close();
        }
    }

    @Test
    void recycledDnCannotAuthenticateAsOriginalOwner() throws Exception {
        var reader = directory(row(USER, "old-id"));
        var user = mock(DirContext.class);
        when(user.getAttributes(any(Name.class), any(String[].class)))
                .thenReturn(row(USER, "new-id").getAttributes());
        var ldap =
                new FederationLdap(settings(500), (url, dn, pw) -> BIND.equals(dn) ? reader : user);
        assertThatThrownBy(() -> ldap.login(USER, "fixture-user"))
                .isInstanceOfSatisfying(Fault.class, f -> assertThat(f.status).isEqualTo(401));
        verify(user).close();
    }

    @Test
    void stalePasswordsReturnGenericDenial() throws Exception {
        var reader = directory(row(USER, "id-1"));
        var ldap =
                new FederationLdap(
                        settings(500),
                        (url, dn, pw) -> {
                            if (BIND.equals(dn)) return reader;
                            throw new AuthenticationException("sensitive internal detail");
                        });
        assertThatThrownBy(() -> ldap.login(USER, "stale"))
                .isInstanceOfSatisfying(
                        Fault.class,
                        f -> {
                            assertThat(f.status).isEqualTo(401);
                            assertThat(f.getMessage()).doesNotContain("sensitive");
                        });
    }

    @Test
    void untrustedTreeIsNeverAccepted() throws Exception {
        var other = row(USER, "id-1");
        other.setNameInNamespace("uid=lin.wei,dc=other,dc=org");
        var rows = directory(other);
        var ldap = new FederationLdap(settings(2), (url, dn, pw) -> rows);
        assertThatThrownBy(ldap::directory).isInstanceOf(Fault.class);
    }

    private static FederationSettings.Ldap settings(int max) {
        return new FederationSettings.Ldap(
                true, URL, BASE, BIND, "fixture-read", null, null, null, null, max);
    }

    private static SearchResult row(String user, String id) {
        var fields = new BasicAttributes(true);
        fields.put("uid", user);
        fields.put("entryUUID", id);
        fields.put("displayName", "林伟");
        var result = new SearchResult("uid=" + user, null, fields);
        result.setNameInNamespace("uid=" + user + "," + TREE);
        return result;
    }

    @SuppressWarnings("unchecked")
    private static DirContext directory(SearchResult... rows) throws Exception {
        var context = mock(DirContext.class);
        var cursor = mock(NamingEnumeration.class);
        var iterator = Arrays.asList(rows).iterator();
        when(cursor.hasMore()).thenAnswer(call -> iterator.hasNext());
        when(cursor.next()).thenAnswer(call -> iterator.next());
        when(context.search(
                        any(Name.class),
                        anyString(),
                        any(Object[].class),
                        any(SearchControls.class)))
                .thenReturn(cursor);
        return context;
    }
}
