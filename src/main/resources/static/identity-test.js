window.createAinvrIdentityTest = function (state, api, fileToDataUrl) {
    'use strict';

    var $ = function (id) { return document.getElementById(id); };
    var panel = $('identityTest');
    var models = $('identityTestModels');
    var fileInput = $('identityTestFile');
    var upload = $('identityTestUpload');
    var device = $('identityTestDevice');
    var capture = $('identityTestCapture');
    var clear = $('identityTestClear');
    var status = $('identityTestStatus');
    var preview = $('identityTestPreview');
    var image = $('identityTestImage');
    var results = $('identityTestResults');
    var boxes = window.createAinvrBoxes(preview, image);
    var pending = null;
    var configVersion = 0;

    function controls() {
        upload.disabled = !!pending;
        device.disabled = !!pending || !device.options.length;
        capture.disabled = !!pending || !device.value;
        clear.textContent = pending ? '取消测试' : '清除结果';
    }

    async function refresh() {
        if (!panel.open) return;
        var previous = device.value;
        device.textContent = '';
        state.devices.forEach(function (camera) {
            if (camera.online && !camera.sleeping) {
                device.add(new Option(camera.name || camera.did, String(camera.did)));
            }
        });
        if (!device.options.length) device.add(new Option('暂无在线摄像头', ''));
        if (previous) device.value = previous;
        if (device.selectedIndex < 0) device.selectedIndex = 0;
        controls();
        var version = ++configVersion;
        models.textContent = '正在检查身份识别设置…';
        try {
            var config = await api('api/ai/recognition/config');
            if (version !== configVersion) return;
            var ai = state.settings && state.settings.ai;
            var person = config.personEnabled === false ? '未启用'
                : config.yunetReady && config.sfaceReady ? '已就绪' : '需下载 YuNet 和 SFace';
            var cat = config.catEnabled === false ? '未启用'
                : !config.catReady ? '需下载 NekoNet'
                : !ai || ai.modelState !== 'ready' ? '需下载 AI 目标检测模型' : '已就绪';
            models.textContent = config.enabled ? '人脸：' + person + ' · 家猫：' + cat
                : '身份识别未开启。请在「AI 检测」启用身份识别并保存。人脸需要 YuNet 和 SFace，家猫需要 NekoNet 和 AI 目标检测模型。';
        } catch (error) {
            if (version === configVersion) models.textContent = '读取识别设置失败：' + error.message;
        }
    }

    function reset() {
        if (pending) pending.abort();
        pending = null;
        boxes.clear();
        image.removeAttribute('src');
        preview.hidden = true;
        fileInput.value = '';
        status.textContent = '';
        results.textContent = '';
        clear.hidden = true;
        controls();
    }

    function close() {
        panel.open = false;
        configVersion++;
        models.textContent = '';
        device.textContent = '';
        reset();
    }

    function display(response, source) {
        var detections = response.detections || [];
        if (source) {
            image.src = source;
            preview.hidden = false;
            boxes.show(detections, '');
        }
        var identities = detections.filter(function (detection) { return detection.identityName; });
        status.textContent = !detections.length ? '未检测到目标，请检查模型或换一张清晰的图片。'
            : !identities.length ? '检测到目标，但没有可比对的人脸或家猫。请检查识别设置和画面清晰度。'
            : '共比对 ' + identities.length + ' 个目标，匹配 ' + identities.filter(function (item) { return item.known; }).length + ' 个。';
        identities.forEach(function (item) {
            var row = document.createElement('li');
            var name = item.known ? item.identityName : (item.identityKind === 'cat' ? '未知猫' : '未知人员');
            row.textContent = name + (Number.isFinite(item.identityScore) ? ' · 相似度 ' + item.identityScore.toFixed(3) : '');
            results.appendChild(row);
        });
    }

    async function scan(file) {
        if (!panel.open || pending || (!file && !device.value)) return;
        reset();
        var controller = new AbortController();
        pending = controller;
        clear.hidden = false;
        controls();
        status.textContent = file ? '正在识别图片…' : '正在截帧并识别…';
        try {
            var endpoint = 'api/ai/recognition/scan';
            var payload = { createEvent: false };
            if (file) {
                if (file.type !== 'image/jpeg' && file.type !== 'image/png') throw new Error('请选择 JPEG 或 PNG 图片');
                payload.imageBase64 = await fileToDataUrl(file);
                if (controller.signal.aborted) return;
            } else {
                endpoint += '/' + encodeURIComponent(device.value) + '?includeImage=true';
                payload.highRes = true;
            }
            var response = await api(endpoint, {
                method: 'POST', body: JSON.stringify(payload), signal: controller.signal
            });
            if (controller.signal.aborted) return;
            display(response, payload.imageBase64 || (response.imageBase64 && 'data:image/jpeg;base64,' + response.imageBase64));
        } catch (error) {
            if (!controller.signal.aborted) status.textContent = '识别测试失败：' + error.message;
        } finally {
            if (pending === controller) {
                pending = null;
                controls();
            }
        }
    }

    panel.addEventListener('toggle', function () { if (panel.open) refresh(); else close(); });
    upload.addEventListener('click', function () { fileInput.click(); });
    fileInput.addEventListener('change', function () { if (fileInput.files.length) scan(fileInput.files[0]); });
    capture.addEventListener('click', function () { scan(null); });
    clear.addEventListener('click', reset);

    return { refresh: refresh, close: close };
};
