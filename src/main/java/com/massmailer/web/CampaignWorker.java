package com.massmailer.web;

import jakarta.mail.MessagingException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.mail.MailException;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
class CampaignWorker {
    private static final Logger LOG = LoggerFactory.getLogger(CampaignWorker.class);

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

    @Scheduled(fixedDelay = 500)
    void sendNext() {
        if (!workerLease.hasActiveLease() || !settings.smtpConfigured()) {
            return;
        }
        CampaignStore.Work work = store.claim(System.currentTimeMillis());
        if (work == null) {
            return;
        }

        String failure = null;
        try {
            mailSender.sendHtml(work.email(), work.subject(), work.html());
        } catch (MailException | MessagingException exception) {
            LOG.warn("Campaign {} paused after SMTP error for recipient ID {} ({}): {}",
                    work.campaignId(), work.recipientId(), exception.getClass().getSimpleName(), exception.getMessage());
            failure = "SMTP reported an error. Check server logs before retrying this recipient.";
        } catch (Exception exception) {
            LOG.warn("Campaign {} paused after delivery error for recipient ID {} ({}): {}",
                    work.campaignId(), work.recipientId(), exception.getClass().getSimpleName(), exception.getMessage());
            failure = "Email delivery reported an error. Check server logs before retrying this recipient.";
        }
        try {
            store.finish(work, failure);
        } catch (RuntimeException exception) {
            LOG.error("Could not save delivery outcome for campaign {}. Lease recovery will mark it for review.",
                    work.campaignId(), exception);
            throw exception;
        }
    }
}
