-- api_keys as Hibernate created it before client_name became unique
create table api_keys (
    id uuid primary key,
    client_name varchar(255) not null,
    hashed_key varchar(255) not null unique,
    rate_limit_capacity float(53) not null,
    active boolean not null,
    created_at timestamp(6) not null
);
