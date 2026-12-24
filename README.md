# Zephon Mass Mailer

Manage HTML campaigns, schedule delivery and review SMTP attempts. See the [campaign guide](docs/MassMailer-guide.md) for CSV and dashboard instructions.

## Recipient lists and delivery

**Email Validation** checks a CSV without saving a campaign. Download invalid rows before leaving the page, then open a draft with the clean addresses. Direct CSV import keeps invalid rows in the campaign as skipped. Both paths combine valid addresses regardless of case.

The active server shares five delivery threads across campaigns. Each campaign starts with throttling enabled at 5,000 attempts per hour and 100,000 per rolling 24 hours. **Maximum speed** removes those limits for the selected campaign. Check the relay capacity before enabling it. See the [campaign guide](docs/MassMailer-guide.md) for a 2,050-row test and instructions for uncertain SMTP outcomes.

## Run locally

Use Java 17 and Maven from the MassMailer directory.

```powershell
mvn clean package
java -jar target/zephon-massmailer.war
```

Open http://127.0.0.1:8080/ and sign in as **admin** with the temporary development password printed during startup. To supply your own credentials set MASSMAILER_ADMIN_USERNAME and MASSMAILER_ADMIN_PASSWORD before starting. The default dev profile uses an embedded H2 database in ./data and creates tables on startup. Back up existing H2 files before upgrading. Development auto-initialization renames legacy tables on startup and stops if both names exist for the same table. Keep this directory private. Run the sibling FakeMailServer on 127.0.0.1:1025 to capture mail. The dev sender defaults to zephon@example.test.

## Oracle setup for lab and production

Run scripts as the campaign schema owner. Stop workers and back up existing data before upgrading. Oracle commits DDL immediately. Inspect the schema before retrying any interrupted script.

| Current schema | Action |
| --- | --- |
| Fresh schema | Run [the full DDL](sql/zmm-massmailer-ddl.sql) once. It includes the delivery mode, indexes and worker lease row. |
| Four legacy `AMPS_MM_*` tables | Run [the prefix migration](sql/migrate-to-zmm.sql) first. It renames those tables in place. Then check for missing columns below. |
| `ZMM_MM_*` tables missing both campaign limits and the attempt campaign ID | Run [the throttling upgrade](sql/zmm-massmailer-alter-throttling.sql). |
| `ZMM_MM_CAMPAIGN` missing `THROTTLE_ENABLED` | Run [the delivery mode upgrade](sql/add-delivery-mode.sql) once. Existing campaigns retain their limits with throttling enabled. |
| Current schema | No migration is needed for email validation or import skip counts. |

The prefix migration does not handle unprefixed tables such as `CAMPAIGN` and `MASSMAILER_INSTANCE`. The full DDL creates separate tables and leaves those older records in place. Plan a separate data migration if you need their history.

If the dashboard and lease renewal both fail with `ORA-00942`, check the datasource schema and access to `ZMM_MM_CAMPAIGN`, `ZMM_MM_RECIPIENT`, `ZMM_MM_SEND_ATTEMPT` and `ZMM_MM_INSTANCE`. For `ORA-00904`, compare the reported column with the current DDL.

## Production deployment

Build with `mvn clean package -Pprod` or activate SPRING_PROFILES_ACTIVE=prod at runtime. Run the executable WAR or deploy it to Tomcat 10.1 at /zephon-massmailer/. Use HTTPS and supply secrets through your deployment environment.

1. Configure SPRING_DATASOURCE_URL (for example jdbc:oracle:thin:@//db.example.test:1521/service), SPRING_DATASOURCE_USERNAME and SPRING_DATASOURCE_PASSWORD. Follow the Oracle setup above and review pending campaigns before enabling delivery.
2. Set MASSMAILER_ADMIN_PASSWORD for local authentication or configure a Spring Security OIDC registration. When a client is registered, local login is disabled. Example environment keys for a registration named zephon are SPRING_SECURITY_OAUTH2_CLIENT_PROVIDER_ZEPHON_ISSUER_URI, SPRING_SECURITY_OAUTH2_CLIENT_REGISTRATION_ZEPHON_CLIENT_ID, SPRING_SECURITY_OAUTH2_CLIENT_REGISTRATION_ZEPHON_CLIENT_SECRET and SPRING_SECURITY_OAUTH2_CLIENT_REGISTRATION_ZEPHON_SCOPE=openid,profile,email,groups. Register the callback under the application URL at /login/oauth2/code/zephon. Configure the provider to return a groups array containing zephon-admins or zephon-readers. Override group names with massmailer.admin-group and massmailer.reader-group. Sign out ends the local session.
3. Set MASSMAILER_SMTP_HOST, MASSMAILER_SMTP_PORT and MASSMAILER_FROM_EMAIL. Supply MASSMAILER_SMTP_USER and MASSMAILER_SMTP_PASSWORD for authenticated SMTP. Set MASSMAILER_SMTP_STARTTLS=true for required STARTTLS. MASSMAILER_SMTP_AUTH defaults to enabled when a username is set.
4. Production delivery starts disabled. To verify routing, set MASSMAILER_REDIRECT_TO to a comma-separated list of test addresses, then set MASSMAILER_DISABLE_ALL_EMAILS=false and restart. Redirected sends still count as attempts and can complete queued campaigns. Use a separate test database for rehearsals. Clear the redirect and restart only when ready for live mail.
5. Optional signing uses MASSMAILER_SIGNING_ENABLED=true, MASSMAILER_SIGNING_JKS, MASSMAILER_SIGNING_ALIAS and MASSMAILER_SIGNING_PASSWORD. Default campaign limits are MASSMAILER_MAX_PER_HOUR=5000 and MASSMAILER_MAX_PER_DAY=100000.

## Tomcat lab deployment

Build with `mvn -Plab package` and deploy `target/zephon-massmailer.war` to Tomcat. The lab profile uses the Tomcat datasource `java:comp/env/jdbc/AMPS_Resource`. To select another pool, set `SPRING_DATASOURCE_JNDI_NAME` to its full JNDI name. Tomcat manages the database URL, driver and credentials. The selected schema needs the campaign tables and the delivery mode column.

The NetBeans **Rebuild** action selects the lab profile and skips tests. Use `mvn -Plab package` to include tests. Configure `MASSMAILER_ADMIN_USERNAME` and `MASSMAILER_ADMIN_PASSWORD` before exposing the app. The lab profile has a predictable fallback login and is intended for isolated testing.

The lab profile defaults to the local test SMTP endpoint at `127.0.0.1:1025`. Keep settings consistent across worker nodes. Changes to environment variables take effect on restart.
