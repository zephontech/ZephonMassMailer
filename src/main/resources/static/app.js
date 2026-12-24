'use strict';

const byId = id => document.getElementById(id);
const formatNumber = new Intl.NumberFormat();
const formatDate = new Intl.DateTimeFormat(undefined, {dateStyle: 'medium', timeStyle: 'short'});
const IDLE_POLL_CUTOFF_MS = 10 * 60 * 1000;
const statusNames = {
    DRAFT: 'Draft', QUEUED: 'Queued', PAUSED: 'Paused', COMPLETE: 'Complete', PENDING: 'Pending',
    SENDING: 'Sending', ACCEPTED: 'Accepted', REVIEW: 'Needs review', SKIPPED: 'Skipped'
};

function syncThrottling(prefix) {
    const enabled = byId(prefix + '-throttle').checked;
    byId(prefix + '-max-hour').disabled = !enabled;
    byId(prefix + '-max-day').disabled = !enabled;
    byId(prefix + '-speed-warning').hidden = enabled;
}

for (const prefix of ['compose', 'edit']) {
    byId(prefix + '-throttle').addEventListener('change', () => syncThrottling(prefix));
    syncThrottling(prefix);
}

function deliveryLimits(prefix, fallback) {
    const throttleEnabled = byId(prefix + '-throttle').checked;
    function limit(period, defaultValue) {
        const field = byId(prefix + '-max-' + period);
        const n = field.valueAsNumber;
        return Number.isInteger(n) && n >= Number(field.min) && n <= Number(field.max) ? n : defaultValue;
    }
    return {throttleEnabled, maxPerHour: limit('hour', fallback.maxPerHour), maxPerDay: limit('day', fallback.maxPerDay)};
}

let activeHash;
let importWarning;
let requestInProgress = false;
let currentDetail;
let cachedDetailHtml = '';
let cachedDetailId = null;
let deliverySettings;
let canEdit = true;
let hasActiveQueuedWork = false;
let lastUserInteractionMs = Date.now();

function markUserInteraction() {
    lastUserInteractionMs = Date.now();
}

for (const evt of ['pointerdown', 'keydown', 'submit']) {
    window.addEventListener(evt, markUserInteraction, {passive: true});
}

const warning = byId('session-warning');
let warningTimer;
function resetWarning() {
    clearTimeout(warningTimer);
    warningTimer = setTimeout(() => warning.showModal(), 28 * 60 * 1000);
}
function isSessionWarningOpen() { return warning.open; }
byId('stay-signed-in').onclick = async () => {
    await api('/dashboard');
    warning.close();
};
resetWarning();

function notice(message, error = false) {
    const element = byId('notice');
    element.hidden = !message;
    element.textContent = message;
    element.dataset.error = error;
}

async function api(path, options = {}) {
    const response = await fetch(`./api${path}`, {
        cache: 'no-store',
        credentials: 'same-origin',
        ...options,
        headers: {'X-CSRF-TOKEN': document.querySelector('meta[name="csrf-token"]').content, 'X-MassMailer-Request': 'same-origin', 'Accept': 'application/json', ...options.headers}
    });
    if (response.ok) resetWarning();
    if (response.status === 401 || response.redirected) {
        window.location.reload();
        throw new Error('Session expired. Reloading...');
    }
    if (!response.ok) {
        const error = await response.json().catch(() => ({}));
        throw new Error(error.message || `Request failed (${response.status}).`);
    }
    return response.status === 204 ? null : response.json();
}

function tableWithHeaders(labels) {
    const table = document.createElement('table');
    const header = table.createTHead().insertRow();
    for (const label of labels) {
        const column = document.createElement('th');
        column.scope = 'col';
        column.textContent = label;
        header.append(column);
    }
    return {table, body: table.createTBody()};
}

function statusBadge(element, status, scheduledAt) {
    element.className = 'badge';
    element.dataset.status = status;
    element.textContent = status === 'QUEUED' && scheduledAt > Date.now() ? 'Scheduled' : statusNames[status];
    return element;
}

function preview(frame, html) {
    const policy = "<meta http-equiv=\"Content-Security-Policy\" content=\"default-src 'none'; img-src data:; style-src 'unsafe-inline'; form-action 'none'; base-uri 'none'\">";
    const documentHtml = '<!doctype html>' + policy + html;
    if (frame.srcdoc !== documentHtml) {
        frame.srcdoc = documentHtml;
    }
}

