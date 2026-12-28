package com.remory.backend.study;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.remory.backend.study.StudyData.ReviewProgress;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
public class StudyRepository {

    private static final String DECK_FIELDS = "id, title, subtitle, theme, icon";
    private static final String CARD_FIELDS = "id, deck_id, front, back, due_at, repetitions, kind, choices, explanation";
    private static final String REVIEW_FIELDS = "id, card_id, rating, reviewed_at, mode, first_recall";
    private static final String INSERT_DECK = """
            INSERT INTO decks (account_id, %s) VALUES (?, ?, ?, ?, ?, ?)
            ON DUPLICATE KEY UPDATE id = decks.id
            """.formatted(DECK_FIELDS);
    private static final String INSERT_CARD = """
            INSERT INTO cards (account_id, %s) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            ON DUPLICATE KEY UPDATE id = cards.id
            """.formatted(CARD_FIELDS);
    private static final String INSERT_REVIEW = "INSERT INTO review_logs (account_id, " + REVIEW_FIELDS
            + ") VALUES (?, ?, ?, ?, ?, ?, ?)";

    private final JdbcTemplate database;
    private final JdbcClient jdbc;
    private final ObjectMapper json;

    public StudyRepository(JdbcTemplate database, JdbcClient jdbc, ObjectMapper json) {
        this.database = database;
        this.jdbc = jdbc;
        this.json = json;
    }

    List<StudyData.Deck> findDecks(String accountId) {
        return jdbc.sql("SELECT " + DECK_FIELDS + " FROM decks WHERE account_id = :accountId ORDER BY row_id")
                .param("accountId", accountId)
                .query(this::deck)
                .list();
    }

    List<StudyData.Card> findCards(String accountId) {
        return jdbc.sql("SELECT " + CARD_FIELDS + " FROM cards WHERE account_id = :accountId ORDER BY row_id")
                .param("accountId", accountId)
                .query(this::card)
                .list();
    }

    boolean hasDueCards(String accountId, Instant now) {
        return jdbc.sql("SELECT EXISTS (SELECT 1 FROM cards WHERE account_id = :accountId AND due_at <= :now)")
                .param("accountId", accountId).param("now", utc(now)).query(Boolean.class).single();
    }

    List<StudyData.Review> findLatestReviews(String accountId) {
        // 전체 이력을 전송하지 않고 카드마다 최근 한 건만 조회한다. 자유·집중 복습도 포함한다.
        return jdbc.sql("""
                SELECT %s FROM (
                    SELECT %s, ROW_NUMBER() OVER (
                        PARTITION BY card_id ORDER BY reviewed_at DESC, id DESC
                    ) AS review_rank
                    FROM review_logs WHERE account_id = :accountId
                ) ranked WHERE review_rank = 1 ORDER BY card_id
                """.formatted(REVIEW_FIELDS, REVIEW_FIELDS))
                .param("accountId", accountId)
                .query(this::review)
                .list();
    }

    void insertDeck(String accountId, StudyData.Deck deck) {
        database.update(INSERT_DECK, deckValues(accountId, deck));
    }

    StudyData.Deck getDeck(String accountId, String deckId) {
        return jdbc.sql("SELECT " + DECK_FIELDS + " FROM decks WHERE account_id = :accountId AND id = :deckId")
                .param("accountId", accountId)
                .param("deckId", deckId)
                .query(this::deck)
                .single();
    }

    void updateDeckContent(String accountId, String deckId, StudyData.DeckContent content) {
        // 덱의 표시 정보만 변경한다. 카드·복습 기록과 다음 복습일은 쓰지 않는다.
        jdbc.sql("UPDATE decks SET title = :title, subtitle = :subtitle, theme = :theme"
                        + " WHERE account_id = :accountId AND id = :deckId")
                .param("title", content.title()).param("subtitle", content.subtitle()).param("theme", content.theme())
                .param("accountId", accountId).param("deckId", deckId).update();
    }

    void deleteDeck(String accountId, String deckId) {
        // 복합 외래 키가 같은 계정의 카드와 그 카드의 복습 기록만 함께 삭제한다.
        jdbc.sql("DELETE FROM decks WHERE account_id = :accountId AND id = :deckId")
                .param("accountId", accountId).param("deckId", deckId).update();
    }

    boolean lockDeck(String accountId, String deckId) {
        return jdbc.sql("SELECT id FROM decks WHERE account_id = :accountId AND id = :deckId FOR UPDATE")
                .param("accountId", accountId)
                .param("deckId", deckId)
                .query(String.class)
                .optional()
                .isPresent();
    }

