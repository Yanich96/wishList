CREATE TABLE ws_telegram_list_dialog (
    chat_id BIGINT PRIMARY KEY,
    account_id VARCHAR(36) NOT NULL REFERENCES ws_account(id),
    step VARCHAR(24) NOT NULL,
    title VARCHAR(120),
    occasion DATE,
    expires_on DATE,
    zone_id VARCHAR(80),
    list_id VARCHAR(36) REFERENCES ws_list(id),
    expires_at BIGINT NOT NULL
);

CREATE TABLE ws_telegram_owner_offer (
    chat_id BIGINT PRIMARY KEY,
    invitation_token VARCHAR(64) NOT NULL,
    expires_at BIGINT NOT NULL
);