function renderDeliveryConfigSummary(settings) {
    const dl = byId('delivery-config-summary');
    if (!dl || !settings) return;
    const smtpEndpoint = settings.smtpHost ? `${settings.smtpHost}:${settings.smtpPort || 25}` : '(not set)';
    const rows = [
        ['From address', settings.fromEmail || '(not set)'],
        ['SMTP endpoint', smtpEndpoint],
        ['SMTP auth', settings.smtpAuthEnabled ? 'Enabled' : 'Off'],
        ['Test redirect', settings.overrideEnabled ? 'Active (safe redirect)' : 'Off (live recipients)'],
        ['S/MIME signing', settings.signingEnabled ? 'Enabled' : 'Disabled'],
        ['Worker lease', settings.workerNode || 'Acquiring...']
    ];
    const items = [];
    for (const [term, value] of rows) {
        const dt = document.createElement('dt');
        dt.textContent = term;
        const dd = document.createElement('dd');
        dd.textContent = value;
        items.push(dt, dd);
    }
    dl.replaceChildren(...items);

    const modeBanner = byId('delivery-mode-banner');
    if (modeBanner) {
        if (settings.allEmailsDisabled) {
            modeBanner.textContent = 'Delivery is disabled — campaign queueing is disabled.';
        } else if (settings.overrideEnabled) {
            modeBanner.textContent = 'All mail is redirected to configured test recipients.';
        } else if (!settings.htmlEnabled) {
            modeBanner.textContent = 'Note: ENABLE_EMAIL_HTML_FORMAT is currently off.';
        } else {
            modeBanner.textContent = '';
        }
    }
}

function renderDashboard(data) {
    const {campaigns, settings, rate} = data;
    canEdit = data.canEdit !== false;
    hasActiveQueuedWork = campaigns.some(item => item.status === 'QUEUED' || item.sending > 0);
    renderDeliveryConfigSummary(settings);

    const newNav = byId('nav-new');
    if (newNav) newNav.hidden = !canEdit;
    const newCta = byId('new-campaign-cta');
    if (newCta) newCta.hidden = !canEdit;

    byId('campaign-total').textContent = formatNumber.format(campaigns.length);
    for (const field of ['accepted', 'review']) {
        byId(`${field}-total`).textContent = formatNumber.format(campaigns.reduce((total, item) => total + item[field], 0));
    }
    const queued = campaigns.filter(item => item.status === 'QUEUED').reduce((total, item) => total + item.pending + item.sending, 0);
    byId('queued-total').textContent = formatNumber.format(queued);
    for (const [key, maximum] of [['hour', settings.maxPerHour], ['day', settings.maxPerDay]]) {
        byId(`${key}-count`).textContent = `${rate[key]} / ${maximum}`;
        byId(`${key}-meter`).max = maximum;
        byId(`${key}-meter`).value = rate[key];
    }
    byId('next-attempt').textContent = `Default limits for new campaigns: ${formatNumber.format(settings.maxPerHour)}/hr, ${formatNumber.format(settings.maxPerDay)}/day.`;

    const container = byId('campaigns-list');
    const signature = JSON.stringify(campaigns);
    if (container.dataset.signature === signature) {
        for (const badge of container.querySelectorAll('[data-scheduled-at]')) {
            statusBadge(badge, badge.dataset.status, Number(badge.dataset.scheduledAt));
        }
        return;
    }
    container.dataset.signature = signature;
    if (!campaigns.length) {
        const empty = document.createElement('p');
        empty.className = 'empty';
        empty.textContent = 'No campaigns yet. Create a draft to import your recipients and preview your message.';
        container.replaceChildren(empty);
        return;
    }
    const {table, body} = tableWithHeaders(['Campaign', 'Status', 'Accepted', 'Throttle', 'Created by', 'Created']);
    table.className = 'campaign-list';
    for (const campaign of campaigns) {
        const row = body.insertRow();
        const link = document.createElement('a');
        link.href = `#campaign/${campaign.id}`;
        link.textContent = campaign.title;
        const subject = document.createElement('small');
        subject.textContent = campaign.subject;
        row.insertCell().append(link, subject);
        const badge = statusBadge(document.createElement('span'), campaign.status, campaign.scheduledAt);
        badge.dataset.scheduledAt = campaign.scheduledAt ?? '';
        row.insertCell().append(badge);
        row.insertCell().textContent = `${formatNumber.format(campaign.accepted)} / ${formatNumber.format(campaign.total)}`;
        row.insertCell().textContent = !campaign.throttleEnabled ? 'Maximum speed' : `${formatNumber.format(campaign.maxPerHour)}/hr · ${formatNumber.format(campaign.maxPerDay)}/day`;
        row.insertCell().textContent = campaign.createdBy || '–';
        row.insertCell().textContent = formatDate.format(campaign.createdAt);
    }
    const scroll = document.createElement('div');
    scroll.className = 'table-scroll';
    scroll.append(table);
    container.replaceChildren(scroll);
}

