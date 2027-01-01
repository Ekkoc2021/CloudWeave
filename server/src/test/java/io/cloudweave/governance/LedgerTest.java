package io.cloudweave.governance;

import io.cloudweave.model.TokenCount;
import static org.assertj.core.api.Assertions.*;

import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.UserMessage;

import java.util.*;

class LedgerTest {
    private final Quota q = new Quota(2, 20, 3, 120, 1, true, 8, 3, 1, 2, 1, 0, 80, 1000, Map.of());
    private final Ledger.Request req = new Ledger.Request("x", null, "CHAT", "a/b", 20, 100);
    private final Quota.Rate rate = new Quota.Rate(1000, 2000);

    @Test
    void exactLimitAndMinuteBoundary() {
        assertThat(Ledger.check(q, req, rate, 0, q.dailyNano() - 220000, null)).isNull();
        assertThat(Ledger.check(q, req, rate, 1, 0, null)).isEqualTo("TPM_LIMIT");
        assertThat(Ledger.check(q, req, rate, 0, q.dailyNano() - 219999, null))
                .isEqualTo("COST_LIMIT");
    }

    @Test
    void cannotBuyMissingTokensWithCheapPrice() {
        var prior = new Ledger.Reservation(null, req, rate, null, 220000, "TPM_LIMIT", true);
        assertThat(Ledger.check(q, req, new Quota.Rate(1, 1), 0, 0, prior)).isEqualTo("TPM_LIMIT");
        var smaller = new Ledger.Request("x", null, "CHAT", "a/c", 20, 90);
        assertThat(Ledger.check(q, smaller, rate, 0, 0, prior)).isNull();
    }

    @Test
    void cheaperRouteMustStillFit() {
        var prior = new Ledger.Reservation(null, req, rate, null, 220000, "COST_LIMIT", true);
        assertThat(Ledger.check(q, req, rate, 0, 0, prior)).isEqualTo("COST_LIMIT");
        assertThat(Ledger.check(q, req, new Quota.Rate(1, 1), 0, q.dailyNano(), prior))
                .isEqualTo("COST_LIMIT");
    }

    @Test
    void missingPriceBlocksPaidMode() {
        assertThatThrownBy(q::check).hasMessageContaining("费率");
        assertThat(Ledger.check(q, req, new Quota.Rate(1, 0), 0, 0, null))
                .isEqualTo("PRICE_MISSING");
    }

    @Test
    void unicodeAndIntegerUnits() {
        assertThat(TokenCount.estimate(List.of(new UserMessage("中文😀")), List.of()))
                .isGreaterThan(7);
        assertThat(new Quota.Rate(10000000, 1).cost(16000, 4096)).isEqualTo(160000004096L);
    }
}
