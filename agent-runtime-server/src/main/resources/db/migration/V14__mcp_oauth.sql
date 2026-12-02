CREATE TABLE runtime_mcp_oauth_state (
    id VARCHAR(128) PRIMARY KEY,
    encrypted_value TEXT NOT NULL,
    revision BIGINT NOT NULL,
    expires_at TIMESTAMP WITH TIME ZONE NOT NULL
);
CREATE INDEX runtime_mcp_oauth_expiry ON runtime_mcp_oauth_state(expires_at);
CREATE TABLE runtime_mcp_oauth_index (
    token_hash VARCHAR(64) PRIMARY KEY,
    authorization_id VARCHAR(128) NOT NULL REFERENCES runtime_mcp_oauth_state(id) ON DELETE CASCADE
);
CREATE INDEX runtime_mcp_oauth_authorization ON runtime_mcp_oauth_index(authorization_id);
