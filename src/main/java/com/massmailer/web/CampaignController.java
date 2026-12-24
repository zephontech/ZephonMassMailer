package com.massmailer.web;

import java.io.IOException;
import java.io.InputStreamReader;
import java.io.PushbackReader;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.apache.commons.csv.CSVFormat;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MaxUploadSizeExceededException;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/api")
class CampaignController {
    private final CampaignStore store;
    private final DeliverySettings settings;
    private final CampaignMailSender mailSender;
    private final OracleWorkerLease workerLease;
    private final MassMailerAccess access;

    CampaignController(
            CampaignStore store,
            DeliverySettings settings,
            CampaignMailSender mailSender,
            OracleWorkerLease workerLease,
            MassMailerAccess access) {
        this.store = store;
        this.settings = settings;
        this.mailSender = mailSender;
        this.workerLease = workerLease;
        this.access = access;
    }

    @GetMapping("/dashboard")
    Dashboard dashboard() {
        return new Dashboard(
                store.summaries(),
                settings.snapshot(workerLease.currentOwner()),
                store.rate(System.currentTimeMillis()),
                access.currentActor(),
                access.canEdit());
    }

    @GetMapping("/campaigns/{id}")
    CampaignStore.Detail detail(
            @PathVariable long id,
            @RequestParam(defaultValue = "true") boolean includeHtml) {
        return store.detail(id, includeHtml);
    }

    @PostMapping("/campaigns")
    @ResponseStatus(HttpStatus.CREATED)
    CreateResult create(
            @RequestParam String title,
            @RequestParam String subject,
            @RequestParam String html,
            @RequestParam(required = false) Integer maxPerHour,
            @RequestParam(required = false) Integer maxPerDay,
            @RequestParam(defaultValue = "true") boolean throttleEnabled,
            @RequestParam MultipartFile recipients) {
        requireEditPermission();
        validateHtml(html);
        int effectiveHour = maxPerHour != null ? maxPerHour : settings.maxPerHour();
        int effectiveDay = maxPerDay != null ? maxPerDay : settings.maxPerDay();
        CampaignStore.validateLimits(effectiveHour, effectiveDay);
        RecipientImport imported = parseRecipients(recipients);
        if (imported.emails().isEmpty()) {
            throw new IllegalArgumentException(imported.invalid().isEmpty() ? "Add at least one recipient to the CSV."
                    : "No valid recipients found. Invalid email rows: " + imported.invalid().size() + ". Check the email column.");
        }
        long id = store.create(
                requiredLine(title, "Campaign name", 160),
                requiredLine(subject, "Subject", 250),
                html,
                effectiveHour,
                effectiveDay,
                throttleEnabled,
                imported.emails(), imported.invalid(),
                access.currentActor());
        return new CreateResult(id, imported.invalid().size(),
                imported.invalid().stream().limit(10).map(CampaignStore.InvalidRow::number).toList());
    }

    @PutMapping("/campaigns/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void update(@PathVariable long id, @RequestBody UpdateCampaignRequest req) {
        requireEditPermission();
        validateHtml(req.html());
        if (req.maxPerHour() == null || req.maxPerDay() == null) {
            throw new IllegalArgumentException("Enter both hourly and daily throttling limits.");
        }
        CampaignStore.validateLimits(req.maxPerHour(), req.maxPerDay());
        store.update(
                id,
                requiredLine(req.title(), "Campaign name", 160),
                requiredLine(req.subject(), "Subject", 250),
                req.html(),
                req.maxPerHour(),
                req.maxPerDay(), req.throttleEnabled());
    }

    @PostMapping("/campaigns/{id}/actions")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void action(@PathVariable long id, @RequestBody Action action) {
        requireEditPermission();
        store.changeStatus(
                id,
                requiredLine(action.action(), "Action", 30),
                action.scheduledAt(),
                access.currentActor());
    }

    @DeleteMapping("/campaigns/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void delete(@PathVariable long id) {
        requireEditPermission();
        store.delete(id);
    }

    @PostMapping("/test-email")
    Map<String, String> sendComposeTestEmail(@RequestBody ComposeTestEmailRequest req) {
        requireEditPermission();
        String recipient = requiredLine(req.to(), "Test recipient email", 320);
        DeliverySettings.validateEmail(recipient);
        String subject = requiredLine(req.subject(), "Subject", 250);
        validateHtml(req.html());
        return dispatchTestEmail(recipient, subject, req.html());
    }

    @PostMapping("/campaigns/{id}/test-email")
    Map<String, String> sendCampaignTestEmail(@PathVariable long id, @RequestBody CampaignTestEmailRequest req) {
        requireEditPermission();
        String recipient = requiredLine(req.to(), "Test recipient email", 320);
        DeliverySettings.validateEmail(recipient);
        CampaignStore.Detail detail = store.detail(id, true);
        return dispatchTestEmail(recipient, detail.campaign().subject(), detail.html());
    }