    List<StudyData.Card> findCardsForUpdate(String accountId, String deckId, List<String> ids) {
        return jdbc.sql("SELECT " + CARD_FIELDS + " FROM cards WHERE account_id = :accountId"
                        + " AND deck_id = :deckId AND id IN (:ids) ORDER BY row_id FOR UPDATE")
                .param("accountId", accountId)
                .param("deckId", deckId)
                .param("ids", ids)
                .query(this::card)
                .list();
    }

    Optional<StudyData.Card> findCardForUpdate(String accountId, String cardId) {
        return jdbc.sql("SELECT " + CARD_FIELDS + " FROM cards WHERE account_id = :accountId AND id = :cardId FOR UPDATE")
                .param("accountId", accountId)
                .param("cardId", cardId)
                .query(this::card)
                .optional();
    }

    void updateCardContent(String accountId, StudyData.Card card) {
        database.update("UPDATE cards SET front = ?, back = ?, choices = ?, explanation = ? WHERE account_id = ? AND id = ?",
                card.front(), card.back(), encodeChoices(card.choices()), card.explanation(), accountId, card.id());
    }

    void deleteCard(String accountId, String cardId) {
        database.update("DELETE FROM cards WHERE account_id = ? AND id = ?", accountId, cardId);
    }

    Optional<ReviewProgress> findProgress(String accountId, String cardId, boolean lock) {
        return jdbc.sql("SELECT id, due_at, repetitions FROM cards"
                        + " WHERE account_id = :accountId AND id = :cardId" + (lock ? " FOR UPDATE" : ""))
                .param("accountId", accountId)
                .param("cardId", cardId)
                .query((row, index) -> new ReviewProgress(row.getString("id"), instant(row, "due_at"), row.getInt("repetitions")))
                .optional();
    }

    record Checkpoint(String reviewId, ReviewProgress previous, Instant expiresAt, boolean undone) {}

    Optional<Checkpoint> checkpoint(String accountId, boolean lock) {
        return jdbc.sql("SELECT * FROM review_undo WHERE account_id = :owner" + (lock ? " FOR UPDATE" : ""))
                .param("owner", accountId)
                .query((row, index) -> new Checkpoint(row.getString("review_id"),
                        new ReviewProgress(row.getString("card_id"), instant(row, "previous_due_at"),
                                row.getInt("previous_repetitions")),
                        instant(row, "expires_at"), row.getBoolean("undone")))
                .optional();
    }

    void saveCheckpoint(String accountId, StudyData.Review review, ReviewProgress before) {
        database.update("""
                INSERT INTO review_undo (account_id, card_id, review_id, previous_due_at, previous_repetitions, expires_at)
                VALUES (?, ?, ?, ?, ?, ?) AS fresh
                ON DUPLICATE KEY UPDATE card_id = fresh.card_id, review_id = fresh.review_id,
                  previous_due_at = fresh.previous_due_at, previous_repetitions = fresh.previous_repetitions,
                  expires_at = fresh.expires_at, undone = FALSE
                """, accountId, before.id(), review.id(), utc(before.dueAt()), before.repetitions(),
                utc(review.date().plusSeconds(60)));
    }

    void removeLastReview(String accountId, Checkpoint checkpoint) {
        database.update("DELETE FROM review_logs WHERE account_id = ? AND card_id = ? AND id = ?",
                accountId, checkpoint.previous().id(), checkpoint.reviewId());
        database.update("UPDATE review_undo SET undone = TRUE WHERE account_id = ?", accountId);
    }

    Optional<StudyData.Review> latestForCard(String accountId, String cardId) {
        return jdbc.sql("SELECT " + REVIEW_FIELDS + " FROM review_logs WHERE account_id = :owner"
                        + " AND card_id = :card ORDER BY reviewed_at DESC, id DESC LIMIT 1 FOR UPDATE")
                .param("owner", accountId).param("card", cardId).query(this::review).optional();
    }

    void insertReview(String accountId, StudyData.Review review) {
        database.update(INSERT_REVIEW, reviewValues(accountId, review));
    }

    StudyData.Review getReviewForUpdate(String accountId, String reviewId) {
        return jdbc.sql("SELECT " + REVIEW_FIELDS
                        + " FROM review_logs WHERE account_id = :accountId AND id = :reviewId FOR UPDATE")
                .param("accountId", accountId)
                .param("reviewId", reviewId)
                .query(this::review)
                .single();
    }

