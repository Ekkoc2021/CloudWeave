package io.cloudweave.transport;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/** Refuse a swapped pool, bootstrap owner or privileged role before accepting traffic. */
@Component
final class DatabaseBoundary implements SmartInitializingSingleton {
    private final DomainLogin login;
    private final String domain;

    DatabaseBoundary(DomainLogin login, @Value("${cw.domain}") String domain) {
        this.login = login;
        this.domain = domain;
    }

    @Override
    public void afterSingletonsInstantiated() {
        if (!login.matches(domain)) {
            throw new IllegalStateException("Unexpected database role or search path for " + domain);
        }
    }
}

@Mapper
interface DomainLogin {
    @Select("""
        select exists (
            select 1 from pg_catalog.pg_roles
            where rolname = current_user and current_user = session_user
              and current_user = current_database() || '_' || #{domain}
              and not (rolsuper or rolbypassrls or rolcreaterole or rolcreatedb)
              and (current_schemas(false))[1] = 'pg_catalog'
              and (current_schemas(false))[2] = #{domain}
              and has_schema_privilege(current_user, #{domain}, 'USAGE')
              and not has_schema_privilege(current_user, #{domain}, 'CREATE')
        )
        """)
    boolean matches(@Param("domain") String domain);
}