function renderDetail(detail) {
    currentDetail = detail;
    const campaign = detail.campaign;
    hasActiveQueuedWork = campaign.status === 'QUEUED' || campaign.sending > 0;

    byId('detail-title').textContent = campaign.title;
    byId('detail-subject').textContent = campaign.subject;
    const auditParts = [];
    if (campaign.createdBy) auditParts.push(`Created by ${campaign.createdBy}`);
    if (campaign.queuedBy) auditParts.push(`Queued by ${campaign.queuedBy}`);
    byId('detail-audit').textContent = auditParts.join(' · ');

    statusBadge(byId('detail-status'), campaign.status, campaign.scheduledAt);
    byId('detail-counts').textContent = `${formatNumber.format(campaign.accepted)} of ${formatNumber.format(campaign.total)} accepted`;
    if (detail.html != null) {
        cachedDetailId = campaign.id;
        cachedDetailHtml = detail.html;
        preview(byId('detail-preview'), detail.html);
    }

    const progressEl = byId('detail-progress');
    progressEl.max = Math.max(1, campaign.total);
    progressEl.value = campaign.accepted + campaign.skipped;

    byId('count-total').textContent = formatNumber.format(campaign.total);
    byId('count-pending').textContent = formatNumber.format(campaign.pending);
    byId('count-sending').textContent = formatNumber.format(campaign.sending);
    byId('count-accepted').textContent = formatNumber.format(campaign.accepted);
    byId('count-review').textContent = formatNumber.format(campaign.review);
    byId('count-skipped').textContent = formatNumber.format(campaign.skipped);
    const breakdown = byId('skip-breakdown');
    breakdown.hidden = campaign.skipped === 0;
    breakdown.textContent = `Skipped at import: ${formatNumber.format(campaign.importSkipped)}. `
        + `Skipped during delivery or review: ${formatNumber.format(campaign.skipped - campaign.importSkipped)}.`;

    const cRate = detail.campaignRate || {hour: 0, day: 0, nextAttemptAt: Date.now()};
    for (const [period, limit] of [['hour', campaign.maxPerHour], ['day', campaign.maxPerDay]]) {
        const count = formatNumber.format(cRate[period]);
        byId('detail-' + period + '-count').textContent = campaign.throttleEnabled
            ? count + ' / ' + formatNumber.format(limit) : count;
        const meter = byId('detail-' + period + '-meter');
        meter.hidden = !campaign.throttleEnabled;
        meter.max = limit;
        meter.value = cRate[period];
    }
    const cReached = [];
    if (cRate.hour >= campaign.maxPerHour) cReached.push('Hourly');
    if (cRate.day >= campaign.maxPerDay) cReached.push('Daily');
    byId('detail-next-attempt').textContent = !campaign.throttleEnabled
        ? 'Maximum speed. No hourly or daily limits.'
        : cReached.length
        ? `${cReached.join(' & ')} cap reached. Next slot opens ${formatDate.format(cRate.nextAttemptAt)}.`
        : `Throttle: ${formatNumber.format(campaign.maxPerHour)}/hr, ${formatNumber.format(campaign.maxPerDay)}/24h.`;

    const hasReview = campaign.review > 0;
    const scheduled = campaign.status === 'QUEUED' && campaign.scheduledAt > Date.now();
    const delivery = {
        DRAFT: 'Choose when to queue this draft.',
        QUEUED: scheduled ? `Scheduled for ${formatDate.format(campaign.scheduledAt)}.` : 'The Zephon worker sends pending mail when capacity is available.',
        PAUSED: hasReview ? `${formatNumber.format(campaign.review)} recipient(s) need review.` : 'Sending is paused.',
        COMPLETE: `${formatNumber.format(campaign.accepted)} accepted by SMTP. ${formatNumber.format(campaign.skipped)} skipped.`
    };
    const canQueue = canEdit && campaign.pending > 0 && ['DRAFT', 'PAUSED'].includes(campaign.status);
    if (!canEdit) {
        byId('delivery-state').textContent = 'Read-only view.';
    } else if (canQueue && deliverySettings?.allEmailsDisabled) {
        byId('delivery-state').textContent = 'Email delivery is disabled.';
    } else if (canQueue && !deliverySettings?.smtpConfigured) {
        byId('delivery-state').textContent = 'Configure MASSMAILER_SMTP_HOST and MASSMAILER_FROM_EMAIL before queueing.';
    } else {
        byId('delivery-state').textContent = delivery[campaign.status];
    }
    byId('delivery-options').hidden = !canQueue || !deliverySettings?.smtpConfigured;
    byId('start-now-button').textContent = campaign.status === 'PAUSED' ? 'Resume Now' : 'Start Now';
    byId('pause-button').hidden = !canEdit || campaign.status !== 'QUEUED';
    byId('review-actions').hidden = !canEdit || !hasReview || campaign.status !== 'PAUSED';
    byId('detail-test-form').hidden = !canEdit || !deliverySettings?.smtpConfigured;

    const editBtn = byId('edit-campaign-button');
    if (editBtn) {
        const editableStatus = ['DRAFT', 'PAUSED'].includes(campaign.status);
        editBtn.hidden = !canEdit || campaign.status === 'COMPLETE';
        editBtn.disabled = !editableStatus;
        editBtn.title = !editableStatus ? 'Pause the campaign before editing its message or throttling.' : '';
        if (!editableStatus) {
            byId('edit-campaign-panel').hidden = true;
        }
    }

    const deleteBtn = byId('delete-campaign-button');
    if (deleteBtn) {
        deleteBtn.hidden = !canEdit;
        const lockedBySend = campaign.status === 'QUEUED' || campaign.sending > 0;
        deleteBtn.disabled = lockedBySend;
        deleteBtn.title = lockedBySend ? 'Pause the campaign before deleting it.' : '';
    }

    const reviewPanel = byId('review-recipients-panel');
    const reviewRows = detail.reviewRecipients || [];
    reviewPanel.hidden = !hasReview || !reviewRows.length;
    if (hasReview && reviewRows.length) {
        byId('review-preview-hint').textContent = campaign.review > reviewRows.length
            ? `Showing first ${reviewRows.length} of ${formatNumber.format(campaign.review)}`
            : `${reviewRows.length} recipient(s)`;
        const container = byId('review-recipients-list');
        const signature = JSON.stringify(reviewRows);
        if (container.dataset.signature !== signature) {
            container.dataset.signature = signature;
            const {table, body} = tableWithHeaders(['Email address', 'Issue']);
            for (const recipient of reviewRows) {
                const row = body.insertRow();
                row.insertCell().textContent = recipient.email;
                row.insertCell().textContent = recipient.note || 'Needs review';
            }
            container.replaceChildren(table);
        }
    }
}

