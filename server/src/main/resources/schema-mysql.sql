create table if not exists companies (
    id bigint auto_increment primary key,
    name varchar(80) not null,
    industry varchar(40) not null,
    mark varchar(4) not null,
    intro varchar(4000) not null default '',
    address varchar(240) not null default '',
    size varchar(60) not null default '',
    status varchar(20) not null default 'ACTIVE',
    reason varchar(500) not null default '',
    created_at timestamp not null default current_timestamp
) engine=InnoDB default charset=utf8mb4;

create table if not exists accounts (
    id bigint auto_increment primary key,
    username varchar(40) not null unique,
    password_hash varchar(80) not null,
    display_name varchar(40) not null,
    role varchar(12) not null,
    company_id bigint,
    status varchar(20) not null default 'ACTIVE',
    reason varchar(500) not null default '',
    department varchar(80) not null default '',
    permissions varchar(1000),
    session_version bigint not null default 1,
    created_at timestamp not null default current_timestamp,
    foreign key (company_id) references companies(id)
) engine=InnoDB default charset=utf8mb4;

create table if not exists hiring_approvals (
    id bigint auto_increment primary key,
    company_id bigint not null,
    requester_id bigint not null,
    reviewer_id bigint,
    title varchar(80) not null,
    department varchar(80) not null,
    headcount integer not null,
    reason varchar(1000) not null,
    status varchar(20) not null default 'PENDING',
    note varchar(500) not null default '',
    created_at timestamp not null default current_timestamp,
    reviewed_at timestamp,
    foreign key (company_id) references companies(id),
    foreign key (requester_id) references accounts(id),
    foreign key (reviewer_id) references accounts(id)
) engine=InnoDB default charset=utf8mb4;

create table if not exists jobs (
    id bigint auto_increment primary key,
    company_id bigint not null,
    title varchar(80) not null,
    salary varchar(30) not null,
    city varchar(30) not null,
    experience varchar(40) not null,
    education varchar(20) not null,
    skills varchar(240) not null,
    description varchar(4000) not null,
    requirements varchar(4000) not null,
    status varchar(20) not null,
    review_note varchar(500) not null default '',
    updated_at timestamp not null default current_timestamp,
    district varchar(80) not null default '',
    address varchar(240) not null default '',
    category varchar(40) not null default '互联网/技术',
    channel varchar(20) not null default '社会招聘',
    approval_id bigint,
    created_at timestamp not null default current_timestamp,
    foreign key (company_id) references companies(id),
    foreign key (approval_id) references hiring_approvals(id)
) engine=InnoDB default charset=utf8mb4;

create table if not exists resumes (
    candidate_id bigint primary key,
    content varchar(12000) not null,
    updated_at timestamp not null default current_timestamp,
    version bigint not null default 1,
    foreign key (candidate_id) references accounts(id)
) engine=InnoDB default charset=utf8mb4;

create table if not exists resume_files (
    id bigint auto_increment primary key,
    candidate_id bigint not null,
    name varchar(200) not null,
    content_type varchar(100) not null,
    size bigint not null,
    data mediumblob not null,
    created_at timestamp not null default current_timestamp,
    foreign key (candidate_id) references accounts(id)
) engine=InnoDB default charset=utf8mb4;

create table if not exists resume_file_objects (
    file_id bigint primary key,
    object_key varchar(200) not null unique,
    foreign key (file_id) references resume_files(id)
) engine=InnoDB default charset=utf8mb4;

create table if not exists resume_parse_tasks (
    id varchar(32) primary key,
    candidate_id bigint not null,
    file_id bigint not null,
    base_version bigint not null,
    status varchar(16) not null,
    attempts int not null default 0,
    available_at bigint not null,
    created_at bigint not null,
    published_at bigint,
    publish_token varchar(32),
    publish_lease_until bigint,
    run_token varchar(32),
    run_lease_until bigint,
    expires_at bigint,
    result_json mediumtext,
    error_message varchar(255),
    foreign key (candidate_id) references accounts(id),
    foreign key (file_id) references resume_files(id),
    index parse_tasks_queue (status, available_at),
    index parse_tasks_runs (status, run_lease_until),
    index parse_tasks_expiry (status, expires_at),
    index parse_tasks_candidate (candidate_id, created_at)
) engine=InnoDB default charset=utf8mb4;

