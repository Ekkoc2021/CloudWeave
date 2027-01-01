-- Run once in the control database as its installer. Never run against the Online database.
-- Extend only the existing Studio login's two registry policies, only for the fixed project head.
DO $pool$
DECLARE
    rel text;
    owner_role text := current_database() || '_studio';
BEGIN
    FOREACH rel IN ARRAY ARRAY['cw_resource', 'cw_resource_version'] LOOP
        IF NOT EXISTS (
            SELECT 1 FROM pg_catalog.pg_policies p
            JOIN pg_catalog.pg_class c ON c.relname=p.tablename
            JOIN pg_catalog.pg_namespace n ON n.oid=c.relnamespace AND n.nspname=p.schemaname
            WHERE p.schemaname='studio' AND p.tablename=rel AND c.relrowsecurity
              AND p.policyname='registry' AND p.roles=ARRAY[owner_role::name]
        ) THEN
            RAISE EXCEPTION 'Unexpected Studio registry owner or RLS policy';
        END IF;
        EXECUTE format('DROP POLICY IF EXISTS model_pool ON studio.%I',rel);
        EXECUTE format('CREATE POLICY model_pool ON studio.%I TO %I
            USING (kind = ''MODEL_POOL'' AND resource_key = ''project'')',rel,owner_role);
    END LOOP;
END
$pool$;