    private Map<String, String> dispatchTestEmail(String recipient, String rawSubject, String html) {
        DeliverySettings.Snapshot snap = settings.snapshot("");
        if (snap.allEmailsDisabled()) {
            throw new IllegalArgumentException("Email delivery is disabled.");
        }
        if (!snap.smtpConfigured()) {
            throw new IllegalArgumentException("Configure SMTP host and sender address before sending a test email.");
        }
        String prefixed = rawSubject.regionMatches(true, 0, "[TEST]", 0, 6)
                ? rawSubject
                : "[TEST] " + rawSubject;
        if (prefixed.length() > 250) {
            prefixed = prefixed.substring(0, 250);
        }
        try {
            mailSender.sendHtml(recipient, prefixed, html);
        } catch (Exception ex) {
            throw new ResponseStatusException(
                    HttpStatus.BAD_GATEWAY,
                    "Failed to send test email via " + snap.smtpHost() + ":" + snap.smtpPort() + " - check server logs.");
        }
        String msg = snap.overrideEnabled()
                ? "Test email sent to the configured redirect addresses."
                : "Test email sent to " + recipient + ".";
        return Map.of("message", msg);
    }

    private static void validateHtml(String html) {
        if (html == null || html.isBlank() || html.length() > 2_000_000) {
            throw new IllegalArgumentException("Enter an HTML message of up to 2 million characters.");
        }
    }

    private void requireEditPermission() {
        if (!access.canEdit()) {
            throw new ResponseStatusException(
                    HttpStatus.FORBIDDEN,
                    "Read-only access: campaign changes require full administrator permission.");
        }
    }

    @ExceptionHandler(IllegalArgumentException.class)
    @ResponseStatus(HttpStatus.BAD_REQUEST)
    Map<String, String> invalid(IllegalArgumentException exception) {
        return Map.of("message", exception.getMessage());
    }

    @ExceptionHandler(CampaignStore.CampaignNotFound.class)
    @ResponseStatus(HttpStatus.NOT_FOUND)
    Map<String, String> notFound() {
        return Map.of("message", "That campaign does not exist.");
    }

    @ExceptionHandler(MaxUploadSizeExceededException.class)
    @ResponseStatus(HttpStatus.PAYLOAD_TOO_LARGE)
    Map<String, String> tooLarge() {
        return Map.of("message", "The CSV file or combined campaign upload is too large.");
    }

    private static String requiredLine(String value, String label, int limit) {
        if (value == null || value.isBlank() || value.strip().length() > limit
                || value.indexOf('\n') >= 0 || value.indexOf('\r') >= 0) {
            throw new IllegalArgumentException(label + " must be 1 to " + limit + " characters on one line.");
        }
        return value.strip();
    }

    @PostMapping("/email-validation")
    RecipientImport validateRecipients(@RequestParam MultipartFile recipients) {
        requireEditPermission();
        return parseRecipients(recipients);
    }

    record CreateResult(long id, int invalidCount, List<Long> invalidRows) {}
    record RecipientImport(List<String> emails, List<CampaignStore.InvalidRow> invalid, int duplicates) {}

    private static RecipientImport parseRecipients(MultipartFile file) {
        int duplicates = 0;
        List<CampaignStore.InvalidRow> invalid = new java.util.ArrayList<>();
        Map<String, String> addresses = new LinkedHashMap<>();
        CSVFormat format = CSVFormat.DEFAULT.builder().setHeader().setSkipHeaderRecord(true)
                .setIgnoreHeaderCase(true).setTrim(true).build();
        try (var reader = new PushbackReader(new InputStreamReader(file.getInputStream(), StandardCharsets.UTF_8))) {
            int first = reader.read();
            if (first != -1 && first != '\ufeff') {
                reader.unread(first);
            }
            try (var csv = format.parse(reader)) {
                if (csv.getHeaderNames().stream().noneMatch("email"::equalsIgnoreCase)) {
                    throw new IllegalArgumentException("The CSV needs a column named email.");
                }
                for (var row : csv) {
                    if (!row.isConsistent()) {
                        throw new IllegalArgumentException("CSV recipient row " + row.getRecordNumber() + " has the wrong number of columns.");
                    }
                    String email = row.get("email");
                    try {
                        DeliverySettings.validateEmail(email);
                    } catch (IllegalArgumentException exception) {
                        invalid.add(new CampaignStore.InvalidRow(row.getRecordNumber(), email));
                        continue;
                    }
                    if (addresses.putIfAbsent(email.toLowerCase(Locale.ROOT), email) != null) {
                        duplicates++;
                    }
                }
            }
        } catch (IOException | UncheckedIOException | IllegalStateException exception) {
            throw new IllegalArgumentException("Could not read the recipient CSV. Check its format and UTF-8 encoding.");
        }
        return new RecipientImport(List.copyOf(addresses.values()), invalid, duplicates);
    }

    record Action(String action, Long scheduledAt) {}
    record UpdateCampaignRequest(String title, String subject, String html, Integer maxPerHour, Integer maxPerDay, Boolean throttleEnabled) {}
    record ComposeTestEmailRequest(String to, String subject, String html) {}
    record CampaignTestEmailRequest(String to) {}
    record Dashboard(
            List<CampaignStore.Summary> campaigns,
            DeliverySettings.Snapshot settings,
            CampaignStore.Rate rate,
            String currentUser,
            boolean canEdit) {}
}
