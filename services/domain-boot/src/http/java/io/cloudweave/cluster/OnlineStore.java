package io.cloudweave.cluster;

import org.springframework.jdbc.core.JdbcTemplate;

import java.util.function.Supplier;

/**
 * Storage boundary for independent online operations. The callback and jdbc()
 * must use the same pool. A successful online commit cannot be rolled back
 * by a later failure in a management transaction.
 */
public interface OnlineStore {
    JdbcTemplate jdbc();

    <T> T transaction(Supplier<T> work);
}