const invalidPageSize = 25;
let validationResult;
let validationRequest;
let invalidPage = 0;

function clearValidation() {
    validationRequest?.abort();
    validationRequest = null;
    validationResult = null;
    invalidPage = 0;
    byId('validation-results').hidden = true;
    byId('validation-table').replaceChildren();
    byId('validate-emails').disabled = false;
    byId('validate-emails').textContent = 'Validate emails';
    notice('');
}

function showInvalidPage(page) {
    const {invalid, emails} = validationResult;
    const pages = Math.ceil(invalid.length / invalidPageSize);
    invalidPage = Math.max(0, Math.min(page, pages - 1));
    const container = byId('validation-table');
    byId('validation-pages').hidden = pages < 2;
    if (!invalid.length) {
        const message = document.createElement('p');
        message.className = 'validation-note';
        message.textContent = emails.length ? 'No invalid emails found.' : 'The CSV contains no recipient rows.';
        container.replaceChildren(message);
        return;
    }
    const {table, body} = tableWithHeaders(['Row after header', 'Email address']);
    const first = invalidPage * invalidPageSize;
    for (const item of invalid.slice(first, first + invalidPageSize)) {
        const row = body.insertRow();
        row.insertCell().textContent = item.number;
        row.insertCell().textContent = item.email || '(blank)';
    }
    container.replaceChildren(table);
    byId('validation-prev').disabled = invalidPage === 0;
    byId('validation-next').disabled = invalidPage + 1 === pages;
    byId('validation-range').textContent = `Page ${invalidPage + 1} of ${pages}`;
}

