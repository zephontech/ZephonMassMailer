package com.massmailer.web;

import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestBuilders.formLogin;
import static org.springframework.security.test.web.servlet.response.SecurityMockMvcResultMatchers.authenticated;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.oauth2Login;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import jakarta.mail.internet.MimeMessage;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mail.javamail.JavaMailSenderImpl;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:zephon_test;MODE=Oracle;DB_CLOSE_DELAY=-1",
        "massmailer.admin.password=test-only",
        "massmailer.schema.auto-init=true",
        "massmailer.smtp.host=localhost",
        "massmailer.smtp.port=1025",
        "massmailer.from-email=sender@example.test",
        "massmailer.max-per-hour=600",
        "massmailer.max-per-day=100",
        "spring.task.scheduling.enabled=false"
})
@ActiveProfiles({"dev", "test"})
@AutoConfigureMockMvc
class MassMailerIntegrationTest {

    @TestConfiguration
    static class TestMailConfig {
        static final List<MimeMessage> SENT_MESSAGES = new ArrayList<>();

        @Bean
        @Primary
        CampaignMailSender recordingCampaignMailSender(DeliverySettings settings) {
            return new CampaignMailSender(settings, false) {
                @Override
                protected void dispatch(JavaMailSenderImpl sender, MimeMessage mimeMessage) {
                    SENT_MESSAGES.add(mimeMessage);
                }
            };
        }
    }

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private CampaignStore campaignStore;

    @Autowired
    private CampaignWorker campaignWorker;

    @Autowired
    private OracleWorkerLease primaryLease;

    @Autowired
    private MassMailerSchemaInitializer schemaInitializer;

    @BeforeEach
    void resetDatabase() {
        TestMailConfig.SENT_MESSAGES.clear();

        jdbc.update("DELETE FROM amps_mm_recipient");
        jdbc.update("DELETE FROM amps_mm_campaign");
        jdbc.update("DELETE FROM amps_mm_send_attempt");
        jdbc.update("UPDATE amps_mm_instance SET owner_node = NULL, lease_until = 0, updated_at = 0 WHERE id = 1");


    }

    @Test
    void localLoginAndApiPermissions() throws Exception {
        mockMvc.perform(formLogin().user("admin").password("test-only"))
                .andExpect(authenticated().withRoles("ADMIN"));
        mockMvc.perform(get("/api/dashboard")).andExpect(status().isUnauthorized());
        var reader = oauth2Login().authorities(new SimpleGrantedAuthority("ROLE_READER"));
        mockMvc.perform(get("/api/dashboard").with(reader))
                .andExpect(status().isOk()).andExpect(jsonPath("$.canEdit").value(false));
        mockMvc.perform(post("/api/test-email").with(reader).with(csrf())
                .header("X-MassMailer-Request", "same-origin")).andExpect(status().isForbidden());
        mockMvc.perform(post("/api/test-email").with(oauth2Login()
                .authorities(new SimpleGrantedAuthority("ROLE_ADMIN")))
                .header("X-MassMailer-Request", "same-origin")).andExpect(status().isForbidden());
    }

    @Test
    void onlyLocalSmtpUsesAnExplicitGreeting() throws Exception {
        for (String host : List.of("127.0.0.1", "localhost", "::1", "smtp.example.test")) {
            var settings = new DeliverySettings(host, 1025, "", "", false, false,
                    "sender@example.test", false, "", false, 3600, 10000);
            new CampaignMailSender(settings, false) {
                @Override
                protected void dispatch(JavaMailSenderImpl sender, MimeMessage message) {
                    String greeting = sender.getJavaMailProperties().getProperty("mail.smtp.localhost");
                    assertThat(greeting).isEqualTo(host.equals("smtp.example.test") ? null : "localhost");
                    assertThat(sender.getJavaMailProperties().getProperty("mail.from"))
                            .isEqualTo(host.equals("smtp.example.test") ? null : "sender@example.test");
                }
            }.sendHtml("recipient@example.test", "Greeting", "<p>Test</p>");
        }
    }

    @Test
    void redirectReplacesOriginalRecipient() throws Exception {
        var settings = new DeliverySettings("localhost", 1025, "", "", false, false,
                "sender@example.test", false, "qa@example.test", false, 10, 100);
        new TestMailConfig().recordingCampaignMailSender(settings)
                .sendHtml("original@example.test", "Preview", "<p>Preview</p>");
        var recipients = TestMailConfig.SENT_MESSAGES.get(0).getAllRecipients();
        assertThat(recipients).hasSize(1);
        assertThat(recipients[0].toString()).isEqualTo("qa@example.test");
    }

