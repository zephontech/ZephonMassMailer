package com.massmailer.web;

import java.io.StringReader;
import java.util.List;
import java.util.Objects;
import org.springframework.context.annotation.DependsOn;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Repository
@DependsOn("massMailerSchemaInitializer")
class CampaignStore {
    private static final int INSERT_BATCH_SIZE = 1_000;
    private static final int MAX_REVIEW_PREVIEW = 50;
    private static final long HOUR = 3_600_000L;
    private static final long DAY = 24L * HOUR;

    private static final String SUMMARY = """
            SELECT c.id, c.title, c.subject, c.status, c.max_per_hour, c.max_per_day, c.throttle_enabled,
                   c.created_at, c.scheduled_at, c.created_by, c.queued_by,
                   COUNT(r.id) AS total,
                   COUNT(CASE WHEN r.status = 'PENDING' THEN 1 END) AS pending,
                   COUNT(CASE WHEN r.status = 'SENDING' THEN 1 END) AS sending,
                   COUNT(CASE WHEN r.status = 'ACCEPTED' THEN 1 END) AS accepted,
                   COUNT(CASE WHEN r.status = 'REVIEW' THEN 1 END) AS review,
                   COUNT(CASE WHEN r.status = 'SKIPPED' THEN 1 END) AS skipped,
                   COUNT(CASE WHEN r.status = 'SKIPPED' AND r.note LIKE 'Invalid email in CSV row %' THEN 1 END) AS import_skipped
            FROM zmm_mm_campaign c LEFT JOIN zmm_mm_recipient r ON r.campaign_id = c.id
            """;
    private static final String GROUP = """
             GROUP BY c.id, c.title, c.subject, c.status, c.max_per_hour, c.max_per_day, c.throttle_enabled,
                      c.created_at, c.scheduled_at, c.created_by, c.queued_by
            """;

    private static final RowMapper<Summary> SUMMARY_ROW = (rs, row) -> {
        long scheduledRaw = rs.getLong("scheduled_at");
        Long scheduledAt = rs.wasNull() ? null : scheduledRaw;
        return new Summary(
                rs.getLong("id"),
                rs.getString("title"),
                rs.getString("subject"),
                rs.getString("status"),
                rs.getInt("max_per_hour"),
                rs.getInt("max_per_day"),
                rs.getInt("throttle_enabled") == 1,
                rs.getLong("created_at"),
                scheduledAt,
                rs.getString("created_by"),
                rs.getString("queued_by"),
                rs.getInt("total"),
                rs.getInt("pending"),
                rs.getInt("sending"),
                rs.getInt("accepted"),
                rs.getInt("review"),
                rs.getInt("skipped"),
                rs.getInt("import_skipped"));
    };

    private final JdbcTemplate db;
    private final DeliverySettings settings;

    CampaignStore(JdbcTemplate db, DeliverySettings settings) {
        this.db = db;
        this.settings = settings;
    }

    record InvalidRow(long number, String email) {
        String storedEmail() {
            // Oracle treats empty strings as NULL. Never truncate an invalid address into a valid one.
            if (email == null || email.isBlank()) return "[blank]";
            if (email.length() > 320) return "[address too long]";
            return email;
        }
    }

    @Transactional
    public long create(String title, String subject, String html, int maxPerHour, int maxPerDay,
                       boolean throttleEnabled, List<String> recipients, String actor) {
        return create(title, subject, html, maxPerHour, maxPerDay, throttleEnabled, recipients, List.of(), actor);
    }