create table if not exists parse_request_traces (
    task_id varchar(32) primary key,
    request_id char(36) not null,
    foreign key (task_id) references resume_parse_tasks(id) on delete cascade
) engine=InnoDB default charset=utf8mb4;

create table if not exists applications (
    id bigint auto_increment primary key,
    candidate_id bigint not null,
    job_id bigint not null,
    resume_snapshot varchar(12000) not null,
    status varchar(20) not null,
    applied_at timestamp not null default current_timestamp,
    updated_at timestamp not null default current_timestamp,
    unique (candidate_id, job_id),
    resume_version bigint,
    resume_file_id bigint,
    foreign key (candidate_id) references accounts(id),
    foreign key (job_id) references jobs(id),
    foreign key (resume_file_id) references resume_files(id)
) engine=InnoDB default charset=utf8mb4;

create table if not exists interview_practice (
    application_id bigint primary key,
    session_id varchar(36) not null,
    revision int not null,
    job_snapshot text not null,
    state_json mediumtext not null,
    foreign key (application_id) references applications(id)
) engine=InnoDB default charset=utf8mb4;

create table if not exists application_events (
    id bigint auto_increment primary key,
    application_id bigint not null,
    status varchar(20) not null,
    changed_at timestamp not null default current_timestamp,
    note varchar(500) not null default '',
    foreign key (application_id) references applications(id)
) engine=InnoDB default charset=utf8mb4;

create table if not exists resume_versions (
    candidate_id bigint not null,
    version bigint not null,
    content varchar(12000) not null,
    created_at timestamp not null default current_timestamp,
    primary key (candidate_id, version),
    foreign key (candidate_id) references accounts(id)
) engine=InnoDB default charset=utf8mb4;

create table if not exists candidate_jobs (
    candidate_id bigint not null,
    job_id bigint not null,
    kind varchar(15) not null,
    touched_at timestamp not null default current_timestamp,
    primary key (candidate_id, job_id, kind),
    foreign key (candidate_id) references accounts(id),
    foreign key (job_id) references jobs(id)
) engine=InnoDB default charset=utf8mb4;

create table if not exists company_follows (
    candidate_id bigint not null,
    company_id bigint not null,
    primary key (candidate_id, company_id),
    foreign key (candidate_id) references accounts(id),
    foreign key (company_id) references companies(id)
) engine=InnoDB default charset=utf8mb4;

create table if not exists candidate_profiles (
    candidate_id bigint primary key,
    data varchar(12000) not null,
    foreign key (candidate_id) references accounts(id)
) engine=InnoDB default charset=utf8mb4;

create table if not exists fairs (
    id bigint auto_increment primary key,
    title varchar(120) not null,
    place varchar(240) not null,
    event_time timestamp not null,
    status varchar(20) not null
) engine=InnoDB default charset=utf8mb4;

create table if not exists fair_operations (
    operation_id varchar(36) primary key,
    actor_id bigint not null,
    fair_id bigint,
    foreign key (actor_id) references accounts(id),
    foreign key (fair_id) references fairs(id)
) engine=InnoDB default charset=utf8mb4;

create table if not exists fair_companies (
    fair_id bigint not null,
    company_id bigint not null,
    primary key (fair_id, company_id),
    foreign key (fair_id) references fairs(id),
    foreign key (company_id) references companies(id)
) engine=InnoDB default charset=utf8mb4;

create table if not exists fair_members (
    fair_id bigint not null,
    candidate_id bigint not null,
    primary key (fair_id, candidate_id),
    joined_at timestamp not null default current_timestamp,
    foreign key (fair_id) references fairs(id),
    foreign key (candidate_id) references accounts(id)
) engine=InnoDB default charset=utf8mb4;

