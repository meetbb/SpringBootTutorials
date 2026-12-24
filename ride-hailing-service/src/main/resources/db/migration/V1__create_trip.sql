create table note (id BIGINT primary key, text varchar(200) not null);

create table trip (
    id          UUID            primary key,
    rider_id    varchar(64)     not null,
    driver_id   varchar(64),
    status      varchar(20)     not null,
    pickup_lat  double precision not null,
    pickup_lng  double precision not null,
    requested_at    TIMESTAMPTZ     not null,
    updated_at  TIMESTAMPTZ     not null,
    version     BIGINT          not null,
    constraint trip_status_check check (status in ('REQUESTED', 'MATCHED', 'DRIVER_ARRIVED', 'IN_PROGRESS', 'COMPLETED', 'CANCELLED'))
);