    @Transactional
    public long create(
            String title,
            String subject,
            String html,
            int maxPerHour,
            int maxPerDay,
            boolean throttleEnabled,
            List<String> recipients,
            List<InvalidRow> invalid,
            String actor) {
        validateLimits(maxPerHour, maxPerDay);
        var key = new GeneratedKeyHolder();
        db.update(connection -> {
            var statement = connection.prepareStatement("""
                    INSERT INTO zmm_mm_campaign
                        (title, subject, html, status, max_per_hour, max_per_day, created_at, created_by, throttle_enabled)
                    VALUES (?, ?, ?, 'DRAFT', ?, ?, ?, ?, ?)
                    """, new String[]{"ID"});
            statement.setString(1, title);
            statement.setString(2, subject);
            statement.setClob(3, new StringReader(html));
            statement.setInt(4, maxPerHour);
            statement.setInt(5, maxPerDay);
            statement.setLong(6, System.currentTimeMillis());
            statement.setString(7, normalizeActor(actor));
            statement.setInt(8, throttleEnabled ? 1 : 0);
            return statement;
        }, key);
        long id = Objects.requireNonNull(key.getKey()).longValue();
        db.batchUpdate("INSERT INTO zmm_mm_recipient (campaign_id, email, status) VALUES (?, ?, 'PENDING')",
                recipients, INSERT_BATCH_SIZE, (statement, email) -> {
                    statement.setLong(1, id);
                    statement.setString(2, email);
                });
        if (!invalid.isEmpty()) {
            db.batchUpdate("""
                    INSERT INTO zmm_mm_recipient (campaign_id, email, status, note)
                    VALUES (?, ?, 'SKIPPED', ?)
                    """, invalid, INSERT_BATCH_SIZE, (statement, row) -> {
                statement.setLong(1, id);
                statement.setString(2, row.storedEmail());
                statement.setString(3, "Invalid email in CSV row " + row.number());
            });
        }
        return id;
    }

    @Transactional
    public void update(long id, String title, String subject, String html, int maxPerHour, int maxPerDay, Boolean throttleEnabled) {
        validateLimits(maxPerHour, maxPerDay);
        String status = lockCampaign(id);
        if ("QUEUED".equals(status)) {
            throw new IllegalArgumentException("Pause the campaign before modifying its settings or message.");
        }
        if (!"DRAFT".equals(status) && !"PAUSED".equals(status)) {
            throw new IllegalArgumentException("Only draft or paused campaigns can be modified.");
        }
        db.update(connection -> {
            var statement = connection.prepareStatement("""
                    UPDATE zmm_mm_campaign
                       SET title = ?, subject = ?, html = ?, max_per_hour = ?, max_per_day = ?,
                           throttle_enabled = COALESCE(?, throttle_enabled)
                     WHERE id = ?
                    """);
            statement.setString(1, title);
            statement.setString(2, subject);
            statement.setClob(3, new StringReader(html));
            statement.setInt(4, maxPerHour);
            statement.setInt(5, maxPerDay);
            statement.setObject(6, throttleEnabled == null ? null : (throttleEnabled ? 1 : 0), java.sql.Types.INTEGER);
            statement.setLong(7, id);
            return statement;
        });
    }

    List<Summary> summaries() {
        return db.query(SUMMARY + GROUP + " ORDER BY c.id DESC", SUMMARY_ROW);
    }

    @Transactional(readOnly = true, isolation = Isolation.READ_COMMITTED)
    public Detail detail(long id, boolean includeHtml) {
        Summary summary = db.query(SUMMARY + " WHERE c.id = ? " + GROUP, SUMMARY_ROW, id).stream().findFirst()
                .orElseThrow(CampaignNotFound::new);
        String html = includeHtml
                ? db.queryForObject("SELECT html FROM zmm_mm_campaign WHERE id = ?", String.class, id)
                : null;
        List<Recipient> reviewRecipients = summary.review() > 0
                ? db.query("""
                        SELECT id, email, status, note FROM zmm_mm_recipient
                        WHERE campaign_id = ? AND status = 'REVIEW'
                        ORDER BY id FETCH FIRST ? ROWS ONLY
                        """,
                        (rs, row) -> new Recipient(rs.getLong(1), rs.getString(2), rs.getString(3), rs.getString(4)),
                        id, MAX_REVIEW_PREVIEW)
                : List.of();
        Rate rate = computeRate(id, summary.maxPerHour(), summary.maxPerDay(), System.currentTimeMillis(), summary.throttleEnabled());
        return new Detail(summary, html, reviewRecipients, rate);
    }