byId('validation-prev').onclick = () => showInvalidPage(invalidPage - 1);
byId('validation-next').onclick = () => showInvalidPage(invalidPage + 1);
byId('validation-file').onchange = clearValidation;
byId('validation-form').onreset = clearValidation;
byId('validation-form').onsubmit = async event => {
    event.preventDefault();
    clearValidation();
    const form = event.currentTarget;
    if (byId('validation-file').files[0].size > 25 * 1024 * 1024) {
        notice('Choose a CSV file of 25 MB or less.', true);
        return;
    }
    const request = new AbortController();
    validationRequest = request;
    const button = byId('validate-emails');
    button.disabled = true;
    button.textContent = 'Validating...';
    try {
        const result = await api('/email-validation', {
            method: 'POST', body: new FormData(form), signal: request.signal
        });
        if (request.signal.aborted) return;
        validationResult = result;
        const {emails, invalid, duplicates} = result;
        const counts = {total: emails.length + invalid.length + duplicates, valid: emails.length,
            duplicates, invalid: invalid.length};
        for (const [name, count] of Object.entries(counts)) {
            byId('validation-' + name).textContent = formatNumber.format(count);
        }
        byId('download-invalid').disabled = !invalid.length;
        byId('campaign-from-clean').disabled = !emails.length;
        showInvalidPage(0);
        byId('validation-results').hidden = false;
    } catch (error) {
        if (!request.signal.aborted) notice(error.message, true);
    } finally {
        if (validationRequest === request) {
            validationRequest = null;
            button.disabled = false;
            button.textContent = 'Validate emails';
        }
    }
};

