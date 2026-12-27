-- Historic event times are unknown. Do not present migration time as occurrence time.
alter table cw_event add column created_at timestamptz;
alter table cw_event alter column created_at set default clock_timestamp();