    @Transactional
    public void changeStatus(long id, String action, Long scheduledAt, String actor) {
        String status = lockCampaign(id);
        long now = System.currentTimeMillis();
        switch (action) {
            case "start-now", "schedule", "queue" -> {
                DeliverySettings.Snapshot snap = settings.snapshot("");
                if (snap.allEmailsDisabled()) {
                    throw new IllegalArgumentException("Email delivery is disabled.");
                }
                if (!snap.smtpConfigured()) {
                    throw new IllegalArgumentException(
                            "Configure MASSMAILER_SMTP_HOST and MASSMAILER_FROM_EMAIL before queueing a campaign.");
                }
                if (!status.equals("DRAFT") && !status.equals("PAUSED")) {
                    throw new IllegalArgumentException("Only draft or paused campaigns can be queued.");
                }
                if (!hasRecipients(id, "PENDING")) {
                    throw new IllegalArgumentException("No pending recipients. Resolve any remaining reviews first.");
                }
                long effectiveTime;
                if ("schedule".equals(action)) {
                    if (scheduledAt == null || scheduledAt <= now) {
                        throw new IllegalArgumentException("Choose a future date and time to schedule, or use Start Now.");
                    }
                    effectiveTime = scheduledAt;
                } else if ("start-now".equals(action)) {
                    effectiveTime = now;
                } else {
                    effectiveTime = scheduledAt == null ? now : scheduledAt;
                }
                db.update("UPDATE zmm_mm_campaign SET status = 'QUEUED', scheduled_at = ?, queued_by = ? WHERE id = ?",
                        effectiveTime,
                        normalizeActor(actor),
                        id);
                completeIfFinished(id);
            }
            case "pause" -> {
                if (!status.equals("QUEUED")) {
                    throw new IllegalArgumentException("Only a queued campaign can be paused.");
                }
                db.update("UPDATE zmm_mm_campaign SET status = 'PAUSED' WHERE id = ?", id);
            }
            case "retry-review", "skip-review" -> {
                if (!status.equals("PAUSED") || !hasRecipients(id, "REVIEW")) {
                    throw new IllegalArgumentException("This campaign has no recipients to review.");
                }
                boolean retry = action.equals("retry-review");
                db.update("""
                        UPDATE zmm_mm_recipient SET status = ?, note = ?
                        WHERE campaign_id = ? AND status = 'REVIEW'
                        """, retry ? "PENDING" : "SKIPPED", retry ? null : "Skipped after review", id);
                completeIfFinished(id);
            }
            default -> throw new IllegalArgumentException("Unknown campaign action.");
        }
    }

    @Transactional
    public void delete(long id) {
        String status = lockCampaign(id);
        if ("QUEUED".equals(status) || hasRecipients(id, "SENDING")) {
            throw new IllegalArgumentException("Pause the campaign before deleting it.");
        }
        db.update("DELETE FROM zmm_mm_recipient WHERE campaign_id = ?", id);
        db.update("DELETE FROM zmm_mm_send_attempt WHERE campaign_id = ?", id);
        db.update("DELETE FROM zmm_mm_campaign WHERE id = ?", id);
    }

    /** Overall system throughput across all campaigns (shown on the Dashboard overview). */
    Rate rate(long now) {
        return computeRate(null, settings.maxPerHour(), settings.maxPerDay(), now, false);
    }

    /** Per-campaign rolling rate & spacing evaluation. */
    Rate campaignRate(long campaignId, int maxPerHour, int maxPerDay, long now) {
        return computeRate(campaignId, maxPerHour, maxPerDay, now, true);
    }

