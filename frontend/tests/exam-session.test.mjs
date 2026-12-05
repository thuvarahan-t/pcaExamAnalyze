import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { test } from 'node:test';
import { runInNewContext } from 'node:vm';

const source = readFileSync(new URL('../static/js/exam-session.js', import.meta.url), 'utf8');
const draftKey = 'pca-mcq-session-17';
const queueKey = 'pca-mcq-pending-17';
const finalKey = 'pca-mcq-final-17';
const resultUrl = '/exam/p/the-paper/result';
const exactAnswers = { 1: 2, 2: null, 3: 1 };

function reply(status, json) {
    return { status, ok: status >= 200 && status < 300, json: async () => json };
}

function accepted(answers = exactAnswers) {
    return reply(200, { status: 'SUBMITTED', saved: 2, answers, redirect: resultUrl });
}

function element() {
    const children = new Map();
    return {
        style: {},
        dataset: {},
        classList: { add() {}, remove() {}, toggle() {} },
        querySelector(selector) {
            if (!children.has(selector)) children.set(selector, element());
            return children.get(selector);
        },
        setAttribute() {},
        appendChild() {},
        remove() {}
    };
}

function loadSession({ responses, entries = [], storageAllowed = true, remaining = '-1' }) {
    const body = element();
    body.dataset = { submission: '17', total: '3', remaining };
    const listeners = new Map();
    const elements = new Map();
    const sheet = element();
    const form = element();
    const buttons = [
        { name: 'q1', value: '2', checked: true },
        { name: 'q1', value: '3', checked: false },
        { name: 'q2', value: '2', checked: false },
        { name: 'q3', value: '1', checked: true }
    ];
    sheet.querySelectorAll = selector => selector.endsWith(':checked') ? buttons.filter(button => button.checked) : buttons;
    sheet.addEventListener = (name, callback) => listeners.set('sheet-' + name, callback);
    form.addEventListener = (name, callback) => listeners.set('form-' + name, callback);
    Object.assign(form.querySelector('input[name="_csrf"]'), { name: '_csrf', value: 'prior' });
    for (const button of buttons) elements.set(button.name + 'o' + button.value, button);
    elements.set('answerSheet', sheet);
    elements.set('submitForm', form);
    const storage = new Map(entries);
    const requests = [];
    const timers = new Map();
    let nextTimer = 0;
    let now = 10000;
    const page = {
        PcaDialog: { confirm: async () => true },
        location: { href: '/exam/session/17' },
        addEventListener(name, callback) { listeners.set(name, callback); },
        setTimeout(callback) { timers.set(++nextTimer, callback); return nextTimer; },
        clearTimeout(id) { timers.delete(id); },
        setInterval() { return 0; },
        clearInterval() {}
    };
    const localStorage = {
        getItem: key => storage.get(key) ?? null,
        setItem(key, value) {
            if (!storageAllowed) throw new Error('Storage unavailable');
            storage.set(key, value);
        },
        removeItem: key => storage.delete(key)
    };
    const document = {
        body,
        getElementById(id) {
            if (id.startsWith('paperPreview')) return null;
            if (!elements.has(id)) elements.set(id, element());
            return elements.get(id);
        },
        visibilityState: 'visible',
        addEventListener(name, callback) { listeners.set(name, callback); },
        querySelectorAll() { return []; },
        createElement: element
    };
    runInNewContext(source, {
        document, window: page, localStorage, URLSearchParams, Date: { now: () => now },
        fetch: async (url, options) => {
            requests.push([url, new URLSearchParams(options.body)]);
            if (!responses.length) throw new Error('Unexpected request: ' + url);
            const response = responses.shift();
            if (response instanceof Error) throw response;
            return response;
        }
    });
    const settle = () => new Promise(resolve => setImmediate(resolve));
    return {
        buttons, page, storage, requests, document,
        async submit() {
            listeners.get('form-submit')({ preventDefault() {} });
            await settle();
        },
        async showAfter(milliseconds) {
            now += milliseconds;
            listeners.get('visibilitychange')();
            await settle();
        },
        async runTimer() {
            const next = timers.entries().next().value;
            assert.ok(next, 'a timer was scheduled');
            timers.delete(next[0]);
            next[1]();
            await settle();
        }
    };
}

test('requires committed choices to match even when the saved count matches', async () => {
    const otherDraft = ['pca-mcq-session-18', '{"1":2}'];
    const session = loadSession({
        responses: [accepted({ ...exactAnswers, 1: 3 }), accepted()],
        entries: [otherDraft]
    });

    await session.submit();
    assert.equal(session.page.location.href, '/exam/session/17');
    assert.equal(session.requests[0][1].get('snapshot'), '1');
    assert.equal(session.requests[0][1].get('q2'), '');
    assert.deepEqual(JSON.parse(session.storage.get(finalKey)).answers, exactAnswers);
    assert.ok(session.buttons.every(button => button.disabled));

    session.buttons[0].checked = false;
    await session.runTimer();
    assert.equal(session.requests[1][1].get('q1'), '2', 'retry uses frozen selection');
    assert.equal(session.page.location.href, resultUrl);
    assert.equal(session.storage.has(finalKey), false);
    assert.equal(session.storage.get(otherDraft[0]), otherDraft[1]);
});