create table if not exists messages (
    id bigint auto_increment primary key,
    job_id bigint not null,
    candidate_id bigint not null,
    sender_id bigint not null,
    content varchar(3000) not null,
    sent_at timestamp not null default current_timestamp,
    is_read boolean not null default false,
    foreign key (job_id) references jobs(id),
    foreign key (candidate_id) references accounts(id),
    foreign key (sender_id) references accounts(id),
    index conversation_messages (candidate_id, job_id, id)
) engine=InnoDB default charset=utf8mb4;

create table if not exists resume_shares (
    candidate_id bigint not null,
    job_id bigint not null,
    version bigint not null,
    primary key (candidate_id, job_id),
    foreign key (candidate_id, version) references resume_versions(candidate_id, version),
    foreign key (candidate_id) references accounts(id),
    foreign key (job_id) references jobs(id)
) engine=InnoDB default charset=utf8mb4;

create table if not exists notice_tasks (
    id bigint auto_increment primary key,
    account_id bigint not null,
    content varchar(500) not null,
    created_at timestamp not null default current_timestamp,
    next_publish_at timestamp not null default current_timestamp,
    foreign key (account_id) references accounts(id),
    index notice_tasks_due (next_publish_at, id)
) engine=InnoDB default charset=utf8mb4;

create table if not exists notices (
    id bigint auto_increment primary key,
    account_id bigint not null,
    content varchar(500) not null,
    created_at timestamp not null default current_timestamp,
    is_read boolean not null default false,
    foreign key (account_id) references accounts(id)
) engine=InnoDB default charset=utf8mb4;

create table if not exists interviews (
    id bigint auto_increment primary key,
    application_id bigint not null,
    starts_at timestamp not null,
    place varchar(240) not null,
    note varchar(500) not null default '',
    status varchar(20) not null default 'SCHEDULED',
    foreign key (application_id) references applications(id)
) engine=InnoDB default charset=utf8mb4;

create table if not exists recruiter_notes (
    application_id bigint primary key,
    content varchar(2000) not null,
    foreign key (application_id) references applications(id)
) engine=InnoDB default charset=utf8mb4;

create table if not exists reports (
    id bigint auto_increment primary key,
    candidate_id bigint not null,
    job_id bigint,
    title varchar(120) not null,
    content varchar(3000) not null,
    status varchar(20) not null default 'PENDING',
    result varchar(1000) not null default '',
    created_at timestamp not null default current_timestamp,
    foreign key (candidate_id) references accounts(id),
    foreign key (job_id) references jobs(id)
) engine=InnoDB default charset=utf8mb4;

create table if not exists audit_logs (
    id bigint auto_increment primary key,
    account_id bigint not null,
    action varchar(80) not null,
    target varchar(120) not null,
    created_at timestamp not null default current_timestamp,
    result varchar(40) not null default 'SUCCESS',
    foreign key (account_id) references accounts(id)
) engine=InnoDB default charset=utf8mb4;

create table if not exists platform_settings (
    id bigint primary key,
    data varchar(12000) not null
) engine=InnoDB default charset=utf8mb4;

create table if not exists demo_migrations (
    name varchar(80) primary key
) engine=InnoDB default charset=utf8mb4;

create table if not exists organization_guard (
    id bigint primary key
) engine=InnoDB default charset=utf8mb4;

insert ignore into organization_guard (id) values (1);

create table if not exists job_index_tasks (
    job_id bigint primary key,
    revision bigint not null default 1,
    attempts integer not null default 0,
    next_attempt_at timestamp not null default current_timestamp,
    last_error varchar(160),
    index job_index_tasks_due (next_attempt_at, job_id)
) engine=InnoDB default charset=utf8mb4;

create table if not exists job_index_guard (
    id bigint primary key
) engine=InnoDB default charset=utf8mb4;

insert ignore into job_index_guard (id) values (1);
