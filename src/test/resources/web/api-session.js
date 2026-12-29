'use strict';

const assert = require('assert').strict;
const fs = require('fs');
const vm = require('vm');

const storage = new Map();
const state = {};
let relocks = 0;
let authorization;
let response;
const context = {
    window: {},
    localStorage: {
        getItem: key => storage.get(key),
        setItem: (key, value) => storage.set(key, value),
        removeItem: key => storage.delete(key)
    },
    fetch: async (path, options) => {
        authorization = options.headers.Authorization;
        return response;
    }
};
vm.runInNewContext(fs.readFileSync('src/main/resources/static/api.js', 'utf8'), context);
const client = context.window.createAinvrApi(state, () => {}, () => relocks++);

function request(path, method, body, status = 200) {
    response = {ok: status === 200, status, headers: {get: () => 'application/json'}, json: async () => body};
    return client.api(path, {method});
}

function assertSession(token) {
    assert.equal(state.memToken, token);
    assert.equal(storage.get('ainvr_access_token'), token);
    assert.equal(client.withToken('api/live/video'), 'api/live/video?__ainvr_t=' + token);
}

async function verify() {
    client.setToken('original');
    for (const method of ['POST', 'GET']) {
        const share = await request('api/live-share/camera', method, {active: true, token: 'share', path: 'share/share'});
        assert.equal(share.token, 'share');
        assertSession('original');
        await request('api/devices', 'GET', []);
        assert.equal(authorization, 'Bearer original');
    }
    const step = await request('api/login/start', 'POST', {token: 'login'});
    assert.equal(step.token, 'login');
    assertSession('original');
    assert.equal(relocks, 0);

    await assert.rejects(request('api/access/unlock', 'POST', {token: 'failed'}, 401), {status: 401});
    assertSession('original');
    await assert.rejects(request('api/devices', 'GET', {code: 'ACCESS_LOCKED'}, 401), {code: 'ACCESS_LOCKED'});
    assert.equal(relocks, 1);

    for (const action of ['status', 'setup', 'unlock', 'reauth', 'lock']) {
        const method = action === 'status' ? 'GET' : 'POST';
        await request('api/access/' + action, method, {configured: true, unlocked: action !== 'lock', token: action});
        assertSession(action);
    }
}

verify().catch(error => {
    console.error(error);
    process.exitCode = 1;
});
