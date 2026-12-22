package com.massmailer.web;

import jakarta.annotation.PreDestroy;
import java.lang.management.ManagementFactory;
import java.net.InetAddress;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.annotation.DependsOn;
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Multi-Tomcat cluster-safe worker lease backed by {@code AMPS_MM_INSTANCE}.
 * <p>
 * Unlike the original {@code OracleQueueLock} (which held a pooled JDBC connection open for the
 * lifetime of the JVM and caused {@code ORA-00054} startup failures on a second Tomcat node),
 * this lease uses short pooled {@code UPDATE} statements so {@code massmailer.war} can run
 * active-active across {@code ocasvrppap1} and {@code ocasvrppap2} while guaranteeing only one
 * node dispatches queued emails at a time.
 */
@Component
@DependsOn("massMailerSchemaInitializer")
class OracleWorkerLease {
    private static final Logger LOG = LoggerFactory.getLogger(OracleWorkerLease.class);
    private static final long SAFETY_MARGIN_MS = 5_000L;

    private final JdbcTemplate jdbc;
    private final MassMailerSchemaInitializer schemaInitializer;
    private final CampaignStore store;
    private final long leaseDurationMs;
    private final String nodeId;

    private final AtomicBoolean started = new AtomicBoolean(false);
    private volatile long heldUntilMs = 0L;
    private volatile boolean leader = false;

    OracleWorkerLease(
            JdbcTemplate jdbc,
            MassMailerSchemaInitializer schemaInitializer,
            CampaignStore store,
            @Value("${massmailer.lease-duration-ms:45000}") long leaseDurationMs) {
        this.jdbc = jdbc;
        this.schemaInitializer = schemaInitializer;
        this.store = store;
        this.leaseDurationMs = Math.max(15_000L, leaseDurationMs);
        this.nodeId = buildNodeId();
    }

    @EventListener(ApplicationReadyEvent.class)
    void onReady() {
        started.set(true);
        renewLease();
    }

    @Scheduled(fixedDelayString = "${massmailer.lease-renew-ms:15000}")
    synchronized void renewLease() {
        if (!started.get()) {
            return;
        }
        long now = System.currentTimeMillis();
        long until = now + leaseDurationMs;
        try {
            int updated = attemptUpdate(now, until);
            if (updated == 0) {
                Integer rowCount = jdbc.queryForObject(
                        "SELECT COUNT(*) FROM amps_mm_instance WHERE id = 1", Integer.class);
                if (rowCount != null && rowCount == 0) {
                    schemaInitializer.ensureSeedRow();
                    updated = attemptUpdate(now, until);
                }
            }
            if (updated == 1) {
                boolean newlyAcquired = !leader;
                if (newlyAcquired) {
                    LOG.info("Acquired Zephon Mass Mailer worker lease as node '{}'; checking interrupted sends", nodeId);
                    store.recoverInterrupted();
                }
                heldUntilMs = until;
                leader = true;
            } else {
                if (leader) {
                    LOG.warn("Relinquished Zephon Mass Mailer worker lease on node '{}'", nodeId);
                }
                heldUntilMs = 0L;
                leader = false;
            }
        } catch (RuntimeException ex) {
            LOG.warn("Unable to renew Zephon Mass Mailer worker lease on node '{}': {}", nodeId, ex.getMessage());
            if (System.currentTimeMillis() + SAFETY_MARGIN_MS >= heldUntilMs) {
                leader = false;
            }
        }
    }

    private int attemptUpdate(long now, long until) {
        return jdbc.update("""
                UPDATE amps_mm_instance
                   SET owner_node = ?, lease_until = ?, updated_at = ?
                 WHERE id = 1
                   AND (owner_node IS NULL OR owner_node = ? OR lease_until <= ?)
                """, nodeId, until, now, nodeId, now);
    }

    boolean hasActiveLease() {
        return leader && (System.currentTimeMillis() + SAFETY_MARGIN_MS < heldUntilMs);
    }

    String nodeId() {
        return nodeId;
    }

    String currentOwner() {
        try {
            long now = System.currentTimeMillis();
            return jdbc.query("""
                    SELECT owner_node, lease_until FROM amps_mm_instance WHERE id = 1
                    """, rs -> {
                if (!rs.next()) {
                    return "";
                }
                String owner = rs.getString(1);
                long until = rs.getLong(2);
                return (owner != null && !owner.isBlank() && until > now) ? owner : "";
            });
        } catch (RuntimeException ex) {
            return leader ? nodeId : "";
        }
    }

    @PreDestroy
    synchronized void release() {
        started.set(false);
        if (!leader) {
            return;
        }
        leader = false;
        heldUntilMs = 0L;
        try {
            jdbc.update("""
                    UPDATE amps_mm_instance
                       SET owner_node = NULL, lease_until = 0, updated_at = ?
                     WHERE id = 1 AND owner_node = ?
                    """, System.currentTimeMillis(), nodeId);
            LOG.info("Released Zephon Mass Mailer worker lease for node '{}'", nodeId);
        } catch (RuntimeException ex) {
            LOG.debug("Could not release worker lease cleanly during shutdown: {}", ex.getMessage());
        }
    }

    private static String buildNodeId() {
        String host = "unknown-host";
        try {
            host = InetAddress.getLocalHost().getHostName();
        } catch (Exception ignored) {
        }
        String jvm = ManagementFactory.getRuntimeMXBean().getName();
        String shortId = UUID.randomUUID().toString().substring(0, 8);
        String raw = host + ":" + jvm + ":" + shortId;
        return raw.length() > 120 ? raw.substring(0, 120) : raw;
    }
}

