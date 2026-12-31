package io.cloudweave.knowledge;

import io.cloudweave.cluster.OnlineFixture;
import io.cloudweave.cluster.OnlineStore;
import io.cloudweave.common.Fault;
import io.cloudweave.governance.ProjectRules;
import io.cloudweave.production.LaunchPolicy;
import io.cloudweave.production.LaunchRules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.jdbc.core.JdbcTemplate;

import java.math.BigDecimal;
import java.util.*;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class OnlineLibraryBudgetTest {
    @Test
    void unmeteredLibrariesDoNotNeedToContactOnline() {
        var online = mock(OnlineStore.class);
        var db = mock(JdbcTemplate.class);
        when(online.jdbc()).thenReturn(db);
        var rules = mock(LaunchRules.class);
        when(rules.current("lab")).thenReturn(new LaunchRules.Version(0,
                new LaunchPolicy(Map.of(), null, null, null, Map.of(), List.of())));
        var budget = new LibraryBudget(mock(ProjectRules.class), rules, mock(JdbcTemplate.class), Optional.of(online));
        budget.search("lab", List.of("faq"), "query");
        verify(online, never()).transaction(any());
        verifyNoInteractions(db);
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "CW_ONLINE_TEST_DB", matches = "cw_schema_105[a-z0-9_]+")
    void rejectedSecondLibraryRollsBackFirstLibraryAndDuplicateKeysAreChargedOnce() {
        var project = UUID.randomUUID().toString();
        var rules = mock(LaunchRules.class);
        var first = new LaunchPolicy.LibraryLimit(2, 10000, BigDecimal.ONE);
        var second = new LaunchPolicy.LibraryLimit(1, 10000, BigDecimal.ONE);
        var policy = new LaunchPolicy(Map.of("a", first, "b", second), null, null, null, Map.of(), List.of());
        when(rules.current(project)).thenReturn(new LaunchRules.Version(1, policy));
        var primary = mock(JdbcTemplate.class);
        var online = new OnlineFixture("knowledge");
        var budget = new LibraryBudget(mock(ProjectRules.class), rules, primary, Optional.of(online));
        budget.search(project, List.of("b"), "query");
        assertThatThrownBy(() -> budget.search(project, List.of("b", "a"), "query"))
                .isInstanceOfSatisfying(Fault.class, fault -> assertThat(fault.code).isEqualTo("KB_RPM_LIMIT"));
        budget.search(project, List.of("a", "a"), "query");
        assertThat(online.jdbc().queryForList(
                "select kb from cw_library_charge where project=? order by kb", String.class, project))
                .containsExactly("a", "b");
        verifyNoInteractions(primary);
    }
}
