-- One checkpoint per account, replaced on the next successful rating.
CREATE TABLE review_undo (
    account_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
    card_id VARCHAR(128) NOT NULL,
    review_id VARCHAR(128) NOT NULL,
    previous_due_at DATETIME(6) NOT NULL,
    previous_repetitions INT UNSIGNED NOT NULL,
    expires_at DATETIME(6) NOT NULL,
    undone BOOLEAN NOT NULL DEFAULT FALSE,
    CONSTRAINT fk_review_undo_card FOREIGN KEY (account_id, card_id)
        REFERENCES cards (account_id, id) ON DELETE CASCADE
) DEFAULT CHARSET utf8mb4 COLLATE utf8mb4_0900_bin;
