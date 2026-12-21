'use strict';

const $ = (id) => document.getElementById(id);

class ApiError extends Error {
    constructor(status, message, data) {
        super(message);
        this.status = status;
        this.data = data;
    }
}

/** Config currently shown in the view dialog: {name, confFileName, conf, ...} */
let shown = null;

async function api(method, path, body) {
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
    return data;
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

function closeDialogs() {
    document.querySelectorAll('dialog[open]').forEach((dialog) => dialog.close());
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
    const configs = await api('GET', '/api/configs');
    showApp();
    $('app-error').textContent = '';
    renderConfigs(configs);
}

function renderConfigs(configs) {
    const body = $('configs');
    body.replaceChildren(...configs.map(configRow));
    $('empty').hidden = configs.length > 0;
}

function configRow(config) {
    const row = document.createElement('tr');
    row.append(
        cell(config.name, 'name'),
        cell(config.owner || String(config.ownerId)),
        cell(config.address || '—', 'mono'),
    );

    const view = button('View', 'small', () => withBusy(view, () => viewConfig(config)));
    const remove = button('Delete', 'small danger', () => withBusy(remove, () => deleteConfig(config)));
    const actions = document.createElement('div');
    actions.className = 'actions';
    actions.append(view, remove);
    const actionsCell = cell('', 'row-actions');
    actionsCell.append(actions);
    row.append(actionsCell);
    return row;
}

function cell(text, className) {
    const td = document.createElement('td');
    td.textContent = text;
    if (className) {
        td.className = className;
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

// ---- View / download ----

async function viewConfig(config) {
    try {
        showConfig(await api('GET', configPath(config)));
    } catch (error) {
        reportError(error);
    }
}

function showConfig(config) {
    shown = config;
    $('view-title').textContent = config.name;
    $('view-subtitle').textContent = [config.owner, config.address].filter(Boolean).join(' · ');
    $('view-qr').src = `data:image/png;base64,${config.pngBase64}`;
    $('view-dialog').showModal();
}

function downloadShown() {
    if (!shown) {
        return;
    }
    const url = URL.createObjectURL(new Blob([shown.conf], {type: 'text/plain'}));
    const link = document.createElement('a');
    link.href = url;
    link.download = shown.confFileName;
    document.body.append(link);
    link.click();
    link.remove();
    setTimeout(() => URL.revokeObjectURL(url), 1000);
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
            await loadConfigs();
            showConfig(created);
        } catch (error) {
            if (error.status !== 401) {
                $('create-error').textContent = lockedMessage(error) || error.message;
            }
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
        showLogin();
    }
}

// ---- Init ----

document.addEventListener('DOMContentLoaded', () => {
    $('login-form').addEventListener('submit', submitLogin);
    $('create-form').addEventListener('submit', submitCreate);
    $('new-config').addEventListener('click', openCreate);
    $('logout').addEventListener('click', logout);
    $('download').addEventListener('click', downloadShown);
    document.querySelectorAll('[data-close]').forEach((element) =>
        element.addEventListener('click', () => element.closest('dialog').close()));
    // Don't keep the private key on the page after the dialog is closed
    $('view-dialog').addEventListener('close', () => {
        shown = null;
        $('view-qr').removeAttribute('src');
    });

    loadConfigs().catch((error) => {
        if (error.status === 401) {
            return; // showLogin() was called by api()
        }
        showLogin(lockedMessage(error) || error.message);
    });
});