    List<StudyData.Review> findRecentScheduledReviews(String accountId, String cardId, Instant at,
                                                     String excludeId, int limit) {
        // 복습 모드 도입 전 기록(NULL)도 정규 복습이다. 이미 저장한 이번 평가는 이력에서 제외한다.
        return jdbc.sql("""
                SELECT %s FROM review_logs
                WHERE account_id = :accountId AND card_id = :cardId
                  AND (mode = 'scheduled' OR mode IS NULL)
                  AND reviewed_at <= :reviewedAt AND (:reviewId IS NULL OR id <> :reviewId)
                ORDER BY reviewed_at DESC, id DESC
                LIMIT :limit
                """.formatted(REVIEW_FIELDS))
                .param("accountId", accountId)
                .param("cardId", cardId)
                .param("reviewedAt", utc(at))
                .param("reviewId", excludeId)
                .param("limit", limit)
                .query(this::review)
                .list();
    }

    void updateSchedule(String accountId, ReviewProgress progress) {
        database.update("UPDATE cards SET due_at = ?, repetitions = ? WHERE account_id = ? AND id = ?",
                utc(progress.dueAt()), progress.repetitions(), accountId, progress.id());
    }

    void insertDecks(String accountId, List<StudyData.Deck> decks) {
        if (!decks.isEmpty()) {
            database.batchUpdate(INSERT_DECK, decks.stream().map(deck -> deckValues(accountId, deck)).toList());
        }
    }

    void insertCards(String accountId, List<StudyData.Card> cards) {
        if (!cards.isEmpty()) {
            database.batchUpdate(INSERT_CARD, cards.stream().map(card -> new Object[]{
                    accountId, card.id(), card.deckId(), card.front(), card.back(), utc(card.dueAt()),
                    card.repetitions(), card.kind(), encodeChoices(card.choices()), card.explanation()
            }).toList());
        }
    }

    void importReviews(String accountId, List<StudyData.Review> reviews) {
        if (!reviews.isEmpty()) {
            database.batchUpdate(INSERT_REVIEW + " ON DUPLICATE KEY UPDATE id = review_logs.id",
                    reviews.stream().map(review -> reviewValues(accountId, review)).toList());
        }
    }

    private StudyData.Deck deck(ResultSet row, int index) throws SQLException {
        return new StudyData.Deck(row.getString("id"), row.getString("title"), row.getString("subtitle"),
                row.getString("theme"), row.getString("icon"));
    }

    private StudyData.Card card(ResultSet row, int index) throws SQLException {
        return new StudyData.Card(row.getString("id"), row.getString("deck_id"), row.getString("front"),
                row.getString("back"), instant(row, "due_at"), row.getInt("repetitions"),
                row.getString("kind"), decodeChoices(row.getString("choices")), row.getString("explanation"));
    }

    private StudyData.Review review(ResultSet row, int index) throws SQLException {
        return new StudyData.Review(row.getString("id"), row.getString("card_id"), row.getString("rating"),
                instant(row, "reviewed_at"), row.getString("mode"), row.getString("first_recall"));
    }

    private List<String> decodeChoices(String value) {
        try {
            return value == null ? null : json.readValue(value, new TypeReference<List<String>>() {});
        } catch (JsonProcessingException error) {
            throw new IllegalStateException("Could not read card choices", error);
        }
    }

    private String encodeChoices(List<String> value) {
        try {
            return value == null ? null : json.writeValueAsString(value);
        } catch (JsonProcessingException error) {
            throw new IllegalStateException("Could not store card choices", error);
        }
    }

    private static Object[] deckValues(String accountId, StudyData.Deck deck) {
        return new Object[]{accountId, deck.id(), deck.title(), deck.subtitle(), deck.theme(), deck.icon()};
    }

    private static Object[] reviewValues(String accountId, StudyData.Review review) {
        return new Object[]{accountId, review.id(), review.cardId(), review.rating(), utc(review.date()),
                review.mode(), review.firstRecall()};
    }

    static LocalDateTime utc(Instant instant) {
        return LocalDateTime.ofInstant(instant, ZoneOffset.UTC);
    }

    static Instant instant(ResultSet row, String column) throws SQLException {
        return row.getObject(column, LocalDateTime.class).toInstant(ZoneOffset.UTC);
    }

}
