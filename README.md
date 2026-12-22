# Zephon Mass Mailer

Manage HTML campaigns, schedule delivery and review SMTP attempts. See the [campaign guide](docs/MassMailer-guide.md) for CSV and dashboard instructions.

## Run locally

Use Java 17 and Maven from the MassMailer directory.

```powershell
mvn clean package
java -jar target/zephon-massmailer.war
```

Open http://127.0.0.1:8080/ and sign in as **admin** with the temporary development password printed during startup. To supply your own credentials set MASSMAILER_ADMIN_USERNAME and MASSMAILER_ADMIN_PASSWORD before starting. The default dev profile uses an embedded H2 database in ./data and creates tables on startup. Back up existing H2 files before upgrading. Development auto-initialization renames legacy tables on startup and stops if both names exist for the same table. Keep this directory private. Run the sibling FakeMailServer on 127.0.0.1:1025 to capture mail. The dev sender defaults to zephon@example.test.

## Deploy

Build with `mvn clean package -Pprod` or activate SPRING_PROFILES_ACTIVE=prod at runtime. Run the executable WAR or deploy it to Tomcat 10.1 at /zephon-massmailer/. Use HTTPS and supply secrets through your deployment environment.

1. Configure SPRING_DATASOURCE_URL (for example jdbc:oracle:thin:@//db.example.test:1521/service), SPRING_DATASOURCE_USERNAME and SPRING_DATASOURCE_PASSWORD. Run [the Oracle DDL](sql/zmm-massmailer-ddl.sql) once for a fresh schema. For an existing Oracle schema, stop all workers and back up the database before running [the prefix migration](sql/migrate-to-zmm.sql) once with SQL*Plus or SQLcl. It renames the four AMPS_MM_* tables to ZMM_MM_* in place. Oracle commits each DDL statement. Inspect the schema before retrying an interrupted migration. No identity or parameter tables are required. Back up existing data and stop legacy workers before switching. Review pending campaigns before enabling delivery.
2. Set MASSMAILER_ADMIN_PASSWORD for local authentication or configure a Spring Security OIDC registration. When a client is registered, local login is disabled. Example environment keys for a registration named zephon are SPRING_SECURITY_OAUTH2_CLIENT_PROVIDER_ZEPHON_ISSUER_URI, SPRING_SECURITY_OAUTH2_CLIENT_REGISTRATION_ZEPHON_CLIENT_ID, SPRING_SECURITY_OAUTH2_CLIENT_REGISTRATION_ZEPHON_CLIENT_SECRET and SPRING_SECURITY_OAUTH2_CLIENT_REGISTRATION_ZEPHON_SCOPE=openid,profile,email,groups. Register the callback under the application URL at /login/oauth2/code/zephon. Configure the provider to return a groups array containing zephon-admins or zephon-readers. Override group names with massmailer.admin-group and massmailer.reader-group. Sign out ends the local session.
3. Set MASSMAILER_SMTP_HOST, MASSMAILER_SMTP_PORT and MASSMAILER_FROM_EMAIL. Supply MASSMAILER_SMTP_USER and MASSMAILER_SMTP_PASSWORD for authenticated SMTP. Set MASSMAILER_SMTP_STARTTLS=true for required STARTTLS. MASSMAILER_SMTP_AUTH defaults to enabled when a username is set.
4. Production delivery starts disabled. To verify routing, set MASSMAILER_REDIRECT_TO to a comma-separated list of test addresses, then set MASSMAILER_DISABLE_ALL_EMAILS=false and restart. Redirected sends still count as attempts and can complete queued campaigns. Use a separate test database for rehearsals. Clear the redirect and restart only when ready for live mail.
5. Optional signing uses MASSMAILER_SIGNING_ENABLED=true, MASSMAILER_SIGNING_JKS, MASSMAILER_SIGNING_ALIAS and MASSMAILER_SIGNING_PASSWORD. Default campaign limits are MASSMAILER_MAX_PER_HOUR=600 and MASSMAILER_MAX_PER_DAY=100.

The lab profile requires an external database and authentication and defaults to the local test SMTP endpoint. Keep settings consistent across worker nodes. Changes to environment variables take effect on restart.
