create index trip_rider_requested_idx on trip (rider_id, requested_at desc, id desc);
