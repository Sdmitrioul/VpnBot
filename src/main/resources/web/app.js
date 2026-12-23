'use strict';

const $ = (id) => document.getElementById(id);

class ApiError extends Error {
    constructor(status, message, data) {
        super(message);
        this.status = status;
        this.data = data;
    }
}

/**
 * The config just created, shown in the created dialog: {name, confFileName, conf, pngBase64, ...}. The only copy of
 * its private key: the server doesn't store it.
 */
let shown = null;
/** Set when closing the created dialog was confirmed: any other close of it is undone. */
let createdCloseConfirmed = false;

async function api(method, path, body) {
    return (await request(method, path, body)).data;
}

/** @returns {Promise<{data: *, headers: Headers}>} */
async function request(method, path, body) {
    // X-Requested-With is required by the server for POST and DELETE (CSRF protection)
    const headers = {'X-Requested-With': 'fetch'};
    if (body !== undefined) {
        headers['Content-Type'] = 'application/json';
    }
    const response = await fetch(path, {
        method,
        headers,
        body: body === undefined ? undefined : JSON.stringify(body),
        credentials: 'same-origin',
        cache: 'no-store',
    });
    let data = null;
    if (response.status !== 204) {
        try {
            data = await response.json();
        } catch {
            data = null;
        }
    }
    if (!response.ok) {
        const error = new ApiError(response.status, (data && data.error) || `Request failed (${response.status})`, data);
        if (response.status === 401 && path !== '/api/auth/login') {
            showLogin();
        }
        throw error;
    }
    return {data, headers: response.headers};
}

function configPath(config) {
    return `/api/configs/${encodeURIComponent(config.ownerId)}/${encodeURIComponent(config.name)}`;
}

function showLogin(message = '') {
    closeDialogs();
    $('app-view').hidden = true;
    $('login-view').hidden = false;
    $('login-error').textContent = message;
    $('login-form').elements.username.focus();
}

function showApp() {
    $('login-view').hidden = true;
    $('app-view').hidden = false;
}

/**
 * Closes the open dialogs, but not the created config's: it can't be shown again, so it stays until its close is
 * confirmed, even when the session is lost (the login form is there once it is closed).
 */
function closeDialogs() {
    document.querySelectorAll('dialog[open]').forEach((dialog) => {
        if (dialog.id !== 'view-dialog' || !shown) {
            dialog.close();
        }
    });
}

async function withBusy(button, action) {
    button.disabled = true;
    try {
        return await action();
    } finally {
        button.disabled = false;
    }
}

function lockedMessage(error) {
    return error.status === 503 ? `${error.message}. The server must be unlocked on the host.` : null;
}

// ---- Configs table ----

async function loadConfigs() {
    const {data: configs, headers} = await request('GET', '/api/configs');
    showApp();
    $('app-error').textContent = '';
    // the server sends no handshake and transfer when it can't read the running interface
    $('live-note').hidden = headers.get('X-Live-Status') !== 'unavailable';
    renderConfigs(configs);
}

function renderConfigs(configs) {
    const body = $('configs');
    body.replaceChildren(...configs.map(configRow));
    $('empty').hidden = configs.length > 0;
}

const CARD_LABELS = ['Name', 'Owner', 'Address', 'Public key', 'Last handshake', 'Transfer'];

function configRow(config) {
    const row = document.createElement('tr');
    row.append(
        cell(config.name, 'name'),
        cell(config.owner || String(config.ownerId)),
        cell(config.address || '—', 'mono'),
        publicKeyCell(config),
        handshakeCell(config),
        transferCell(config),
    );

    // no "View": private keys are not stored, a config is shown only once, when it is created
    const remove = button('Delete', 'small danger', () => withBusy(remove, () => deleteConfig(config)));
    const actions = document.createElement('div');
    actions.className = 'actions';
    actions.append(remove);
    const actionsCell = cell('', 'row-actions');
    actionsCell.append(actions);
    row.append(actionsCell);
    // shown by app.css on narrow screens, where a row becomes a card and the table header is hidden
    CARD_LABELS.forEach((label, index) => {
        row.cells[index].dataset.label = label;
    });
    return row;
}