    private Rate computeRate(Long campaignId, int maxPerHour, int maxPerDay, long now, boolean throttled) {
        int safeHourMax = Math.max(1, maxPerHour);
        int safeDayMax = Math.max(1, maxPerDay);
        Rate recent;
        if (campaignId == null) {
            recent = db.queryForObject("""
                    SELECT COUNT(*) AS day_count, MAX(attempted_at) AS last_attempt,
                           COUNT(CASE WHEN attempted_at > ? THEN 1 END) AS hour_count
                    FROM zmm_mm_send_attempt WHERE attempted_at > ?
                    """, (rs, row) -> {
                long spacing = (HOUR + safeHourMax - 1) / safeHourMax;
                long lastAttempt = rs.getLong("last_attempt");
                long earliest = rs.wasNull() ? now : Math.max(now, lastAttempt + spacing);
                return new Rate(rs.getInt("hour_count"), rs.getInt("day_count"), earliest);
            }, now - HOUR, now - DAY);
        } else {
            recent = db.queryForObject("""
                    SELECT COUNT(*) AS day_count, MAX(attempted_at) AS last_attempt,
                           COUNT(CASE WHEN attempted_at > ? THEN 1 END) AS hour_count
                    FROM zmm_mm_send_attempt WHERE campaign_id = ? AND attempted_at > ?
                    """, (rs, row) -> {
                long spacing = (HOUR + safeHourMax - 1) / safeHourMax;
                long lastAttempt = rs.getLong("last_attempt");
                long earliest = rs.wasNull() ? now : Math.max(now, lastAttempt + spacing);
                return new Rate(rs.getInt("hour_count"), rs.getInt("day_count"), earliest);
            }, now - HOUR, campaignId, now - DAY);
        }

        if (!throttled) return new Rate(recent.hour(), recent.day(), now);
        long next = recent.nextAttemptAt();
        if (recent.hour() >= safeHourMax) {
            next = Math.max(next, nextWindowSlot(campaignId, now, HOUR, safeHourMax));
        }
        if (recent.day() >= safeDayMax) {
            next = Math.max(next, nextWindowSlot(campaignId, now, DAY, safeDayMax));
        }
        return new Rate(recent.hour(), recent.day(), next);
    }

    private long nextWindowSlot(Long campaignId, long now, long window, int limit) {
        Long closingAttempt;
        if (campaignId == null) {
            closingAttempt = db.queryForObject("""
                    SELECT attempted_at FROM zmm_mm_send_attempt WHERE attempted_at > ?
                    ORDER BY attempted_at DESC OFFSET ? ROWS FETCH NEXT 1 ROW ONLY
                    """, Long.class, now - window, limit - 1);
        } else {
            closingAttempt = db.queryForObject("""
                    SELECT attempted_at FROM zmm_mm_send_attempt WHERE campaign_id = ? AND attempted_at > ?
                    ORDER BY attempted_at DESC OFFSET ? ROWS FETCH NEXT 1 ROW ONLY
                    """, Long.class, campaignId, now - window, limit - 1);
        }
        return Objects.requireNonNull(closingAttempt) + window;
    }

    @Transactional
    public Work claim(long now) {
        List<Long> candidates = db.queryForList("""
                SELECT id FROM zmm_mm_campaign
                 WHERE status = 'QUEUED' AND scheduled_at <= ?
                 ORDER BY scheduled_at, id
                """, Long.class, now);

        for (long id : candidates) {
            var candidate = db.query("""
                    SELECT max_per_hour, max_per_day, throttle_enabled FROM zmm_mm_campaign
                     WHERE id = ? AND status = 'QUEUED' AND scheduled_at <= ? FOR UPDATE
                    """, (rs, row) -> new CandidateCampaign(rs.getInt(1), rs.getInt(2), rs.getInt(3) == 1),
                    id, now).stream().findFirst().orElse(null);
            if (candidate == null || (candidate.throttleEnabled()
                    && campaignRate(id, candidate.maxPerHour(), candidate.maxPerDay(), now).nextAttemptAt() > now)) {
                continue;
            }
            Work work = db.query("""
                    SELECT r.id, r.email, c.subject, c.html
                    FROM zmm_mm_recipient r JOIN zmm_mm_campaign c ON c.id = r.campaign_id
                    WHERE r.campaign_id = ? AND c.scheduled_at <= ? AND r.status = 'PENDING'
                    ORDER BY r.id FETCH FIRST 1 ROW ONLY
                    """,
                    (rs, row) -> new Work(id, rs.getLong(1), rs.getString(2), rs.getString(3), rs.getString(4), candidate.throttleEnabled()),
                    id, now)
                    .stream().findFirst().orElse(null);
            if (work == null) {
                completeIfFinished(id);
                continue;
            }
            try {
                DeliverySettings.validateEmail(work.email());
            } catch (IllegalArgumentException invalid) {
                skipInvalid(work, "Invalid email address");
                continue;
            }
            db.update("UPDATE zmm_mm_recipient SET status = 'SENDING' WHERE id = ?", work.recipientId());
            db.update("INSERT INTO zmm_mm_send_attempt (campaign_id, attempted_at) VALUES (?, ?)",
                    id, System.currentTimeMillis());
            return work;
        }
        return null;
    }

