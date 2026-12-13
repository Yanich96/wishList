ALTER TABLE ws_telegram_outbox ADD COLUMN reply_keyboard TEXT;

CREATE TABLE ws_telegram_dialog (
    chat_id BIGINT PRIMARY KEY,
    step VARCHAR(20) NOT NULL,
    list_id VARCHAR(36),
    page_number INTEGER NOT NULL DEFAULT 1,
    description VARCHAR(160),
    url VARCHAR(2048),
    price DECIMAL(12,2),
    expires_at BIGINT NOT NULL
);

CREATE TABLE ws_telegram_choice (
    chat_id BIGINT NOT NULL REFERENCES ws_telegram_dialog(chat_id) ON DELETE CASCADE,
    label VARCHAR(180) NOT NULL,
    list_id VARCHAR(36) NOT NULL,
    PRIMARY KEY (chat_id, label)
);
