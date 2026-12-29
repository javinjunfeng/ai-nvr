window.createAinvrPresence = function (state, api, toast) {
    'use strict';

    var $ = function (id) { return document.getElementById(id); };
    var endpoint = 'api/settings/presence';
    var fields = $('presenceSettings');
    var all = $('setPresenceAllDids');
    var devices = $('setPresenceDids');
    var hint = $('setPresenceHint');
    var status = $('presenceState');
    var dirty = false;
    var loading = false;
    var saving = false;
    var revision = 0;
    var selected = new Set();

    function refreshDevices() {
        devices.hidden = all.checked;
        if (devices.hidden) return;
        var names = new Map();
        state.devices.forEach(function (device) {
            names.set(String(device.did), device.name || device.did);
        });
        selected.forEach(function (did) {
            if (!names.has(did)) names.set(did, did + '（暂未发现）');
        });
        devices.textContent = names.size ? '' : '尚未发现摄像头';
        names.forEach(function (name, did) {
            var label = document.createElement('label');
            var input = document.createElement('input');
            input.type = 'checkbox';
            input.value = did;
            input.checked = selected.has(did);
            label.append(input, name);
            devices.appendChild(label);
        });
    }

    function render(settings) {
        $('setStationaryEnabled').checked = settings.stationaryEnabled;
        $('setLoiteringEnabled').checked = settings.loiteringEnabled;
        $('setStationarySec').value = settings.stationarySec;
        $('setLoiteringSec').value = settings.loiteringSec;
        $('setPresenceSampleSec').value = settings.sampleSec;
        selected = new Set(settings.dids);
        all.checked = !selected.size;
        refreshDevices();
        var ai = state.settings.ai || {};
        var enabled = settings.stationaryEnabled || settings.loiteringEnabled;
        status.textContent = enabled ? (all.checked ? '全部摄像头' : '已选 ' + selected.size + ' 台摄像头') : '未启用';
        hint.textContent = !enabled ? '' : !ai.enabled ? '规则已保存，启用本地 AI 检测后生效。'
            : ai.modelState !== 'ready' ? '规则已保存，等待 AI 模型就绪。' : '';
        dirty = false;
        fields.disabled = false;
    }

    async function load() {
        if (loading || dirty || saving) return;
        loading = true;
        var requestRevision = revision;
        try {
            var settings = await api(endpoint);
            if (!dirty && requestRevision === revision) render(settings);
        } catch (error) {
            if (!dirty && requestRevision === revision) hint.textContent = '读取静止与滞留设置失败：' + error.message;
        } finally {
            loading = false;
        }
    }

    function markDirty() {
        dirty = true;
        status.textContent = '尚未保存';
        hint.textContent = '';
    }

    fields.addEventListener('input', markDirty);
    fields.addEventListener('change', markDirty);
    all.addEventListener('change', refreshDevices);
    devices.addEventListener('change', function (event) {
        var input = event.target;
        if (input.checked) selected.add(input.value);
        else selected.delete(input.value);
    });

    $('btnSavePresence').addEventListener('click', async function () {
        if (saving || fields.disabled) return;
        var numbers = fields.querySelectorAll('input[type=number]');
        for (var input of numbers) {
            if (!input.reportValidity()) return;
        }
        var settings = {
            stationaryEnabled: $('setStationaryEnabled').checked,
            loiteringEnabled: $('setLoiteringEnabled').checked,
            stationarySec: $('setStationarySec').valueAsNumber,
            loiteringSec: $('setLoiteringSec').valueAsNumber,
            sampleSec: $('setPresenceSampleSec').valueAsNumber,
            dids: all.checked ? [] : Array.from(selected)
        };
        if ((settings.stationaryEnabled && settings.stationarySec < 2 * settings.sampleSec)
                || (settings.loiteringEnabled && settings.loiteringSec < 2 * settings.sampleSec)) {
            return toast('启用的检测时长至少为采样间隔的两倍', 'err');
        }
        if (!all.checked && !selected.size) return toast('请选择摄像头或勾选「全部摄像头」', 'err');
        saving = true;
        revision++;
        fields.disabled = true;
        try {
            render(await api(endpoint, { method: 'PUT', body: JSON.stringify(settings) }));
            toast('静止与滞留设置已保存', 'ok');
        } catch (error) {
            hint.textContent = '保存静止与滞留设置失败：' + error.message;
        } finally {
            fields.disabled = false;
            saving = false;
        }
    });

    return { load: load, refreshDevices: refreshDevices };
};
