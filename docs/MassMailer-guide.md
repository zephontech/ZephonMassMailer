# Zephon Mass Mailer user guide

### 1. Prepare the recipient list and message

Save the recipient list as a UTF-8, comma-delimited CSV with a header named `email`. Use one email address per row. Zephon trims addresses and combines duplicate addresses regardless of case. If validation flags an invalid address or malformed row, fix the CSV before saving the draft.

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

### 2. Create a draft and queue it

1. Select **New campaign**.
2. Enter a **Campaign name** and **Email subject**. The campaign name identifies it on the dashboard. Recipients see the email subject.
3. Select the **Recipient CSV**.
4. Use **Load an HTML file** or paste the content into **HTML message**.
5. Select **Preview HTML** and check the body. Use a received test email to verify how the message renders in an email client.
6. Select **Save draft**. Zephon opens the draft so you can review the recipient count and details before queueing.
7. Leave **Schedule for** blank to queue it for immediate processing, or pick a date and time. The time you enter is in the browser's local time zone.
8. Select **Queue campaign** and confirm the prompt. A scheduled campaign becomes eligible at its scheduled time. The worker sends when there is capacity under both rate limits.

### 3. Follow campaign progress

Open the campaign from **Campaign dashboard**. The details page refreshes approximately every three seconds. The browser asks the Zephon API for the current progress, and the API reads it from the campaign database while the worker continues to send. You can close the browser and return later. The application must keep running for sending to continue.

| Campaign status | Meaning |
| --- | --- |
| **Draft** | Saved and awaiting a queue action. |
| **Scheduled** | Queued for a future time. |
| **Queued** | Eligible for sending as the worker and rate limits allow. |
| **Paused** | Waiting for a resume action or recipient review. |
| **Complete** | Each recipient has reached an accepted or skipped status. Review the totals for the outcome. |

The **Recipients** panel shows `accepted / total` and individual statuses. Use **Previous** and **Next** for campaigns with more than 100 recipients. **Accepted** means the SMTP server accepted the message for processing. Use your mail provider's logs and the recipient's inbox to check subsequent delivery.

The main dashboard gives totals across campaigns and shows the **Last hour** and **Last 24 hours** meters. Both meters count SMTP attempts, including attempts that end in an error. The hourly setting also spaces attempts. At the default of `600` per hour, attempts are spaced at least six seconds apart. The daily limit can still stop sending earlier. For example, a `100` per day cap leaves any remaining recipients queued after the hundredth attempt in the last 24 hours. Capacity opens as old attempts age out of their window. The worker resumes automatically when both windows allow a send.

### 4. Pause, resume, or review a problem

- **Pause campaign** stops new attempts for a queued campaign. An attempt that has already started can finish and update the dashboard.
- **Resume campaign** queues the remaining recipients. Leave the schedule blank to resume as soon as capacity is available, or enter a future time.
- **Needs review** means an SMTP error or interruption left a recipient's outcome uncertain. Zephon pauses the campaign. Check the provider's logs first. If you retry a message the server already accepted, the recipient may get a duplicate.
- **Mark for retry** moves recipients needing review back to pending. Select **Resume campaign** to send them when ready.
- **Skip reviewed** records those recipients as skipped and leaves earlier accepted recipients recorded. If more recipients are pending, resume the campaign to process them.

After Zephon restarts, the worker resumes eligible queued campaigns from the campaign database. An attempt interrupted during SMTP moves to **Needs review**. A campaign you paused stays paused until you resume it.