/** The public key: app.css shortens it in the table (the whole key is in the tooltip) and shows it whole in a card */
function publicKeyCell(config) {
    if (!config.publicKey) {
        return cell('unknown', 'mono muted', 'No public key is stored for this config: see "Check consistency"');
    }
    return cell(config.publicKey, 'mono key', config.publicKey);
}

function handshakeCell(config) {
    if (config.live === null || config.live === undefined) {
        return cell('—', 'activity muted', 'Unknown');
    }
    if (!config.live) {
        return cell('not on interface', 'activity muted', 'The running interface has no peer with this config\'s key');
    }
    if (!config.lastHandshake) {
        return cell('never', 'activity muted', 'No handshake since the interface came up');
    }
    return cell(relativeTime(config.lastHandshake), 'activity',
        new Date(config.lastHandshake * 1000).toLocaleString());
}

function transferCell(config) {
    if (!config.live || config.rxBytes === null || config.txBytes === null) {
        return cell('—', 'activity muted');
    }
    return cell(`↓ ${humanBytes(config.rxBytes)} ↑ ${humanBytes(config.txBytes)}`, 'activity',
        'Received / sent by the server since the interface came up');
}

/** "just now", "3 min ago", "5 h ago", "2 d ago" for a time in seconds since the epoch */
function relativeTime(epochSeconds) {
    const seconds = Math.floor(Date.now() / 1000 - epochSeconds);
    if (seconds < 60) {
        return seconds < 10 ? 'just now' : `${Math.max(seconds, 0)} s ago`;
    }
    const minutes = Math.floor(seconds / 60);
    if (minutes < 60) {
        return `${minutes} min ago`;
    }
    const hours = Math.floor(minutes / 60);
    if (hours < 48) {
        return `${hours} h ago`;
    }
    return `${Math.floor(hours / 24)} d ago`;
}

function humanBytes(bytes) {
    const units = ['B', 'KiB', 'MiB', 'GiB', 'TiB'];
    let value = bytes;
    let unit = 0;
    while (value >= 1024 && unit < units.length - 1) {
        value /= 1024;
        unit++;
    }
    return unit === 0 ? `${value} B` : `${value.toFixed(value < 10 ? 1 : 0)} ${units[unit]}`;
}

function cell(text, className, title) {
    const td = document.createElement('td');
    td.textContent = text;
    if (className) {
        td.className = className;
    }
    if (title) {
        td.title = title;
    }
    return td;
}

function button(text, className, onClick) {
    const element = document.createElement('button');
    element.type = 'button';
    element.textContent = text;
    element.className = className;
    element.addEventListener('click', onClick);
    return element;
}

function reportError(error) {
    if (error.status !== 401) {
        $('app-error').textContent = lockedMessage(error) || error.message;
    }
}

// ---- Consistency check ----

const DIFFERENCE_LABELS = {
    ORPHAN_PEER: 'Orphan peer',
    MISSING_PEER: 'Missing peer',
    KEY_MISMATCH: 'Key mismatch',
    NAME_MISMATCH: 'Block name mismatch',
    ALLOWED_IPS_MISMATCH: 'Allowed IPs mismatch',
    DUPLICATE: 'Duplicate',
    INVALID_PEER: 'Invalid peer',
};

async function checkConsistency() {
    try {
        renderConsistency(await api('GET', '/api/reconcile'));
    } catch (error) {
        reportError(error);
    }
}

/** After a change, an open consistency result would be stale: check again. */
async function refreshConsistencyIfShown() {
    if (!$('consistency').hidden) {
        await checkConsistency();
    }
}