    @Test
    void rendersZephonHeaderAndSessionWarningForAuthorizedAdmin() throws Exception {
        MockHttpSession session = new MockHttpSession();
        session.setMaxInactiveInterval(1800);

        mockMvc.perform(get("/")
                        .session(session)
                        .with(csrf())
                        .with(oauth2Login()
                                .attributes(attrs -> attrs.put("preferred_username", "ADMIN01"))
                                .authorities(new SimpleGrantedAuthority("ROLE_ADMIN"))))
                .andExpect(status().isOk())
                .andExpect(content().string(org.hamcrest.Matchers.containsString("Zephon Mass Mailer")))
                .andExpect(content().string(org.hamcrest.Matchers.containsString("session-warning")))
                .andExpect(content().string(org.hamcrest.Matchers.containsString("Sign out")));
    }

    @Test
    void rejectsNonAdminUserFromAccessingDashboardApi() throws Exception {
        mockMvc.perform(get("/api/dashboard")
                        .header("Accept", "application/json")
                        .with(csrf())
                        .with(oauth2Login()
                                .attributes(attrs -> attrs.put("preferred_username", "REGULAR01"))
                                .authorities(new SimpleGrantedAuthority("ROLE_OTHER"))))
                .andExpect(status().isForbidden());
    }

    @Test
    void enforcesSameOriginHeaderOnApiPost() throws Exception {
        MockMultipartFile csv = new MockMultipartFile(
                "recipients", "recipients.csv", "text/csv",
                "email\nuser1@example.test\n".getBytes(StandardCharsets.UTF_8));

        mockMvc.perform(multipart("/api/campaigns")
                        .file(csv)
                        .param("title", "Test Campaign")
                        .param("subject", "Test Subject")
                        .param("html", "<p>Hello</p>")
                        .with(csrf())
                        .with(oauth2Login()
                                .attributes(attrs -> attrs.put("preferred_username", "ADMIN01"))
                                .authorities(new SimpleGrantedAuthority("ROLE_ADMIN"))))
                .andExpect(status().isForbidden());
    }

