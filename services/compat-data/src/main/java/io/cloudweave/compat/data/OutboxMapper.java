package io.cloudweave.compat.data;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.util.Optional;
import java.util.UUID;

/**
 * Internal worker operations on a service's own cw_job_outbox (V41).
 * A lease only identifies the producer attempt. Consumers deduplicate by signal identity.
 */
@Mapper
public interface OutboxMapper {
    record Delivery(UUID id, String kind, UUID lease, int attempts) {}

    @Transactional(propagation = Propagation.MANDATORY)
    int append(@Param("id") UUID id, @Param("kind") String kind);

    Optional<Delivery> claim(@Param("lease") UUID lease, @Param("maxAttempts") int maxAttempts);

    int sent(@Param("id") UUID id, @Param("lease") UUID lease);

    int receive(@Param("id") UUID id, @Param("kind") String kind);
}