function renderConsistency(report) {
    const notes = [];
    if (!report.fileAvailable) {
        notes.push(`${report.fileName} can't be read: see the server logs.`);
    }
    if (!report.liveAvailable) {
        notes.push(`Live status unavailable: ${report.vpnInterface} can't be read, so it isn't compared.`);
    }
    $('consistency-notes').textContent = notes.join(' ');
    const count = report.differences.length;
    const sources = [`${report.dbPeers} in the DB`];
    if (report.filePeers !== null) {
        sources.push(`${report.filePeers} in ${report.fileName}`);
    }
    if (report.livePeers !== null) {
        sources.push(`${report.livePeers} on ${report.vpnInterface}`);
    }
    $('consistency-summary').textContent = (count === 0
        ? 'No differences found'
        : `${count} difference${count === 1 ? '' : 's'} found`) + ` (peers: ${sources.join(', ')}).`;
    $('consistency-differences').replaceChildren(...report.differences.map(differenceItem));
    $('consistency').hidden = false;
}

function differenceItem(difference) {
    const item = document.createElement('li');
    const kind = document.createElement('span');
    kind.className = 'kind';
    kind.textContent = DIFFERENCE_LABELS[difference.kind] || difference.kind;
    item.append(kind);
    const who = [difference.name, difference.owner || (difference.ownerId === null ? null : `owner ${difference.ownerId}`)]
        .filter((part) => part !== null && part !== undefined && part !== '');
    if (who.length > 0) {
        const name = document.createElement('span');
        name.className = 'name';
        name.textContent = `${who.join(' · ')}: `;
        item.append(name);
    }
    item.append(document.createTextNode(difference.message));
    if (difference.publicKey) {
        const key = document.createElement('span');
        key.className = 'key';
        key.textContent = `Public key ${difference.publicKey}`;
        item.append(key);
    }
    return item;
}

// ---- Created config: shown once ----

function showCreated(config) {
    shown = config;
    createdCloseConfirmed = false;
    $('view-title').textContent = config.name;
    $('view-subtitle').textContent = [config.owner, config.address].filter(Boolean).join(' · ');
    $('view-qr').src = `data:image/png;base64,${config.pngBase64}`;
    $('view-dialog').showModal();
}

/** The config can't be shown again once the dialog is closed: closes it only when the user confirms. */
function closeCreatedIfConfirmed() {
    if (confirm('Close? This config can\'t be shown again: make sure you saved the .conf file or scanned '
        + 'the QR code.\n\nIf it is lost, delete the config and create a new one.')) {
        createdCloseConfirmed = true;
        $('view-dialog').close();
    }
}

/**
 * A close that wasn't confirmed (e.g. a second Escape, which browsers may not let a page cancel) shows the dialog
 * again; a confirmed one forgets the config: the private key isn't kept on the page.
 */
function onCreatedClosed() {
    if (shown && !createdCloseConfirmed) {
        $('view-dialog').showModal();
        return;
    }
    createdCloseConfirmed = false;
    shown = null;
    $('view-qr').removeAttribute('src');
}

/** iPhone, iPod or iPad (which presents itself as a Mac, but has a touch screen) */
function isIos() {
    return /iPhone|iPad|iPod/.test(navigator.userAgent)
        || (navigator.userAgent.includes('Macintosh') && navigator.maxTouchPoints > 1);
}

/**
 * On iOS the .conf goes to the system share sheet, as a file. Browsers inside apps (e.g. Telegram) ignore the download
 * attribute there: they open the blob: URL as a page, and sharing that page sends its useless address, not the file.
 */
function canShareConf() {
    return isIos() && Boolean(navigator.canShare)
        && navigator.canShare({files: [new File([''], 'client.conf', {type: 'text/plain'})]});
}

async function saveShown() {
    if (!shown) {
        return;
    }
    const {conf, confFileName} = shown;
    if (canShareConf()) {
        try {
            // only the file: with a title or text some apps send that instead
            await navigator.share({files: [new File([conf], confFileName, {type: 'text/plain'})]});
            return;
        } catch (error) {
            if (error.name === 'AbortError') {
                return; // the user closed the share sheet
            }
        }
    }
    downloadConf(conf, confFileName);
}