function csvField(value) {
    return /[",\r\n]/.test(value) ? '"' + value.replaceAll('"', '""') + '"' : value;
}

byId('download-invalid').onclick = () => {
    const lines = validationResult.invalid.map(({number, email}) => {
        // Prevent spreadsheet applications from executing formulas in uploaded cells.
        const safe = /^\s*[=+@-]/.test(email) ? "'" + email : email;
        return number + ',' + csvField(safe);
    });
    const blob = new Blob(['row,email\r\n', lines.join('\r\n'), '\r\n'], {type: 'text/csv;charset=utf-8'});
    const link = document.createElement('a');
    link.href = URL.createObjectURL(blob);
    link.download = 'invalid-emails.csv';
    link.click();
    setTimeout(() => URL.revokeObjectURL(link.href), 1000);
};

byId('campaign-from-clean').onclick = () => {
    const {emails} = validationResult;
    const transfer = new DataTransfer();
    const csv = new File(['email\r\n', emails.map(csvField).join('\r\n')],
        'validated-' + emails.length + '.csv', {type: 'text/csv'});
    transfer.items.add(csv);
    byId('campaign-recipients').files = transfer.files;
    location.hash = '#new';
};

async function refresh() {
    if (isSessionWarningOpen()) {
        return;
    }
    const hash = location.hash || '#dashboard';
    const match = /^#campaign\/(\d+)$/.exec(hash);
    const composing = hash === '#new';
    const validating = hash === '#email-validation';
    if ((composing || validating) && !canEdit) {
        location.hash = '#dashboard';
        return;
    }
    if (activeHash !== hash) {
        if (activeHash === '#email-validation') byId('validation-form').reset();
        activeHash = hash;
        currentDetail = null;
        cachedDetailId = null;
        cachedDetailHtml = '';
        closeModals();
        byId('edit-campaign-panel').hidden = true;
        byId('schedule-at').value = '';
        if (composing && deliverySettings) {
            byId('compose-max-hour').value = deliverySettings.maxPerHour;
            byId('compose-max-day').value = deliverySettings.maxPerDay;
        }
        byId('campaign').hidden = true;
        byId('dashboard').hidden = composing || validating || Boolean(match);
        byId('email-validation').hidden = !validating;
        byId('compose').hidden = !composing;
        for (const [id, current] of [['nav-dashboard', !composing && !validating && !match], ['nav-new', composing], ['nav-validation', validating]]) {
            const link = byId(id);
            if (!link) continue;
            if (current) {
                link.setAttribute('aria-current', 'page');
            } else {
                link.removeAttribute('aria-current');
            }
        }
        const warning = importWarning?.hash === hash ? importWarning.message : '';
        notice(warning, Boolean(warning));
        importWarning = undefined;
    }
    if (requestInProgress || ((composing || validating) && deliverySettings)) {
        return;
    }
    try {
        if (match) {
            if (!deliverySettings) {
                const data = await api('/dashboard');
                deliverySettings = data.settings;
                canEdit = data.canEdit !== false;
            }
            const campaignId = Number(match[1]);
            const needHtml = cachedDetailId !== campaignId;
            const detail = await api(`/campaigns/${campaignId}?includeHtml=${needHtml}`);
            if (hash === activeHash && !requestInProgress) {
                renderDetail(detail);
                byId('campaign').hidden = false;
            }
        } else {
            const data = await api('/dashboard');
            deliverySettings = data.settings;
            canEdit = data.canEdit !== false;
            if ((composing || validating) && !canEdit) {
                location.hash = '#dashboard';
            } else if (composing) {
                byId('compose-max-hour').value = deliverySettings.maxPerHour;
                byId('compose-max-day').value = deliverySettings.maxPerDay;
            } else if (!validating && hash === activeHash) {
                renderDashboard(data);
            }
        }
    } catch (error) {
        if (hash === activeHash) {
            notice(error.message, true);
        }
    }
}

async function changeCampaign(action, scheduledAt = null) {
    if (!currentDetail || requestInProgress) {
        return;
    }
    requestInProgress = true;
    try {
        await api(`/campaigns/${currentDetail.campaign.id}/actions`, {
            method: 'POST', headers: {'Content-Type': 'application/json'}, body: JSON.stringify({action, scheduledAt})
        });
        notice('Campaign updated.');
    } catch (error) {
        notice(error.message, true);
    } finally {
        requestInProgress = false;
        refresh();
    }
}

byId('html-upload').addEventListener('change', async event => {
    const [file] = event.target.files;
    if (file) {
        try {
            if (file.size > 5 * 1024 * 1024) {
                throw new Error('Pick an HTML file smaller than 5 MB.');
            }
            byId('html-input').value = await file.text();
            byId('compose-preview').hidden = true;
        } catch (error) {
            notice(error.message, true);
        }
    }
});
byId('preview-button').addEventListener('click', () => {
    const frame = byId('compose-preview');
    preview(frame, byId('html-input').value);
    frame.hidden = false;
});

function rememberTestRecipient(email) {
    try {
        window.sessionStorage.setItem('massmailer_test_to', email);
    } catch {}
    for (const id of ['compose-test-to', 'detail-test-to']) {
        const input = byId(id);
        if (input && !input.value) input.value = email;
    }
}

try {
    const savedTestTo = window.sessionStorage.getItem('massmailer_test_to') || '';
    if (savedTestTo) {
        if (byId('compose-test-to')) byId('compose-test-to').value = savedTestTo;
        if (byId('detail-test-to')) byId('detail-test-to').value = savedTestTo;
    }
} catch {}

byId('compose-test-button').addEventListener('click', async () => {
    if (requestInProgress) return;
    const to = byId('compose-test-to').value.trim();
    const form = byId('campaign-form');
    const subject = form.elements.subject.value.trim();
    const html = byId('html-input').value;
    if (!to) {
        notice('Enter a test recipient email address.', true);
        byId('compose-test-to').focus();
        return;
    }
    if (!subject || !html.trim()) {
        notice('Enter an email subject and HTML message before sending a test email.', true);
        return;
    }
    const btn = byId('compose-test-button');
    requestInProgress = true;
    btn.disabled = true;
    try {
        const res = await api('/test-email', {
            method: 'POST',
            headers: {'Content-Type': 'application/json'},
            body: JSON.stringify({to, subject, html})
        });
        rememberTestRecipient(to);
        notice(res?.message || `Test email sent to ${to}.`);
    } catch (error) {
        notice(error.message, true);
    } finally {
        requestInProgress = false;
        btn.disabled = false;
    }
});

byId('detail-test-form').addEventListener('submit', async event => {
    event.preventDefault();
    if (!currentDetail || requestInProgress) return;
    const to = byId('detail-test-to').value.trim();
    if (!to) return;
    const btn = byId('detail-test-button');
    requestInProgress = true;
    btn.disabled = true;
    try {
        const res = await api(`/campaigns/${currentDetail.campaign.id}/test-email`, {
            method: 'POST',
            headers: {'Content-Type': 'application/json'},
            body: JSON.stringify({to})
        });
        rememberTestRecipient(to);
        notice(res?.message || `Test email sent to ${to}.`);
    } catch (error) {
        notice(error.message, true);
    } finally {
        requestInProgress = false;
        btn.disabled = false;
    }
});
byId('campaign-form').addEventListener('submit', async event => {
    event.preventDefault();
    if (requestInProgress) {
        return;
    }
    const form = event.currentTarget;
    const submit = form.querySelector('[type=submit]');
    requestInProgress = true;
    submit.disabled = true;
    try {
        const body = new FormData(form);
        for (const [name, value] of Object.entries(deliveryLimits('compose', deliverySettings))) {
            body.set(name, String(value));
        }
        const {id, invalidCount, invalidRows} = await api('/campaigns', {method: 'POST', body});
        if (invalidCount) {
            const label = invalidCount > invalidRows.length ? 'First 10 affected rows' : 'Affected rows';
            importWarning = {
                hash: `#campaign/${id}`,
                message: `Draft saved. Skipped ${invalidCount} invalid email row(s). ${label} (excluding header): ${invalidRows.join(', ')}.`
            };
        }
        form.reset();
        syncThrottling('compose');
        byId('compose-preview').hidden = true;
        location.hash = `campaign/${id}`;
    } catch (error) {
        notice(error.message, true);
    } finally {
        requestInProgress = false;
        submit.disabled = false;
    }
});
function closeModals() {
    byId('start-now-modal').hidden = true;
    byId('delete-campaign-modal').hidden = true;
}

function openStartNowModal() {
    if (!currentDetail || !deliverySettings?.smtpConfigured) return;
    const c = currentDetail.campaign;
    byId('start-now-summary').textContent =
        `Campaign "${c.title}" (${c.subject}) will immediately begin sending to ${formatNumber.format(c.pending)} pending recipient(s).`;
    if (c.review > 0) {
        byId('start-now-summary').textContent += ' Recipients needing review will stay on hold.';
    }
    if (!c.throttleEnabled) {
        byId('start-now-summary').textContent += ' Maximum speed is enabled with no hourly or daily limits.';
    }
    byId('start-now-target').textContent = deliverySettings.overrideEnabled
        ? `Messages will go to the configured test recipients via ${deliverySettings.smtpHost}:${deliverySettings.smtpPort}.`
        : `Live SMTP target: ${deliverySettings.smtpHost}:${deliverySettings.smtpPort} (From: ${deliverySettings.fromEmail}).`;
    byId('start-now-modal').hidden = false;
    byId('start-now-cancel').focus();
}

function openDeleteModal() {
    if (!currentDetail) return;
    const c = currentDetail.campaign;
    byId('delete-modal-summary').textContent =
        `Are you sure you want to delete "${c.title}" (${formatNumber.format(c.total)} recipient(s))?`;
    byId('delete-campaign-modal').hidden = false;
    byId('delete-modal-cancel').focus();
}

async function deleteCurrentCampaign() {
    if (!currentDetail || requestInProgress) return;
    const id = currentDetail.campaign.id;
    requestInProgress = true;
    closeModals();
    try {
        await api(`/campaigns/${id}`, {method: 'DELETE'});
        location.hash = '#dashboard';
        notice('Campaign deleted.');
    } catch (error) {
        notice(error.message, true);
    } finally {
        requestInProgress = false;
        refresh();
    }
}

byId('start-now-button').addEventListener('click', openStartNowModal);
byId('start-now-cancel').addEventListener('click', closeModals);
byId('start-now-confirm').addEventListener('click', () => {
    closeModals();
    changeCampaign('start-now', null);
});

byId('schedule-form').addEventListener('submit', event => {
    event.preventDefault();
    if (!deliverySettings?.smtpConfigured) {
        return;
    }
    const raw = byId('schedule-at').value;
    const timestamp = raw ? new Date(raw).getTime() : NaN;
    if (!Number.isFinite(timestamp) || timestamp <= Date.now()) {
        notice('Choose a future date and time to schedule, or use Start Now.', true);
        return;
    }
    changeCampaign('schedule', timestamp);
});

byId('delete-campaign-button').addEventListener('click', openDeleteModal);
byId('delete-modal-cancel').addEventListener('click', closeModals);
byId('delete-modal-confirm').addEventListener('click', deleteCurrentCampaign);

function openEditPanel() {
    if (!currentDetail) return;
    const c = currentDetail.campaign;
    if (!['DRAFT', 'PAUSED'].includes(c.status)) {
        notice('Pause the campaign before editing it.', true);
        return;
    }
    byId('edit-title').value = c.title;
    byId('edit-subject').value = c.subject;
    byId('edit-throttle').checked = c.throttleEnabled;
    syncThrottling('edit');
    byId('edit-max-hour').value = c.maxPerHour;
    byId('edit-max-day').value = c.maxPerDay;
    byId('edit-html').value = cachedDetailHtml || '';
    byId('edit-html-upload').value = '';
    byId('edit-preview').hidden = true;
    const panel = byId('edit-campaign-panel');
    panel.hidden = false;
    panel.scrollIntoView({behavior: 'smooth', block: 'start'});
    byId('edit-title').focus();
}

byId('edit-campaign-button').addEventListener('click', openEditPanel);
byId('edit-cancel-button').addEventListener('click', () => {
    byId('edit-campaign-panel').hidden = true;
});
byId('edit-html-upload').addEventListener('change', async event => {
    const [file] = event.target.files;
    if (file) {
        try {
            if (file.size > 5 * 1024 * 1024) {
                throw new Error('Pick an HTML file smaller than 5 MB.');
            }
            byId('edit-html').value = await file.text();
            byId('edit-preview').hidden = true;
        } catch (error) {
            notice(error.message, true);
        }
    }
});
byId('edit-preview-button').addEventListener('click', () => {
    const frame = byId('edit-preview');
    preview(frame, byId('edit-html').value);
    frame.hidden = false;
});
byId('edit-campaign-form').addEventListener('submit', async event => {
    event.preventDefault();
    if (!currentDetail || requestInProgress) return;
    const id = currentDetail.campaign.id;
    const payload = {
        title: byId('edit-title').value.trim(),
        subject: byId('edit-subject').value.trim(),
        html: byId('edit-html').value,
        ...deliveryLimits('edit', currentDetail.campaign)
    };
    const saveBtn = byId('edit-save-button');
    requestInProgress = true;
    saveBtn.disabled = true;
    try {
        await api(`/campaigns/${id}`, {
            method: 'PUT',
            headers: {'Content-Type': 'application/json'},
            body: JSON.stringify(payload)
        });
        cachedDetailId = null; // Reload updated HTML preview
        byId('edit-campaign-panel').hidden = true;
        notice('Campaign settings and throttling updated.');
    } catch (error) {
        notice(error.message, true);
    } finally {
        requestInProgress = false;
        saveBtn.disabled = false;
        refresh();
    }
});

window.addEventListener('keydown', event => {
    if (event.key === 'Escape') {
        closeModals();
    }
});

byId('pause-button').addEventListener('click', () => changeCampaign('pause'));
byId('retry-button').addEventListener('click', () => {
    if (window.confirm('Mark these recipients for retry? Retrying may send a duplicate.')) {
        changeCampaign('retry-review');
    }
});
byId('skip-button').addEventListener('click', () => changeCampaign('skip-review'));
byId('refresh-dashboard-button')?.addEventListener('click', () => { markUserInteraction(); refresh(); });
byId('refresh-detail-button')?.addEventListener('click', () => { markUserInteraction(); refresh(); });
window.addEventListener('hashchange', () => { markUserInteraction(); refresh(); });

// Auto-poll only while a campaign is actively QUEUED/SENDING, tab is visible, user is active,
// and Zephon 2-minute session expiration warning modal is not displayed.
window.setInterval(() => {
    if (document.hidden || isSessionWarningOpen()) {
        return;
    }
    if (!hasActiveQueuedWork) {
        return;
    }
    if (Date.now() - lastUserInteractionMs > IDLE_POLL_CUTOFF_MS) {
        return;
    }
    refresh();
}, 3000);

refresh();