    @Test
    void createsQueuesAndDeliversHtmlCampaignViaConfiguredRelay() throws Exception {
        MockMultipartFile csv = new MockMultipartFile(
                "recipients", "recipients.csv", "text/csv",
                "email\nreal-user@example.test\n".getBytes(StandardCharsets.UTF_8));

        String createResponse = mockMvc.perform(multipart("/api/campaigns")
                        .file(csv)
                        .param("title", "December Outage Notice")
                        .param("subject", "Planned Maintenance")
                        .param("html", "<h1>Maintenance Window</h1>")
                        .header("X-MassMailer-Request", "same-origin")
                        .with(csrf())
                        .with(oauth2Login()
                                .attributes(attrs -> attrs.put("preferred_username", "ADMIN01"))
                                .authorities(new SimpleGrantedAuthority("ROLE_ADMIN"))))
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString();

        assertThat(createResponse).contains("\"id\":");
        long campaignId = campaignStore.summaries().get(0).id();
        assertThat(campaignStore.summaries().get(0).createdBy()).isEqualTo("ADMIN01");

        mockMvc.perform(get("/api/campaigns/" + campaignId)
                        .with(csrf())
                        .with(oauth2Login()
                                .attributes(attrs -> attrs.put("preferred_username", "ADMIN01"))
                                .authorities(new SimpleGrantedAuthority("ROLE_ADMIN"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.campaign.total").value(1))
                .andExpect(jsonPath("$.campaign.pending").value(1))
                .andExpect(jsonPath("$.reviewRecipients").isEmpty())
                .andExpect(jsonPath("$.recipients").doesNotExist());

        mockMvc.perform(post("/api/campaigns/" + campaignId + "/actions")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("X-MassMailer-Request", "same-origin")
                        .content("{\"action\":\"start-now\",\"scheduledAt\":null}")
                        .with(csrf())
                        .with(oauth2Login()
                                .attributes(attrs -> attrs.put("preferred_username", "ADMIN01"))
                                .authorities(new SimpleGrantedAuthority("ROLE_ADMIN"))))
                .andExpect(status().isNoContent());

        primaryLease.onReady();
        assertThat(primaryLease.hasActiveLease()).isTrue();

        campaignWorker.sendNext();

        assertThat(TestMailConfig.SENT_MESSAGES).hasSize(1);
        MimeMessage sent = TestMailConfig.SENT_MESSAGES.get(0);
        assertThat(sent.getSubject()).isEqualTo("Planned Maintenance");
        assertThat(sent.getAllRecipients()[0].toString()).isEqualTo("real-user@example.test");
        sent.saveChanges();
        assertThat(sent.getContentType()).containsIgnoringCase("text/html");

        mockMvc.perform(get("/api/dashboard")
                        .with(csrf())
                        .with(oauth2Login()
                                .attributes(attrs -> attrs.put("preferred_username", "ADMIN01"))
                                .authorities(new SimpleGrantedAuthority("ROLE_ADMIN"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.campaigns[0].status").value("COMPLETE"))
                .andExpect(jsonPath("$.campaigns[0].accepted").value(1))
                .andExpect(jsonPath("$.campaigns[0].createdBy").value("ADMIN01"))
                .andExpect(jsonPath("$.campaigns[0].queuedBy").value("ADMIN01"))
                .andExpect(jsonPath("$.settings.smtpPort").value(1025))
                .andExpect(jsonPath("$.settings.overrideEnabled").value(false));
    }

    @Test
    void multiNodeLeasePreventsDualOwnershipAndFailsOverCleanly() {
        OracleWorkerLease node1 = new OracleWorkerLease(jdbc, schemaInitializer, campaignStore, 30_000L);
        OracleWorkerLease node2 = new OracleWorkerLease(jdbc, schemaInitializer, campaignStore, 30_000L);

        node1.onReady();
        node2.onReady();

        assertThat(node1.hasActiveLease()).isTrue();
        assertThat(node2.hasActiveLease()).isFalse();
        assertThat(node1.currentOwner()).isEqualTo(node1.nodeId());

        node1.release();
        node2.renewLease();

        assertThat(node1.hasActiveLease()).isFalse();
        assertThat(node2.hasActiveLease()).isTrue();
        assertThat(node2.currentOwner()).isEqualTo(node2.nodeId());
        node2.release();
    }

    @Test
    void validatesFutureScheduleAndAllowsDeleteWhenNotQueued() throws Exception {
        MockMultipartFile csv = new MockMultipartFile(
                "recipients", "recipients.csv", "text/csv",
                "email\nuser1@example.test\nuser2@example.test\n".getBytes(StandardCharsets.UTF_8));

        mockMvc.perform(multipart("/api/campaigns")
                        .file(csv)
                        .param("title", "Scheduled Notice")
                        .param("subject", "Upcoming Window")
                        .param("html", "<p>Body</p>")
                        .header("X-MassMailer-Request", "same-origin")
                        .with(csrf())
                        .with(oauth2Login()
                                .attributes(attrs -> attrs.put("preferred_username", "ADMIN01"))
                                .authorities(new SimpleGrantedAuthority("ROLE_ADMIN"))))
                .andExpect(status().isCreated());

        long id = campaignStore.summaries().get(0).id();

        // Past timestamp rejected for 'schedule'
        mockMvc.perform(post("/api/campaigns/" + id + "/actions")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("X-MassMailer-Request", "same-origin")
                        .content("{\"action\":\"schedule\",\"scheduledAt\":1000}")
                        .with(csrf())
                        .with(oauth2Login()
                                .attributes(attrs -> attrs.put("preferred_username", "ADMIN01"))
                                .authorities(new SimpleGrantedAuthority("ROLE_ADMIN"))))
                .andExpect(status().isBadRequest());

        // Future timestamp accepted
        long future = System.currentTimeMillis() + 3_600_000L;
        mockMvc.perform(post("/api/campaigns/" + id + "/actions")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("X-MassMailer-Request", "same-origin")
                        .content("{\"action\":\"schedule\",\"scheduledAt\":" + future + "}")
                        .with(csrf())
                        .with(oauth2Login()
                                .attributes(attrs -> attrs.put("preferred_username", "ADMIN01"))
                                .authorities(new SimpleGrantedAuthority("ROLE_ADMIN"))))
                .andExpect(status().isNoContent());

        // Cannot delete while QUEUED
        mockMvc.perform(delete("/api/campaigns/" + id)
                        .header("X-MassMailer-Request", "same-origin")
                        .with(csrf())
                        .with(oauth2Login()
                                .attributes(attrs -> attrs.put("preferred_username", "ADMIN01"))
                                .authorities(new SimpleGrantedAuthority("ROLE_ADMIN"))))
                .andExpect(status().isBadRequest());

        // Pause, then delete succeeds
        mockMvc.perform(post("/api/campaigns/" + id + "/actions")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("X-MassMailer-Request", "same-origin")
                        .content("{\"action\":\"pause\",\"scheduledAt\":null}")
                        .with(csrf())
                        .with(oauth2Login()
                                .attributes(attrs -> attrs.put("preferred_username", "ADMIN01"))
                                .authorities(new SimpleGrantedAuthority("ROLE_ADMIN"))))
                .andExpect(status().isNoContent());

        mockMvc.perform(delete("/api/campaigns/" + id)
                        .header("X-MassMailer-Request", "same-origin")
                        .with(csrf())
                        .with(oauth2Login()
                                .attributes(attrs -> attrs.put("preferred_username", "ADMIN01"))
                                .authorities(new SimpleGrantedAuthority("ROLE_ADMIN"))))
                .andExpect(status().isNoContent());

        assertThat(campaignStore.summaries()).isEmpty();
    }

    @Test
    void sendsComposeAndSavedCampaignTestEmailsWithoutAlteringQueueOrRateLimits() throws Exception {

        // 1. Compose-screen test email before saving any campaign
        mockMvc.perform(post("/api/test-email")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("X-MassMailer-Request", "same-origin")
                        .content("{\"to\":\"preview.tester@example.test\",\"subject\":\"Draft Check\",\"html\":\"<p>Preview</p>\"}")
                        .with(csrf())
                        .with(oauth2Login()
                                .attributes(attrs -> attrs.put("preferred_username", "ADMIN01"))
                                .authorities(new SimpleGrantedAuthority("ROLE_ADMIN"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.message").value("Test email sent to preview.tester@example.test."));

        assertThat(TestMailConfig.SENT_MESSAGES).hasSize(1);
        assertThat(TestMailConfig.SENT_MESSAGES.get(0).getSubject()).isEqualTo("[TEST] Draft Check");
        assertThat(TestMailConfig.SENT_MESSAGES.get(0).getAllRecipients()[0].toString())
                .isEqualTo("preview.tester@example.test");

        // 2. Saved draft campaign test email
        MockMultipartFile csv = new MockMultipartFile(
                "recipients", "recipients.csv", "text/csv",
                "email\ncampaign.member@example.test\n".getBytes(StandardCharsets.UTF_8));

        mockMvc.perform(multipart("/api/campaigns")
                        .file(csv)
                        .param("title", "Saved Draft")
                        .param("subject", "Official Notice")
                        .param("html", "<h2>Hello</h2>")
                        .header("X-MassMailer-Request", "same-origin")
                        .with(csrf())
                        .with(oauth2Login()
                                .attributes(attrs -> attrs.put("preferred_username", "ADMIN01"))
                                .authorities(new SimpleGrantedAuthority("ROLE_ADMIN"))))
                .andExpect(status().isCreated());

        long id = campaignStore.summaries().get(0).id();

        mockMvc.perform(post("/api/campaigns/" + id + "/test-email")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("X-MassMailer-Request", "same-origin")
                        .content("{\"to\":\"qa.reviewer@example.test\"}")
                        .with(csrf())
                        .with(oauth2Login()
                                .attributes(attrs -> attrs.put("preferred_username", "ADMIN01"))
                                .authorities(new SimpleGrantedAuthority("ROLE_ADMIN"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.message").value("Test email sent to qa.reviewer@example.test."));

        assertThat(TestMailConfig.SENT_MESSAGES).hasSize(2);
        assertThat(TestMailConfig.SENT_MESSAGES.get(1).getSubject()).isEqualTo("[TEST] Official Notice");
        assertThat(TestMailConfig.SENT_MESSAGES.get(1).getAllRecipients()[0].toString())
                .isEqualTo("qa.reviewer@example.test");

        // Campaign remains DRAFT with all recipients untouched and 0 send_attempt quota used
        CampaignStore.Summary summary = campaignStore.summaries().get(0);
        assertThat(summary.status()).isEqualTo("DRAFT");
        assertThat(summary.pending()).isEqualTo(1);
        assertThat(campaignStore.rate(System.currentTimeMillis()).day()).isEqualTo(0);
    }

    @Test
    void enforcesPerCampaignThrottlingAndAllowsEditingValuesAndThrottleWhenPaused() throws Exception {

        MockMultipartFile csvA = new MockMultipartFile(
                "recipients", "recipients.csv", "text/csv",
                "email\na1@example.test\na2@example.test\n".getBytes(StandardCharsets.UTF_8));

        // Create Campaign A capped at 1 per day
        mockMvc.perform(multipart("/api/campaigns")
                        .file(csvA)
                        .param("title", "Campaign A")
                        .param("subject", "Original Subject")
                        .param("html", "<p>Original Body</p>")
                        .param("maxPerHour", "360000")
                        .param("maxPerDay", "1")
                        .header("X-MassMailer-Request", "same-origin")
                        .with(csrf())
                        .with(oauth2Login()
                                .attributes(attrs -> attrs.put("preferred_username", "ADMIN01"))
                                .authorities(new SimpleGrantedAuthority("ROLE_ADMIN"))))
                .andExpect(status().isCreated());

        long idA = campaignStore.summaries().get(0).id();

        // Start Campaign A: sends 1st email, then stops at 1/day cap leaving 2nd recipient PENDING
        mockMvc.perform(post("/api/campaigns/" + idA + "/actions")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("X-MassMailer-Request", "same-origin")
                        .content("{\"action\":\"start-now\",\"scheduledAt\":null}")
                        .with(csrf())
                        .with(oauth2Login()
                                .attributes(attrs -> attrs.put("preferred_username", "ADMIN01"))
                                .authorities(new SimpleGrantedAuthority("ROLE_ADMIN"))))
                .andExpect(status().isNoContent());

        primaryLease.onReady();
        campaignWorker.sendNext();
        campaignWorker.sendNext(); // Blocked by Campaign A's 1/day cap!

        assertThat(TestMailConfig.SENT_MESSAGES).hasSize(1);
        assertThat(TestMailConfig.SENT_MESSAGES.get(0).getSubject()).isEqualTo("Original Subject");

        // Editing while QUEUED must fail
        mockMvc.perform(put("/api/campaigns/" + idA)
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("X-MassMailer-Request", "same-origin")
                        .content("{\"title\":\"Updated A\",\"subject\":\"Updated Subject\",\"html\":\"<p>Updated Body</p>\",\"maxPerHour\":1000000,\"maxPerDay\":5}")
                        .with(csrf())
                        .with(oauth2Login()
                                .attributes(attrs -> attrs.put("preferred_username", "ADMIN01"))
                                .authorities(new SimpleGrantedAuthority("ROLE_ADMIN"))))
                .andExpect(status().isBadRequest());

        // Pause Campaign A, edit subject/html/throttling, then resume!
        mockMvc.perform(post("/api/campaigns/" + idA + "/actions")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("X-MassMailer-Request", "same-origin")
                        .content("{\"action\":\"pause\",\"scheduledAt\":null}")
                        .with(csrf())
                        .with(oauth2Login()
                                .attributes(attrs -> attrs.put("preferred_username", "ADMIN01"))
                                .authorities(new SimpleGrantedAuthority("ROLE_ADMIN"))))
                .andExpect(status().isNoContent());

        mockMvc.perform(put("/api/campaigns/" + idA)
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("X-MassMailer-Request", "same-origin")
                        .content("{\"title\":\"Updated A\",\"subject\":\"Updated Subject\",\"html\":\"<p>Updated Body</p>\",\"maxPerHour\":1000000,\"maxPerDay\":5}")
                        .with(csrf())
                        .with(oauth2Login()
                                .attributes(attrs -> attrs.put("preferred_username", "ADMIN01"))
                                .authorities(new SimpleGrantedAuthority("ROLE_ADMIN"))))
                .andExpect(status().isNoContent());

        mockMvc.perform(post("/api/campaigns/" + idA + "/actions")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("X-MassMailer-Request", "same-origin")
                        .content("{\"action\":\"start-now\",\"scheduledAt\":null}")
                        .with(csrf())
                        .with(oauth2Login()
                                .attributes(attrs -> attrs.put("preferred_username", "ADMIN01"))
                                .authorities(new SimpleGrantedAuthority("ROLE_ADMIN"))))
                .andExpect(status().isNoContent());

        // Wait 5ms so spacing (3.6ms at 1,000,000/hr) has elapsed, then send 2nd recipient with updated subject!
        Thread.sleep(10L);
        campaignWorker.sendNext();

        assertThat(TestMailConfig.SENT_MESSAGES).hasSize(2);
        assertThat(TestMailConfig.SENT_MESSAGES.get(1).getSubject()).isEqualTo("Updated Subject");
        assertThat(campaignStore.summaries().get(0).status()).isEqualTo("COMPLETE");
        assertThat(campaignStore.summaries().get(0).title()).isEqualTo("Updated A");
        assertThat(campaignStore.summaries().get(0).maxPerDay()).isEqualTo(5);
    }
}
