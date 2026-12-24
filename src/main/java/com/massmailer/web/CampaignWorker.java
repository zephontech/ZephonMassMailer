package com.massmailer.web;

import jakarta.annotation.PreDestroy;
import jakarta.mail.MessagingException;
import jakarta.mail.SendFailedException;
import java.util.Arrays;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.mail.MailSendException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.mail.MailException;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
class CampaignWorker {
    private static final Logger LOG = LoggerFactory.getLogger(CampaignWorker.class);

    private static final int THREADS = 5;
    private final ExecutorService deliveries = Executors.newFixedThreadPool(THREADS);
    private final Semaphore slots = new Semaphore(THREADS);

    @Value("${spring.task.scheduling.enabled:true}")
    private boolean schedulingEnabled;

    private final CampaignStore store;
    private final CampaignMailSender mailSender;
    private final DeliverySettings settings;
    private final OracleWorkerLease workerLease;

    CampaignWorker(
            CampaignStore store,
            CampaignMailSender mailSender,
            DeliverySettings settings,
            OracleWorkerLease workerLease) {
        this.store = store;
        this.mailSender = mailSender;
        this.settings = settings;
        this.workerLease = workerLease;
    }

    private static boolean relayUnavailable(Exception error) {
        for (Throwable cause = error; cause != null; cause = cause.getCause()) {
            if (cause instanceof org.springframework.mail.MailAuthenticationException
                    || cause instanceof jakarta.mail.AuthenticationFailedException
                    || cause instanceof java.net.ConnectException
                    || cause instanceof java.net.UnknownHostException
                    || cause instanceof javax.net.ssl.SSLHandshakeException) {
                return true;
            }
        }
        return false;
    }

    static boolean rejectedRecipient(Exception error, String email) {
        if (error instanceof MailSendException send) {
            return send.getFailedMessages().values().stream().anyMatch(e -> rejectedRecipient(e, email));
        }
        if (error instanceof SendFailedException failed && failed.getInvalidAddresses() != null) {
            return Arrays.stream(failed.getInvalidAddresses()).anyMatch(a -> email.equalsIgnoreCase(a.toString()));
        }
        return false;
    }

    @Scheduled(fixedRate = 200)
    void dispatch() {
        if (schedulingEnabled) fillSlots();
    }

    void fillSlots() {
        for (int i = 0; i < THREADS; i++) {
            if (sendNext().isDone()) break;
        }
    }

    private synchronized CampaignStore.Work claimNext() {
        if (deliveries.isShutdown() || !workerLease.hasActiveLease() || !settings.smtpConfigured()) {
            return null;
        }
        return store.claim(System.currentTimeMillis());
    }

    // Serialize claims, including the transaction commit. Only SMTP delivery runs in parallel.
    synchronized CompletableFuture<Void> sendNext() {
        if (!slots.tryAcquire()) {
            return CompletableFuture.completedFuture(null);
        }
        boolean submitted = false;
        try {
            CampaignStore.Work work = claimNext();
            if (work == null) {
                return CompletableFuture.completedFuture(null);
            }
            var result = CompletableFuture.runAsync(() -> {
                CampaignStore.Work current = work;
                while (current != null) {
                    deliver(current);
                    if (current.throttleEnabled()) break;
                    current = claimNext();
                }
            }, deliveries);
            submitted = true;
            return result.whenComplete((ignored, error) -> {
                slots.release();
                if (error != null) {
                    LOG.error("Delivery worker failed", error);
                }
            });
        } finally {
            if (!submitted) {
                slots.release();
            }
        }
    }

    @PreDestroy
    void shutdown() {
        synchronized (this) {
            deliveries.shutdown();
        }
        try {
            if (!deliveries.awaitTermination(35, TimeUnit.SECONDS)) {
                deliveries.shutdownNow();
            }
        } catch (InterruptedException interrupted) {
            deliveries.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }

    private void deliver(CampaignStore.Work work) {
        String failure = null;
        boolean pauseCampaign = false;
        try {
            mailSender.sendHtml(work.email(), work.subject(), work.html());
        } catch (MailException | MessagingException exception) {
            if (settings.redirectTo().isEmpty() && rejectedRecipient(exception, work.email())) {
                store.skipInvalid(work, "SMTP rejected the recipient address");
                return;
            }
            pauseCampaign = relayUnavailable(exception);
            LOG.warn("Campaign {} SMTP error for recipient ID {} ({}): {}",
                    work.campaignId(), work.recipientId(), exception.getClass().getSimpleName(), exception.getMessage());
            failure = "SMTP reported an error. Check server logs before retrying this recipient.";
        } catch (Exception exception) {
            pauseCampaign = true;
            LOG.warn("Campaign {} paused after delivery error for recipient ID {} ({}): {}",
                    work.campaignId(), work.recipientId(), exception.getClass().getSimpleName(), exception.getMessage());
            failure = "Email delivery reported an error. Check server logs before retrying this recipient.";
        }
        try {
            store.finish(work, failure, pauseCampaign);
        } catch (RuntimeException exception) {
            LOG.error("Could not save delivery outcome for campaign {}. Lease recovery will mark it for review.",
                    work.campaignId(), exception);
            throw exception;
        }
    }
}
