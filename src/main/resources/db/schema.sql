CREATE TABLE IF NOT EXISTS tc_schema (id TINYINT PRIMARY KEY, version INT NOT NULL) ENGINE=InnoDB;
INSERT IGNORE INTO tc_schema(id,version) VALUES(1,2);
CREATE TABLE IF NOT EXISTS tc_clans (id CHAR(36) PRIMARY KEY, name_key VARCHAR(64) NULL UNIQUE, version BIGINT NOT NULL, status VARCHAR(16) NOT NULL, xp DECIMAL(65,3) NOT NULL, area_limit BIGINT NOT NULL, claim_node VARCHAR(128) NULL, claim_state VARCHAR(16) NULL, payload LONGTEXT NOT NULL, CHECK(xp>=0), CHECK(area_limit>=0), INDEX tc_top(xp,id), INDEX tc_host_claims(claim_node,claim_state,id)) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;
CREATE TABLE IF NOT EXISTS tc_members (player_uuid CHAR(36) PRIMARY KEY, clan_uuid CHAR(36) NOT NULL, INDEX tc_member_clan(clan_uuid), CONSTRAINT tc_members_clan FOREIGN KEY(clan_uuid) REFERENCES tc_clans(id)) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;
CREATE TABLE IF NOT EXISTS tc_player_guards (player_uuid CHAR(36) PRIMARY KEY) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;
CREATE TABLE IF NOT EXISTS tc_operations (operation_uuid CHAR(36) PRIMARY KEY, fingerprint CHAR(64) NOT NULL, result LONGTEXT NULL, created_at BIGINT NOT NULL) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;
CREATE TABLE IF NOT EXISTS tc_invitations (clan_uuid CHAR(36) NOT NULL, player_uuid CHAR(36) NOT NULL, sender_uuid CHAR(36) NOT NULL, created_at BIGINT NOT NULL, expires_at BIGINT NOT NULL, PRIMARY KEY(clan_uuid,player_uuid), INDEX tc_invitation_player(player_uuid)) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;
CREATE TABLE IF NOT EXISTS tc_player_notices (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    server_id VARCHAR(128) NOT NULL,
    player_uuid CHAR(36) NOT NULL,
    session_uuid CHAR(36) NOT NULL,
    message_key VARCHAR(40) NOT NULL,
    clan_uuid CHAR(36) NOT NULL,
    clan_name VARCHAR(64) NOT NULL,
    actor_name VARCHAR(36) NOT NULL,
    invitation_created_at BIGINT NULL,
    expires_at BIGINT NOT NULL,
    INDEX tc_notice_delivery(server_id,id),
    INDEX tc_notice_invitation(clan_uuid,player_uuid,message_key),
    INDEX tc_notice_expiry(expires_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;
CREATE TABLE IF NOT EXISTS tc_presence (player_uuid CHAR(36) PRIMARY KEY, server_id VARCHAR(128) NOT NULL, session_uuid CHAR(36) NOT NULL, player_name VARCHAR(16) NOT NULL, last_join_at BIGINT NOT NULL, expires_at BIGINT NOT NULL) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;
CREATE TABLE IF NOT EXISTS tc_outbox (id BIGINT AUTO_INCREMENT PRIMARY KEY, event_id CHAR(36) NOT NULL UNIQUE, event_type VARCHAR(32) NOT NULL, clan_uuid CHAR(36) NULL, clan_version BIGINT NOT NULL, created_at BIGINT NOT NULL, published_at BIGINT NULL, INDEX tc_outbox_pending(published_at,id)) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;
CREATE TABLE IF NOT EXISTS tc_sync_lease (lease_key VARCHAR(64) PRIMARY KEY, owner VARCHAR(128) NOT NULL, expires_at BIGINT NOT NULL) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;
CREATE TABLE IF NOT EXISTS tc_antifarm (attacker_clan CHAR(36) NOT NULL, victim_uuid CHAR(36) NOT NULL, last_reward BIGINT NOT NULL, next_reward BIGINT NOT NULL, stage INT NOT NULL, PRIMARY KEY(attacker_clan,victim_uuid)) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;
