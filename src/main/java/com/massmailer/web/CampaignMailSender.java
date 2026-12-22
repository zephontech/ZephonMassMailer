package com.massmailer.web;

import jakarta.mail.internet.InternetAddress;
import jakarta.mail.internet.MimeMessage;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Properties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.mail.javamail.JavaMailSenderImpl;
import org.springframework.mail.javamail.MimeMessageHelper;
import org.springframework.stereotype.Service;
import org.springframework.web.util.HtmlUtils;

@Service
class CampaignMailSender {
    private static final Logger LOG = LoggerFactory.getLogger(CampaignMailSender.class);

    private final DeliverySettings settings;
    private final boolean smtpDebug;

    private volatile CampaignSmimeSigner cachedSigner;
    @Value("${massmailer.signing.keystore:}") private String keystorePath;
    @Value("${massmailer.signing.alias:}") private String alias;
    @Value("${massmailer.signing.password:}") private String signingPassword;

    CampaignMailSender(
            DeliverySettings settings,
            @Value("${massmailer.smtp.debug:false}") boolean smtpDebug) {
        this.settings = settings;
        this.smtpDebug = smtpDebug;
    }

    void sendHtml(String recipientEmail, String subject, String htmlBody) throws Exception {
        DeliverySettings.Snapshot snap = settings.snapshot("");
        if (snap.allEmailsDisabled()) {
            throw new IllegalStateException("Email delivery is disabled.");
        }
        if (!snap.smtpConfigured()) {
            throw new IllegalStateException("SMTP host or sender address is not configured.");
        }

        List<String> recipients = List.of(recipientEmail);
        String effectiveHtml = htmlBody == null ? "" : htmlBody;
        if (snap.overrideEnabled()) {
            effectiveHtml = appendOverrideBanner(effectiveHtml, recipients);
            recipients = settings.redirectTo();
        }

        JavaMailSenderImpl sender = buildJavaMailSender(snap);
        MimeMessage mimeMessage = sender.createMimeMessage();
        MimeMessageHelper helper = new MimeMessageHelper(mimeMessage, false, StandardCharsets.UTF_8.name());
        helper.setFrom(new InternetAddress(snap.fromEmail()));
        helper.setTo(recipients.toArray(new String[0]));
        helper.setSubject(subject);
        helper.setText(effectiveHtml, true);

        if (snap.signingEnabled()) {
            signer().signInPlace(mimeMessage);
        }

        dispatch(sender, mimeMessage);
        LOG.info("Campaign email sent to={} subject='{}' via {}:{} (auth={}, override={}, signed={})",
                recipients, subject, snap.smtpHost(), snap.smtpPort(),
                snap.smtpAuthEnabled(), snap.overrideEnabled(), snap.signingEnabled());
    }

    protected void dispatch(JavaMailSenderImpl sender, MimeMessage mimeMessage) {
        sender.send(mimeMessage);
    }

    private JavaMailSenderImpl buildJavaMailSender(DeliverySettings.Snapshot snap) {
        JavaMailSenderImpl sender = new JavaMailSenderImpl();
        sender.setHost(snap.smtpHost());
        sender.setPort(snap.smtpPort());
        sender.setDefaultEncoding(StandardCharsets.UTF_8.name());

        if (snap.smtpAuthEnabled()) {
            sender.setUsername(settings.smtpUsername());
            sender.setPassword(settings.smtpPassword());
        }

        Properties props = sender.getJavaMailProperties();
        props.put("mail.transport.protocol", "smtp");
        // Avoid a reverse DNS lookup for each local test connection's EHLO greeting.
        if ("127.0.0.1".equals(snap.smtpHost()) || "localhost".equalsIgnoreCase(snap.smtpHost())
                || "::1".equals(snap.smtpHost()) || "[::1]".equals(snap.smtpHost())) {
            props.setProperty("mail.smtp.localhost", "localhost");
            // Jakarta Mail also resolves the local hostname when generating Message-ID.
            props.setProperty("mail.from", snap.fromEmail());
        }
        props.put("mail.smtp.auth", String.valueOf(snap.smtpAuthEnabled()));
        props.put("mail.smtp.starttls.enable", String.valueOf(snap.startTlsEnabled()));
        props.put("mail.smtp.starttls.required", String.valueOf(snap.startTlsEnabled()));
        props.put("mail.smtp.connectiontimeout", "5000");
        props.put("mail.smtp.timeout", "15000");
        props.put("mail.smtp.writetimeout", "15000");
        props.put("mail.debug", String.valueOf(smtpDebug));
        return sender;
    }

    private synchronized CampaignSmimeSigner signer() {
        if (cachedSigner == null) {
            if (keystorePath.isBlank()) throw new IllegalStateException("Configure MASSMAILER_SIGNING_JKS.");
            cachedSigner = new CampaignSmimeSigner(keystorePath, alias, signingPassword);
        }
        return cachedSigner;
    }

    private static String appendOverrideBanner(String html, List<String> originalRecipients) {
        StringBuilder sb = new StringBuilder(html);
        sb.append("<hr><p style=\"font-family:monospace;font-size:12px;color:#555;\">")
                .append("---- This message was redirected to <strong>test recipients</strong>. ")
                .append("Original recipient(s): ");
        for (int i = 0; i < originalRecipients.size(); i++) {
            if (i > 0) {
                sb.append(", ");
            }
            sb.append(HtmlUtils.htmlEscape(originalRecipients.get(i)));
        }
        sb.append(" ----</p>");
        return sb.toString();
    }
}

