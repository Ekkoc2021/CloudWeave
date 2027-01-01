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
    private final boolean isolated;

    DatabaseBoundary(DomainLogin login, @Value("${cw.domain}") String domain,
                     @Value("${cw.isolated.enabled:false}") boolean isolated) {
        this.login = login;
        this.domain = domain;
        this.isolated = isolated;
    }

    @Override
    public void afterSingletonsInstantiated() {
        if (!login.matches(domain) || isolated != login.isolated(domain)) {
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
              and not (rolsuper or rolbypassrls or rolcreaterole or rolcreatedb or rolreplication)
              and not exists (select from pg_auth_members where member=pg_roles.oid)
              and (current_schemas(false))[1] = 'pg_catalog'
              and (current_schemas(false))[2] = #{domain}
              and has_schema_privilege(current_user, #{domain}, 'USAGE')
              and not has_schema_privilege(current_user, #{domain}, 'CREATE')
        )
        """)
    boolean matches(@Param("domain") String domain);

    @Select("""
        select to_regclass('cw_domain_outbox') is not null
           and not has_schema_privilege('public','CREATE')
           and not has_database_privilege(current_database(),'CREATE,TEMP')
           and not exists (
             select from pg_namespace n where n.nspname in
               ('iam','studio','model','runtime','knowledge','tool','evaluation')
               and n.nspname != #{domain}
               and has_schema_privilege(n.oid,'CREATE,USAGE')
           )
           and not exists (
             select from pg_class t join pg_namespace n on n.oid=t.relnamespace
             where n.nspname in ('iam','studio','model','runtime','knowledge','tool','evaluation','public')
               and n.nspname != #{domain} and t.relkind in ('r','p','v','m','f')
               and (has_table_privilege(t.oid,'SELECT,INSERT,UPDATE,DELETE,TRUNCATE,TRIGGER,REFERENCES')
                    or has_any_column_privilege(t.oid,'SELECT,INSERT,UPDATE,REFERENCES'))
           )
        """)
    boolean isolated(@Param("domain") String domain);
}
