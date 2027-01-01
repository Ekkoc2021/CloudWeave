-- The compatibility application owns both relations in one database.
-- Isolated Runtime instead receives an independent, versioned projection.
create view cw_flow_access as
select project, resource_key as flow_key, enabled, revision
from cw_resource where kind='WORKFLOW';
