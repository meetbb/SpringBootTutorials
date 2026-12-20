create table project(
    id          UUID primary key,
    name        varchar(100) not null,
    created_at  TIMESTAMPTZ not null,
    updated_at  TIMESTAMPTZ not null,
    deleted_at  TIMESTAMPTZ,
    deleted_by  varchar(100)
);

create table task (
    id          UUID primary key,
    project_id  UUID not null references project (id),
    title       varchar(200) not null,
    done        boolean not null default false,
    created_at  TIMESTAMPTZ not null,
    updated_at  TIMESTAMPTZ not null,
    deleted_at  TIMESTAMPTZ,
    deleted_by  varchar(100)
);

-- Names are unique only among Non-deleted projects
create unique index uq_project_name_active
    on project (lower(name))
    where deleted_at is null;

-- Reads always add "deleted_at IS NULL", so the index mirrors it
create index idx_task_project_active
    on task (project_id)
    where deleted_at is null;