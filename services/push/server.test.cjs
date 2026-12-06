'use strict';

const assert = require('node:assert/strict');
const {createHash, randomBytes, randomUUID} = require('node:crypto');
const {once} = require('node:events');
const {DatabaseSync} = require('node:sqlite');
const {test} = require('node:test');
const {pushServer} = require('./server.cjs');

async function fixture(t, deliver, database = new DatabaseSync(':memory:'), auth = randomBytes(32).toString('hex'), reportReadToken) {
    const now = 1_800_000_000_000;
    let time = now;
    const readKeyHash = reportReadToken && createHash('sha256').update(reportReadToken).digest('hex');
    const server = pushServer(database, deliver, () => time, readKeyHash);
    server.listen(0, '127.0.0.1');
    await once(server, 'listening');
    t.after(async () => {
        await new Promise(resolve => server.close(resolve));
        database.close();
    });
    const request = (path, options) => fetch(`http://127.0.0.1:${server.address().port}${path}`, options);
    const post = async (path, body, bearer = auth) => (await request(path, {
        method: 'POST', headers: {authorization: `Bearer ${bearer}`}, body: JSON.stringify(body),
    })).status;
    return {
        register: (token, revoke = false, bearer) => post('/v1/device', {token, revoke}, bearer),
        ring: (call = randomUUID()) => post('/v1/ring', {call, at: now, proof: 'a'.repeat(64)}),
        request,
        advance: ms => { time += ms; },
        token: randomBytes(32).toString('hex'),
        now,
    };
}

test('only an accepted delivery returns success for the same ring', async t => {
    let response = {status: 503};
    let sends = 0;
    const client = await fixture(t, async () => { sends++; return response; });
    assert.equal(await client.register(client.token), 204);
    const failed = randomUUID();
    assert.equal(await client.ring(failed), 502);
    assert.equal(await client.ring(failed), 502);
    response = {status: 200};
    const accepted = randomUUID();
    assert.equal(await client.ring(accepted), 204);
    assert.equal(await client.ring(accepted), 204);
    assert.equal(sends, 2);
});

test('reports enforce their schema, protect reads and expire', async t => {
    const token = randomBytes(32).toString('hex');
    const client = await fixture(t, () => assert.fail('Unexpected call delivery'), undefined, undefined, token);
    const report = {schema: 1, profile: {device: {model: 'Test Phone', sdk: 36},
        power: {background_restricted: false}, telephony: {sim_state: 'ready'}},
        journal: {events: 1}, recent_events: ['RELAY_START']};
    const send = body => client.request('/v1/reports', {
        method: 'POST', headers: {'Content-Type': 'application/json'}, body: JSON.stringify(body),
    });
    const read = auth => client.request('/v1/reports', {headers: {Authorization: `Bearer ${auth}`}});

    assert.equal((await send({...report, phone_number: 'test'})).status, 400);
    assert.equal((await send({...report, recent_events: ['arbitrary message']})).status, 400);
    assert.equal((await send({...report, padding: 'x'.repeat(16_384)})).status, 413);
    assert.equal((await send(report)).status, 204);
    assert.equal((await client.request('/v1/reports')).status, 401);
    assert.equal((await read(client.token)).status, 401);
    const response = await read(token);
    assert.equal(response.headers.get('cache-control'), 'no-store');
    assert.deepEqual(await response.json(), {reports: [{id: 1, received: client.now, report}], next_before: null});

    client.advance(30 * 24 * 60 * 60_000);
    assert.deepEqual(await (await read(token)).json(), {reports: [], next_before: null});
});

test('connection tests keep the failed stage and retry without accepting raw diagnostic data', async t => {
    const token = randomBytes(32).toString('hex');
    const client = await fixture(t, () => assert.fail('Unexpected call delivery'), undefined, undefined, token);
    const report = {schema: 2, test: {role: 'android_receiver', model: 'Test Phone', os: '16', app: '1.0',
        bluetooth_on: true, nearby_permission: true, background_restricted: false}, attempts: [
        {stage: 'gatt', elapsed_ms: 16_000, error: 'gatt_failed', status: 133, milestones: ['discovery', 'gatt']},
        {stage: 'round_trip', elapsed_ms: 510, milestones: ['gatt', 'services', 'authentication', 'round_trip']},
    ]};
    const send = body => client.request('/v1/reports', {
        method: 'POST', headers: {'Content-Type': 'application/json'}, body: JSON.stringify(body),
    });
    assert.equal((await send({...report, test: {...report.test, bluetooth_address: 'private'}})).status, 400);
    assert.equal((await send({...report, attempts: [{...report.attempts[0], error: 'raw exception text'}]})).status, 400);
    assert.equal((await send({...report, attempts: [...report.attempts, report.attempts[1]]})).status, 400);
    assert.equal((await send(report)).status, 204);
    const response = await client.request('/v1/reports', {headers: {Authorization: `Bearer ${token}`}});
    assert.deepEqual((await response.json()).reports[0].report, report);
});

test('a token at its route limit may renew or release an existing route', async t => {
    const client = await fixture(t, () => assert.fail('Unexpected call delivery'));
    const existing = randomBytes(32).toString('hex');
    assert.equal(await client.register(client.token, false, existing), 204);
    for (let index = 1; index < 16; index++) {
        assert.equal(await client.register(client.token, false, randomBytes(32).toString('hex')), 204);
    }
    assert.equal(await client.register(client.token), 429);
    assert.equal(await client.register(client.token, false, existing), 204);
    assert.equal(await client.register(client.token, true, existing), 204);
    assert.equal(await client.register(client.token), 204);
});

test('concurrent rings are deduplicated and a late APNs rejection preserves fresh registration', async t => {
    let entered;
    let deliver;
    const waiting = new Promise(resolve => { entered = resolve; });
    const client = await fixture(t, () => deliver ? Promise.resolve({status: 200}) :
        new Promise(resolve => { deliver = resolve; entered(); }));
    assert.equal(await client.register(client.token), 204);
    const id = randomUUID();
    const first = client.ring(id);
    await waiting;
    try {
        assert.equal(await client.ring(id), 503);
        assert.equal(await client.register(client.token), 204);
    } finally {
        deliver({status: 410, timestamp: client.now});
    }
    assert.equal(await first, 502);
    assert.equal(await client.ring(), 204);
    assert.equal(await client.register(client.token, true), 204);
    assert.equal(await client.ring(), 404);
});

test('pre-migration call rows never imply delivery', async t => {
    const db = new DatabaseSync(':memory:');
    db.exec(`CREATE TABLE routes (id TEXT PRIMARY KEY, token TEXT NOT NULL, expires INTEGER NOT NULL);
        CREATE TABLE calls (route TEXT NOT NULL, id TEXT NOT NULL, sent INTEGER NOT NULL, PRIMARY KEY (route, id));`);
    const auth = randomBytes(32).toString('hex');
    const route = createHash('sha256').update(auth).digest('hex');
    const client = await fixture(t, () => assert.fail('Unexpected call delivery'), db, auth);
    const id = randomUUID();
    db.prepare('INSERT INTO calls (route, id, sent) VALUES (?, ?, ?)').run(route, id, client.now);
    assert.equal(await client.register(client.token), 204);
    assert.equal(await client.ring(id), 502);
});
