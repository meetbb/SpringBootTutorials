-- 3M trips. 10% belong to one power rider, the rest spread over 20000 riders.
-- Run by hand against the dev database only. Never against Testcontainers.
insert into trip (id, rider_id, driver_id, status, pickup_lat, pickup_lng, requested_at, updated_at, version)
select gen_random_uuid(),
       case when g % 10 = 0 then 'rider-power' else 'rider-' || (g % 20000) end,
       'driver-' || (g % 5000),
       'COMPLETED',
       37.7 + random() / 10, -122.5 + random() / 10,
       now() - make_interval(secs => g * 10),
       now() - make_interval(secs => g * 10),
       0
from generate_series(1, 3000000) g;
analyze trip;  -- refresh statistics so the planner knows the table is big