    @Transactional
    public void skipInvalid(Work work, String reason) {
        lockCampaign(work.campaignId());
        db.update("UPDATE zmm_mm_recipient SET status = 'SKIPPED', note = ? WHERE id = ?", reason, work.recipientId());
        completeIfFinished(work.campaignId());
    }

    @Transactional
    public void finish(Work work, String failure, boolean pauseCampaign) {
        lockCampaign(work.campaignId());
        db.update("UPDATE zmm_mm_recipient SET status = ?, note = ? WHERE id = ?",
                failure == null ? "ACCEPTED" : "REVIEW", failure, work.recipientId());
        if (pauseCampaign) {
            db.update("UPDATE zmm_mm_campaign SET status = 'PAUSED' WHERE id = ?", work.campaignId());
        } else {
            completeIfFinished(work.campaignId());
        }
    }

    @Transactional
    public void recoverInterrupted() {
        db.update("""
                UPDATE zmm_mm_campaign SET status = 'PAUSED' WHERE id IN
                    (SELECT campaign_id FROM zmm_mm_recipient WHERE status = 'SENDING')
                """);
        db.update("""
                UPDATE zmm_mm_recipient
                   SET status = 'REVIEW', note = 'The application stopped during the SMTP attempt.'
                 WHERE status = 'SENDING'
                """);
    }

    private String lockCampaign(long id) {
        return db.queryForList("SELECT status FROM zmm_mm_campaign WHERE id = ? FOR UPDATE", String.class, id)
                .stream().findFirst().orElseThrow(CampaignNotFound::new);
    }

    private boolean hasRecipients(long id, String status) {
        Integer count = db.queryForObject("""
                SELECT COUNT(*) FROM zmm_mm_recipient WHERE campaign_id = ? AND status = ?
                """, Integer.class, id, status);
        return count != null && count > 0;
    }

    private void completeIfFinished(long id) {
        db.update("""
                UPDATE zmm_mm_campaign SET status = CASE WHEN EXISTS
                    (SELECT 1 FROM zmm_mm_recipient WHERE campaign_id = ? AND status = 'REVIEW')
                    THEN 'PAUSED' ELSE 'COMPLETE' END
                WHERE id = ? AND NOT EXISTS
                    (SELECT 1 FROM zmm_mm_recipient WHERE campaign_id = ? AND status IN ('PENDING', 'SENDING'))
                """, id, id, id);
    }

    static void validateLimits(int maxPerHour, int maxPerDay) {
        if (maxPerHour < 1 || maxPerHour > 1_000_000 || maxPerDay < 1 || maxPerDay > 10_000_000) {
            throw new IllegalArgumentException(
                    "Hourly limit must be 1 to 1,000,000 and daily limit must be 1 to 10,000,000.");
        }
    }

    private static String normalizeActor(String actor) {
        if (actor == null || actor.isBlank()) {
            return "SYSTEM";
        }
        String trimmed = actor.trim();
        return trimmed.length() > 128 ? trimmed.substring(0, 128) : trimmed;
    }

    private record CandidateCampaign(int maxPerHour, int maxPerDay, boolean throttleEnabled) {}

    record Summary(
            long id,
            String title,
            String subject,
            String status,
            int maxPerHour,
            int maxPerDay,
            boolean throttleEnabled,
            long createdAt,
            Long scheduledAt,
            String createdBy,
            String queuedBy,
            int total,
            int pending,
            int sending,
            int accepted,
            int review,
            int skipped,
            int importSkipped) {}

    record Recipient(long id, String email, String status, String note) {}
    record Detail(Summary campaign, String html, List<Recipient> reviewRecipients, Rate campaignRate) {}
    record Rate(int hour, int day, long nextAttemptAt) {}
    record Work(long campaignId, long recipientId, String email, String subject, String html, boolean throttleEnabled) {}
    static class CampaignNotFound extends RuntimeException {}
}
