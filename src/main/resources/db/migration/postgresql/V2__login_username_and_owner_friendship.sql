ALTER TABLE ws_account ADD COLUMN telegram_username VARCHAR(32);

-- Recover only handles confirmed through Telegram and a successful OTP login.
UPDATE ws_account a
SET telegram_username = (
    SELECT LOWER(SUBSTRING(t.telegram_hint FROM 2))
    FROM ws_login_attempt t
    WHERE t.telegram_id = a.telegram_id AND t.consumed = TRUE
      AND t.telegram_hint LIKE '@%' AND t.sent_at IS NOT NULL
    ORDER BY t.sent_at DESC, t.created_at DESC, t.id DESC
    LIMIT 1
);

-- Historical handles may have moved between Telegram accounts. Ambiguous handles
-- require a new private bot interaction instead of choosing an arbitrary account.
UPDATE ws_account SET telegram_username = NULL
WHERE telegram_username IN (
    SELECT telegram_username FROM ws_account
    WHERE telegram_username IS NOT NULL
    GROUP BY telegram_username HAVING COUNT(*) > 1
);
CREATE UNIQUE INDEX ws_account_telegram_username ON ws_account(telegram_username);

ALTER TABLE ws_invitation ADD COLUMN add_as_friend BOOLEAN NOT NULL DEFAULT FALSE;
