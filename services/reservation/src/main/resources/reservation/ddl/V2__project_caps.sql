-- A project may lower its cap without lifting the instance-level safety ceiling.
-- Expiry uses the database clock, so disconnecting a maintenance client cannot leave a temporary block in force.
alter table cw_reservation_pool
    add column capacity_limit bigint check (capacity_limit >= 0),
    add column limit_until timestamptz,
    add column change_id uuid,
    add constraint cw_reservation_override_valid check (
        (limit_until is null and change_id is null)
        or (limit_until is not null and change_id is not null and capacity_limit is not null)
    );
