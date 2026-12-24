# Zephon Mass Mailer user guide

### 1. Prepare the recipient list and message

Save the recipient list as a UTF-8, comma-delimited CSV with a header named `email`. Use one email address per row. Zephon trims addresses and combines duplicate addresses regardless of case. Zephon skips invalid addresses and warns you after saving, listing up to ten recipient row numbers (excluding the header). A malformed CSV or a list with no valid addresses still blocks the import.

```csv
email
alex@example.com
sam@example.com
```

Write or export the email as a UTF-8 HTML file. Use [`recipients.csv`](../recipients.csv) and [`message.html`](../message.html) as sample input formats. For a delivery check, supply a CSV with only an inbox you control.

| Input | Application limit |
| --- | --- |
| Campaign name | 160 characters on one line |
| Email subject | 250 characters on one line |
| HTML body | 2 million characters |
| Recipient CSV | 25 MB per file |
| Combined draft request | 30 MB |

Tomcat or a reverse proxy may apply a lower request limit. Tomcat's `maxPostSize` also applies to form parameters such as the HTML body. [Tomcat HTTP connector limits](https://tomcat.apache.org/tomcat-10.1-doc/config/http.html#Common_Attributes)

### Optional email validation

Open **Email Validation**, select your CSV and choose **Validate emails**. Zephon checks syntax, trims whitespace and keeps the first occurrence of each valid address regardless of case. It does not contact mailboxes. Invalid addresses are listed 25 per page with row numbers counting from the first record after the header.

Use **Download invalid CSV** before leaving the page to save every invalid row. An apostrophe protects spreadsheet cells starting with a formula character. **Create campaign from clean list** opens the draft form with an email-only CSV already attached. The draft is saved only when you select **Save draft**. Validation results are discarded on leaving the page or selecting **Clear**. They do not appear in campaign skip counts.

### Test both import paths

Use [recipients-2000.csv](../recipients-2000.csv) with FakeMailServer. The file contains 2,000 unique valid addresses and 50 malformed addresses. Use the local test relay and check the SMTP destination before starting a campaign.

| Workflow | Total in draft | Pending | Skipped at import |
| --- | ---: | ---: | ---: |
| Attach the original CSV directly to a new campaign | 2,050 | 2,000 | 50 |
| Choose **Create campaign from clean list** after validation | 2,000 | 2,000 | 0 |

Validation shows two pages of 25 invalid rows. The download includes both pages. Either path should produce 2,000 SMTP attempts if every address passes the pre-send check and there are no retries.

### 2. Create a draft and queue it

1. Select **New campaign** or continue from **Email Validation**.
2. Enter a **Campaign name** and **Email subject**. The campaign name identifies it on the dashboard. Recipients see the email subject.
3. Leave **Enable delivery throttling** checked to enforce the hourly and daily limits. Clear it for **Maximum speed** only if your relay supports the volume. Select the **Recipient CSV** unless the validated file is already attached.
4. Use **Load an HTML file** or paste the content into **HTML message**.
5. Select **Preview HTML** and check the body. Use a received test email to verify how the message renders in an email client.
6. Select **Save draft**. Zephon opens the draft so you can review the recipient count and details before queueing.
7. For immediate delivery, select **Start Now**, verify the destination and pending count, then select **Start Sending Now**. For future delivery, enter a date and time in the browser’s local time zone and select **Schedule campaign**.

To change delivery modes, edit a draft or pause a queued campaign first. Maximum speed removes spacing and caps. Turning throttling back on counts earlier attempts within the rolling windows.

### 3. Follow campaign progress

Open the campaign from **Campaign dashboard**. The details page refreshes approximately every three seconds. The browser asks the Zephon API for the current progress, and the API reads it from the campaign database while the worker continues to send. You can close the browser and return later. The application must keep running for sending to continue.

| Campaign status | Meaning |
| --- | --- |
| **Draft** | Saved and awaiting a queue action. |
| **Scheduled** | Queued for a future time. |
| **Queued** | Eligible for sending as the worker and rate limits allow. |
| **Paused** | Waiting for a resume action or recipient review. |
| **Complete** | Each recipient has reached an accepted or skipped status. Review the totals for the outcome. |

The **Recipient summary** counts unique valid addresses plus invalid CSV rows. **Skipped** includes invalid rows saved at import and recipients skipped later. The breakdown shows both counts. Duplicate valid addresses are combined. **Accepted** means the SMTP server accepted the message for processing. Use your mail provider's logs and the recipient's inbox to check subsequent delivery.

The main dashboard gives totals across campaigns and shows the **Last hour** and **Last 24 hours** meters. Both meters count SMTP attempts, including attempts that end in an error. The hourly setting also spaces attempts. New campaigns default to 5,000 attempts per hour (at least 720 milliseconds apart) and 100,000 per rolling 24 hours. Five delivery threads are shared across campaigns on the active server. Each campaign has one set of limits shared by all threads. The **Sending** count shows active deliveries for that campaign. Pausing stops new attempts and lets active deliveries finish. Actual throughput depends on the SMTP relay and worker capacity. Capacity opens as old attempts age out of their window. The worker resumes automatically when both windows allow a send.

### 4. Pause, resume, or review a problem

- **Pause campaign** stops new attempts for a queued campaign. An attempt that has already started can finish and update the dashboard.
- **Resume Now** queues pending recipients and leaves any recipients awaiting review on hold. You can also schedule a future start.
- **Skipped** includes invalid addresses found at import, addresses that fail the pre-send check or that SMTP reports as invalid. The campaign continues. Only SMTP attempts count toward sending limits.
- **Needs review** means an SMTP error or interruption left a recipient's outcome uncertain. Zephon continues with pending recipients and pauses for review once all active deliveries finish and no pending recipients remain. You can resume pending recipients without retrying messages held for review. Authentication failures, refused connections and interrupted worker recovery still pause the campaign immediately. Check the provider's logs first. If you retry a message the server already accepted, the recipient may get a duplicate.
- **Mark for retry** moves all recipients needing review back to pending, including entries beyond the first 50 displayed. Select **Resume Now** to send them when ready.
- **Skip reviewed** records those recipients as skipped and leaves earlier accepted recipients recorded. If more recipients are pending, resume the campaign to process them.

After Zephon restarts, the worker resumes eligible queued campaigns from the campaign database. An attempt interrupted during SMTP moves to **Needs review**. A campaign you paused stays paused until you resume it.