function downloadConf(conf, confFileName) {
    const url = URL.createObjectURL(new Blob([conf], {type: 'text/plain'}));
    const link = document.createElement('a');
    link.href = url;
    link.download = confFileName;
    document.body.append(link);
    link.click();
    link.remove();
    // not sooner: iOS Safari reads the file only after the user accepts its download prompt
    setTimeout(() => URL.revokeObjectURL(url), 60_000);
}

// ---- Delete ----

async function deleteConfig(config) {
    const owner = config.owner ? ` (${config.owner})` : '';
    if (!confirm(`Delete config "${config.name}"${owner}?\n\nThe device will lose VPN access.`)) {
        return;
    }
    try {
        await api('DELETE', configPath(config));
        await loadConfigs();
        await refreshConsistencyIfShown();
    } catch (error) {
        reportError(error);
    }
}

// ---- Create ----

function openCreate() {
    const form = $('create-form');
    form.reset();
    $('create-error').textContent = '';
    $('create-dialog').showModal();
    form.elements.name.focus();
}

async function submitCreate(event) {
    event.preventDefault();
    const form = event.target;
    const submit = form.querySelector('button[type=submit]');
    await withBusy(submit, async () => {
        try {
            const created = await api('POST', '/api/configs', {name: form.elements.name.value.trim()});
            $('create-dialog').close();
            // first: the config is shown only once, a failed refresh must not hide it
            showCreated(created);
        } catch (error) {
            if (error.status !== 401) {
                $('create-error').textContent = lockedMessage(error) || error.message;
            }
            return;
        }
        try {
            await loadConfigs();
            await refreshConsistencyIfShown();
        } catch (error) {
            reportError(error);
        }
    });
}

// ---- Login / logout ----

async function submitLogin(event) {
    event.preventDefault();
    const form = event.target;
    const submit = form.querySelector('button[type=submit]');
    await withBusy(submit, async () => {
        try {
            await api('POST', '/api/auth/login', {
                username: form.elements.username.value,
                password: form.elements.password.value,
            });
            form.reset();
            $('login-error').textContent = '';
            await loadConfigs();
        } catch (error) {
            form.elements.password.value = '';
            if (error.status === 401 && error.data && typeof error.data.attemptsLeft === 'number') {
                const left = error.data.attemptsLeft;
                $('login-error').textContent =
                    `${error.message}. ${left} attempt${left === 1 ? '' : 's'} left before the server shuts down.`;
            } else {
                $('login-error').textContent = lockedMessage(error) || error.message;
            }
        }
    });
}

async function logout() {
    try {
        await api('POST', '/api/auth/logout');
    } finally {
        renderConfigs([]);
        $('consistency').hidden = true;
        $('consistency-differences').replaceChildren();
        showLogin();
    }
}

// ---- Init ----

document.addEventListener('DOMContentLoaded', () => {
    $('login-form').addEventListener('submit', submitLogin);
    $('create-form').addEventListener('submit', submitCreate);
    $('new-config').addEventListener('click', openCreate);
    $('logout').addEventListener('click', logout);
    const check = $('check-consistency');
    check.addEventListener('click', () => withBusy(check, checkConsistency));
    $('close-consistency').addEventListener('click', () => {
        $('consistency').hidden = true;
    });
    $('download').addEventListener('click', saveShown);
    if (canShareConf()) {
        $('download').textContent = 'Share or save .conf';
    }
    $('close-created').addEventListener('click', closeCreatedIfConfirmed);
    // Escape: closed only when confirmed (a close that can't be prevented is undone in onCreatedClosed)
    $('view-dialog').addEventListener('cancel', (event) => {
        event.preventDefault();
        closeCreatedIfConfirmed();
    });
    window.addEventListener('beforeunload', (event) => {
        if (shown) {
            event.preventDefault();
            event.returnValue = '';
        }
    });
    document.querySelectorAll('[data-close]').forEach((element) =>
        element.addEventListener('click', () => element.closest('dialog').close()));
    $('view-dialog').addEventListener('close', onCreatedClosed);

    loadConfigs().catch((error) => {
        if (error.status === 401) {
            return; // showLogin() was called by api()
        }
        showLogin(lockedMessage(error) || error.message);
    });
});