test('keeps a draft on connection errors and on a terminal Needs Review response', async () => {
    const session = loadSession({ responses: [
        new Error('Connection lost'),
        reply(409, { status: 'NEEDS_REVIEW', message: 'The time to confirm has ended.' })
    ] });

    await session.submit();
    assert.equal(session.page.location.href, '/exam/session/17');
    await session.runTimer();
    assert.equal(session.page.location.href, '/exam/session/17');
    assert.deepEqual(JSON.parse(session.storage.get(finalKey)).answers, exactAnswers);
    assert.match(session.document.getElementById('saveState').textContent, /confirm has ended/);
    await session.submit();
    assert.equal(session.requests.length, 2);
});

test('resumes a same-paper final snapshot on reload and refreshes a stale security token', async () => {
    const session = loadSession({
        entries: [[finalKey, JSON.stringify({ answers: exactAnswers })]],
        responses: [
            reply(403, {}),
            reply(200, { parameterName: '_csrf', token: 'current' }),
            accepted()
        ]
    });
    await session.runTimer();
    assert.deepEqual(session.requests.map(([url]) => url), [
        '/exam/session/17/finish', '/exam/session/17/csrf', '/exam/session/17/finish'
    ]);
    assert.equal(session.requests[2][1].get('_csrf'), 'current');
    assert.equal(session.requests[2][1].get('q2'), '');
    assert.equal(session.page.location.href, resultUrl);
});

test('can confirm while local storage is blocked', async () => {
    const session = loadSession({ storageAllowed: false, responses: [accepted()] });
    await session.submit();
    assert.equal(session.page.location.href, resultUrl);
});

test('the timer sends the same complete snapshot including unanswered questions', async () => {
    const session = loadSession({ remaining: '4', responses: [accepted()] });
    await session.showAfter(120000);
    assert.ok(session.storage.has(finalKey), 'the snapshot is frozen before the network delay');
    session.buttons[0].checked = false;
    await session.runTimer();
    assert.equal(session.requests[0][1].get('q1'), '2');
    assert.equal(session.requests[0][1].get('q2'), '');
    assert.equal(session.page.location.href, resultUrl);
});

test('a rejected autosave preserves the pending answer while the page still permits final verification', async () => {
    const existingPending = JSON.stringify({ 3: { o: 1, v: 3 } });
    const session = loadSession({
        entries: [[draftKey, '{"1":2,"3":1}'], [queueKey, existingPending]],
        responses: [reply(422, {}), accepted()]
    });
    await new Promise(resolve => setImmediate(resolve));
    assert.deepEqual(JSON.parse(session.storage.get(queueKey)), JSON.parse(existingPending));
    await session.submit();
    assert.equal(session.requests[1][1].get('q3'), '1');
    assert.equal(session.page.location.href, resultUrl);
});

test('a stalled security-token refresh times out so verification can retry', async () => {
    const session = loadSession({ responses: [
        reply(403, {}), new Promise(() => {}), reply(403, {}),
        reply(200, { parameterName: '_csrf', token: 'current' }), accepted()
    ] });
    await session.submit();
    await session.runTimer();
    assert.equal(session.page.location.href, '/exam/session/17');
    assert.ok(session.storage.has(finalKey));

    await session.runTimer();
    assert.equal(session.page.location.href, resultUrl);
    assert.deepEqual(session.requests.map(([url]) => url.split('/').at(-1)), [
        'finish', 'csrf', 'finish', 'csrf', 'finish'
    ]);
});

test('a refused answer does not stop other queued answers from being saved', async () => {
    const pending = { 1: { o: 2, v: 1 }, 3: { o: 1, v: 2 } };
    const session = loadSession({
        entries: [[queueKey, JSON.stringify(pending)]],
        responses: [reply(422, {}), reply(200, { saved: true })]
    });
    await new Promise(resolve => setImmediate(resolve));
    assert.deepEqual(session.requests.map(([, data]) => data.get('question')), ['1', '3']);
    assert.deepEqual(JSON.parse(session.storage.get(queueKey)), { 1: pending[1] });
});

test('acknowledged local selections cannot replace newer server selections on reload', async () => {
    const session = loadSession({
        entries: [[draftKey, '{"1":3,"3":1}'], [queueKey, '{}']],
        responses: [accepted()]
    });
    await session.submit();
    assert.equal(session.requests.length, 1);
    assert.equal(session.requests[0][1].get('q1'), '2');
    assert.equal(session.page.location.href, resultUrl);
});

test('an HTTP success without an autosave receipt keeps the answer queued', async () => {
    const pending = { 1: { o: 2, v: 1 } };
    const session = loadSession({
        entries: [[queueKey, JSON.stringify(pending)]],
        responses: [reply(200, {}), reply(200, { saved: true })]
    });
    await new Promise(resolve => setImmediate(resolve));
    assert.deepEqual(JSON.parse(session.storage.get(queueKey)), pending);
    await session.runTimer();
    assert.deepEqual(JSON.parse(session.storage.get(queueKey)), {});
});
