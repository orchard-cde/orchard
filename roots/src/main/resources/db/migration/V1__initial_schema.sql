CREATE TABLE cultivators (
    id UUID PRIMARY KEY,
    username VARCHAR(255) NOT NULL UNIQUE,
    email VARCHAR(255) NOT NULL UNIQUE,
    created_at TIMESTAMP WITH TIME ZONE NOT NULL,
    last_active_at TIMESTAMP WITH TIME ZONE NOT NULL,
    provider VARCHAR(50) NOT NULL DEFAULT 'oidc',
    provider_id VARCHAR(255),
    avatar_url VARCHAR(1024),
    display_name VARCHAR(255)
);

CREATE UNIQUE INDEX idx_cultivators_provider ON cultivators(provider, provider_id);

CREATE TABLE groves (
    id UUID PRIMARY KEY,
    cultivator_id UUID NOT NULL REFERENCES cultivators(id),
    name VARCHAR(255) NOT NULL,
    repository_url VARCHAR(1024) NOT NULL,
    branch VARCHAR(255) NOT NULL,
    commit_sha VARCHAR(40),
    state VARCHAR(50) NOT NULL,
    planted_at TIMESTAMP WITH TIME ZONE NOT NULL,
    last_accessed_at TIMESTAMP WITH TIME ZONE NOT NULL,
    seed_spec VARCHAR(20) DEFAULT 'AUTO' NOT NULL,
    plot_json TEXT NOT NULL
);

CREATE INDEX idx_groves_state ON groves(state);
CREATE INDEX idx_groves_cultivator_state ON groves(cultivator_id, state);

CREATE TABLE fruits (
    id UUID PRIMARY KEY,
    grove_id UUID NOT NULL REFERENCES groves(id) ON DELETE CASCADE,
    plot_id UUID,
    container_id VARCHAR(255),
    container_name VARCHAR(255),
    service_name VARCHAR(255),
    compose_project_name VARCHAR(255),
    workspace_folder VARCHAR(1024),
    remote_user VARCHAR(255),
    state VARCHAR(50) NOT NULL,
    seed_json TEXT,
    budded_at TIMESTAMP WITH TIME ZONE,
    ripened_at TIMESTAMP WITH TIME ZONE
);

CREATE INDEX idx_fruits_grove_state ON fruits(grove_id, state);

CREATE TABLE prebuilds (
    id UUID PRIMARY KEY,
    repository_url VARCHAR(1024) NOT NULL,
    branch VARCHAR(255) NOT NULL,
    commit_sha VARCHAR(64),
    image_ref VARCHAR(1024),
    state VARCHAR(50) NOT NULL,
    created_at TIMESTAMP WITH TIME ZONE NOT NULL,
    completed_at TIMESTAMP WITH TIME ZONE
);

CREATE INDEX idx_prebuilds_state_repo_branch ON prebuilds(state, repository_url, branch);
CREATE INDEX idx_prebuilds_repo_branch ON prebuilds(repository_url, branch);

CREATE TABLE bees (
    id UUID PRIMARY KEY,
    grove_id UUID NOT NULL REFERENCES groves(id) ON DELETE CASCADE,
    type VARCHAR(20) NOT NULL,
    state VARCHAR(20) NOT NULL,
    spec_type VARCHAR(20) NOT NULL,
    spec_version VARCHAR(50),
    process_id VARCHAR(100),
    hatched_at TIMESTAMP WITH TIME ZONE NOT NULL,
    started_at TIMESTAMP WITH TIME ZONE,
    stopped_at TIMESTAMP WITH TIME ZONE
);

CREATE INDEX idx_bees_grove_id_state ON bees(grove_id, state);

CREATE TABLE ssh_public_keys (
    id UUID PRIMARY KEY,
    cultivator_id UUID NOT NULL REFERENCES cultivators(id),
    name VARCHAR(255) NOT NULL,
    public_key TEXT NOT NULL,
    fingerprint VARCHAR(64) NOT NULL,
    created_at TIMESTAMP WITH TIME ZONE NOT NULL
);

CREATE INDEX idx_ssh_public_keys_cultivator ON ssh_public_keys(cultivator_id);

CREATE TABLE secrets (
    id UUID PRIMARY KEY,
    scope VARCHAR(20) NOT NULL,
    cultivator_id UUID REFERENCES cultivators(id),
    owner VARCHAR(64),
    name VARCHAR(255) NOT NULL,
    vault_key VARCHAR(64) NOT NULL UNIQUE,
    created_at TIMESTAMP WITH TIME ZONE NOT NULL,
    updated_at TIMESTAMP WITH TIME ZONE NOT NULL,
    rotated_at TIMESTAMP WITH TIME ZONE NOT NULL,
    CHECK ((scope = 'CULTIVATOR' AND cultivator_id IS NOT NULL AND owner IS NULL)
        OR (scope = 'SERVICE' AND cultivator_id IS NULL AND owner IS NOT NULL)),
    CONSTRAINT uq_secrets_cultivator_name UNIQUE (cultivator_id, name),
    CONSTRAINT uq_secrets_owner_name UNIQUE (owner, name)
);
CREATE INDEX idx_secrets_cultivator ON secrets(cultivator_id);

CREATE TABLE provider_instances (
    id UUID PRIMARY KEY,
    name VARCHAR(255) NOT NULL UNIQUE,
    type VARCHAR(50) NOT NULL,
    config_json TEXT NOT NULL,
    is_default BOOLEAN NOT NULL DEFAULT FALSE,
    version BIGINT NOT NULL DEFAULT 0,
    created_at TIMESTAMP WITH TIME ZONE NOT NULL,
    updated_at TIMESTAMP WITH TIME ZONE NOT NULL
);
