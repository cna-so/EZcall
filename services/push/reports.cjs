'use strict';

const {createHash, timingSafeEqual} = require('node:crypto');

const minute = 60_000;
const retention = 30 * 1440 * minute;
const maxBytes = 16 * 1024;
const readLimit = 50;
const hexKey = /^[a-f0-9]{64}$/;
const readTokenPattern = /^Bearer ([a-f0-9]{64})$/;
const eventCodes = new Set(`RELAY_START RELAY_STOP RELAY_UNCLEAN_RESTART BLUETOOTH_OFF BLE_ADVERTISE_FAILED
    BLE_UNSUPPORTED BLE_SERVER_RESTART BLE_CONNECTED BLE_AUTHENTICATED BLE_HANDSHAKE_TIMEOUT BLE_DROPPED
    AUDIO_COMPONENT AUDIO_OFFERED AUDIO_ACTIVE AUDIO_FAILED AUDIO_ROUTE_SWITCH AUDIO_ENDED UPLINK_CHECK`.split(/\s+/));

const fields = (keys, check) => Object.fromEntries(keys.split(/\s+/).map(key => [key, check]));
const text = value => typeof value === 'string' && /^[^\p{C}]{0,128}$/u.test(value);
const integer = value => Number.isSafeInteger(value) && value >= 0;
const flag = value => typeof value === 'boolean';
const profile = {
    device: {...fields('manufacturer brand model device incremental release security_patch soc', text), sdk: integer},
    app: {version: text, version_code: integer},
    bluetooth: {...fields(`adapter enabled le_peripheral le_2m_phy le_coded_phy le_extended_advertising`, flag),
        le_max_advertising_data: integer},
    telephony: {feature: flag, sim_state: text, modems: integer},
    call_audio: {...fields(`pstn_audio_api handset_isolation_api enabled normal_mode_only root_available
        shizuku_running shizuku_supported interceptable uplink_confirmed_normal uplink_confirmed_redirect`, flag),
        ...fields('method remembered_route next_route', text), guided_tests: fields('REDIRECT NORMAL', text)},
    power: {...fields(`ignoring_battery_optimizations background_restricted power_save device_idle
        notifications_enabled xiaomi_family`, flag), standby_bucket: integer},
    network: {wifi: flag},
    relay: {...fields('running connected waiting_for_bluetooth nearby_permission', flag),
        ...fields('paired_receivers paused_receivers', integer)},
};
const reportFields = {
    schema: value => value === 1,
    profile,
    journal: {...fields(`events relay_starts unclean_restarts reboots links_authenticated links_dropped connected_minutes
        handshake_timeouts server_restarts bluetooth_off audio_offered audio_active audio_failed audio_route_switches`, integer),
        drops_per_connected_hour: value => typeof value === 'string' && /^\d{1,5}\.\d{2}$/.test(value)},
    recent_events: value => Array.isArray(value) && value.length <= 40 && value.every(code => eventCodes.has(code)),
};

const stages = new Set('prerequisites discovery gatt services authentication round_trip'.split(' '));
const issues = new Set(`bluetooth_off permission_denied not_paired paused relay_off location_off scan_failed gatt_failed
    services_failed auth_failed link_lost timeout send_failed`.split(/\s+/));
const attemptFields = {
    stage: value => stages.has(value), error: value => issues.has(value),
    status: value => integer(value) && value <= 65_535,
    elapsed_ms: value => integer(value) && value <= 120_000,
    milestones: value => Array.isArray(value) && value.length <= stages.size && value.every(stage => stages.has(stage)),
};
const testFields = {
    schema: value => value === 2,
    test: {role: value => ['sender', 'android_receiver', 'iphone_receiver'].includes(value),
        ...fields('model os app', text),
        ...fields('bluetooth_on nearby_permission power_save battery_optimized background_restricted', flag)},
    attempts: value => Array.isArray(value) && value.length >= 1 && value.length <= 2 && value.every(attempt =>
        validFields(attempt, attemptFields) && stages.has(attempt.stage) && integer(attempt.elapsed_ms) &&
        Array.isArray(attempt.milestones) && (attempt.error != null || attempt.stage === 'round_trip')),
};

function validFields(value, rules) {
    return value !== null && typeof value === 'object' && !Array.isArray(value) &&
        Object.entries(value).every(([key, item]) => {
            if (!Object.hasOwn(rules, key)) return false;
            const rule = rules[key];
            return typeof rule === 'function' ? item === null || rule(item) : validFields(item, rule);
        });
}

function validReport(value) {
    if (value?.schema === 2) {
        return validFields(value, testFields) && !!value.test?.role && !!value.test?.model?.trim() &&
            !!value.test.os?.trim() && Array.isArray(value.attempts);
    }
    return validFields(value, reportFields) && value.schema === 1 && !!value.profile?.device?.model?.trim() &&
        integer(value.profile.device.sdk) && !!value.journal && Array.isArray(value.recent_events);
}

function connectionReports(database, clock, readKeyHash) {
    if (!hexKey.test(readKeyHash ?? '')) return null;
    const readKeyDigest = Buffer.from(readKeyHash, 'hex');
    database.exec(`
        CREATE TABLE IF NOT EXISTS connection_reports (
            id INTEGER PRIMARY KEY AUTOINCREMENT, received INTEGER NOT NULL, report TEXT NOT NULL);
        CREATE INDEX IF NOT EXISTS connection_reports_by_received ON connection_reports(received);
    `);
    const expire = database.prepare('DELETE FROM connection_reports WHERE received <= ?');
    const recent = database.prepare('SELECT count(*) AS total FROM connection_reports WHERE received > ?');
    const count = database.prepare('SELECT count(*) AS total FROM connection_reports');
    const save = database.prepare('INSERT INTO connection_reports (received, report) VALUES (?, ?)');
    const list = database.prepare('SELECT id, received, report FROM connection_reports WHERE id < ? ORDER BY id DESC LIMIT ?');
    const cleanup = setInterval(() => {
        try { expire.run(clock() - retention); }
        catch { console.warn('Connection report cleanup failed'); }
    }, 60 * minute).unref();

    return {close: () => clearInterval(cleanup), async handle(req, res, url) {
        if (req.method === 'GET') {
            const key = readTokenPattern.exec(req.headers.authorization ?? '')?.[1];
            if (!key || !timingSafeEqual(readKeyDigest, createHash('sha256').update(key).digest())) {
                return res.writeHead(401).end();
            }
            const before = Number(url.searchParams.get('before') ?? Number.MAX_SAFE_INTEGER);
            if (!Number.isSafeInteger(before) || before < 1) return res.writeHead(400).end();
            expire.run(clock() - retention);
            const reports = list.all(before, readLimit).map(row => ({...row, report: JSON.parse(row.report)}));
            res.writeHead(200, {'Content-Type': 'application/json'}).end(JSON.stringify({reports,
                next_before: reports.length === readLimit ? reports.at(-1).id : null}));
            return;
        }
        if (req.method !== 'POST') return res.writeHead(405, {Allow: 'GET, POST'}).end();
        if (req.headers['content-type']?.split(';')[0].trim() !== 'application/json') return res.writeHead(415).end();
        const chunks = [];
        let bytes = 0;
        let value;
        try {
            for await (const chunk of req.iterator({destroyOnReturn: false})) {
                bytes += chunk.length;
                if (bytes > maxBytes) return res.writeHead(413, {Connection: 'close'}).end();
                chunks.push(chunk);
            }
            value = JSON.parse(Buffer.concat(chunks).toString('utf8'));
        } catch { return res.writeHead(400).end(); }
        if (!validReport(value)) return res.writeHead(400).end();
        const now = clock();
        expire.run(now - retention);
        // Bound storage and write load without tracking device identifiers or addresses.
        if (recent.get(now - minute).total >= 60 || count.get().total >= 5_000) {
            return res.writeHead(429, {'Retry-After': '60'}).end();
        }
        save.run(now, JSON.stringify(value));
        return res.writeHead(204).end();
    }};
}

module.exports = {connectionReports};
