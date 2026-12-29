(function () {
    'use strict';

    function dimensions(media) {
        if (media.tagName === 'VIDEO') return [media.videoWidth, media.videoHeight];
        if (media.tagName === 'IMG') return [media.naturalWidth, media.naturalHeight];
        return [media.width, media.height];
    }

    function describe(item, eventType) {
        var names = { person: '人员', pet: '宠物', vehicle: '车辆', cat: '猫', dog: '狗', face: '人脸' };
        var name = item.identityName || names[item.label] || names[item.type] || '目标';
        var score = item.identityName ? item.identityScore : item.score;
        if (Number.isFinite(score)) name += ' · ' + score.toFixed(2);
        var color = '#475569';
        if (item.known) color = item.identityKind === 'cat' ? '#0369c0' : '#047857';
        else if (item.identityName) color = '#b45309';
        if (eventType === 'stationary' || eventType === 'loitering') {
            color = '#c52233';
            name += eventType === 'stationary' ? ' · 静止' : ' · 滞留';
            if (Number.isFinite(item.durationSec)) name += ' ' + item.durationSec + ' 秒';
        }
        return { name: name, color: color };
    }

    window.createAinvrBoxes = function (container, media) {
        var layer = document.createElement('div');
        layer.className = 'ai-box-layer';
        layer.hidden = true;
        container.appendChild(layer);

        function fit() {
            if (!layer.childElementCount) return;
            var [width, height] = dimensions(media);
            var scale = Math.min(media.clientWidth / width, media.clientHeight / height);
            layer.hidden = !width || !height || !scale;
            if (layer.hidden) return;
            layer.style.left = media.offsetLeft + (media.clientWidth - width * scale) / 2 + 'px';
            layer.style.top = media.offsetTop + (media.clientHeight - height * scale) / 2 + 'px';
            layer.style.width = width * scale + 'px';
            layer.style.height = height * scale + 'px';
            layer.querySelectorAll('.ai-box-label').forEach(function (label) {
                var left = Number(label.dataset.left) * layer.clientWidth;
                var top = Number(label.dataset.top) * layer.clientHeight;
                label.style.left = Math.max(0, Math.min(left, layer.clientWidth - label.offsetWidth)) + 'px';
                label.style.top = Math.max(0, top >= label.offsetHeight ? top - label.offsetHeight : 0) + 'px';
            });
        }
        if (window.ResizeObserver) new ResizeObserver(fit).observe(media);
        else window.addEventListener('resize', fit);
        if (media.tagName === 'IMG') media.addEventListener('load', fit);
        if (media.tagName === 'VIDEO') media.addEventListener('resize', fit);

        function clear() {
            layer.hidden = true;
            layer.textContent = '';
        }

        function show(detections, eventType) {
            clear();
            (detections || []).forEach(function (item) {
                if (!item || !Array.isArray(item.box) || item.box.length !== 4 || !item.box.every(Number.isFinite)) return;
                var [top, left, bottom, right] = item.box.map(value => Math.min(1, Math.max(0, value)));
                if (right <= left || bottom <= top) return;
                var info = describe(item, eventType);
                var box = document.createElement('div');
                box.className = 'ai-box';
                box.style.setProperty('--box-color', info.color);
                box.style.left = left * 100 + '%';
                box.style.top = top * 100 + '%';
                box.style.width = (right - left) * 100 + '%';
                box.style.height = (bottom - top) * 100 + '%';
                var label = document.createElement('span');
                label.className = 'ai-box-label';
                label.style.setProperty('--box-color', info.color);
                label.dataset.left = left;
                label.dataset.top = top;
                label.textContent = info.name;
                layer.append(box, label);
            });
            fit();
            return layer.childElementCount > 0;
        }
        return { show: show, clear: clear };
    };

    window.createAinvrPreviewAi = function (state, api) {
        var get = id => document.getElementById(id);
        var enabled = get('previewAiEnabled');
        var scanButton = get('previewAiScan');
        var status = get('previewAiStatus');
        var mediaList = ['previewCanvas', 'compatFrame', 'previewVideo'].map(get);
        var layers = new Map(mediaList.map(media => [media, window.createAinvrBoxes(get('videoWrap'), media)]));
        var timer, expiry, pending;
        var revision = 0;

        function clear() {
            clearTimeout(expiry);
            layers.forEach(layer => layer.clear());
        }

        function activeMedia() {
            if (!get('previewLoading').hidden || !get('previewHint').hidden) return null;
            return mediaList.find(media => !media.hidden && media.clientWidth && media.clientHeight);
        }

        function reset() {
            revision++;
            clearTimeout(timer);
            clear();
            if (pending) pending.abort();
            pending = null;
            scanButton.disabled = false;
            status.textContent = enabled.checked ? '等待画面' : '按需识别当前画面';
            if (enabled.checked && !document.hidden) timer = setTimeout(scan, 400);
        }

        async function scan() {
            var did = state.previewDid;
            if (!did || pending || document.hidden || get('previewModal').hidden) return;
            clearTimeout(timer);
            var token = revision;
            var started = Date.now();
            var media = activeMedia();
            var request = new AbortController();
            pending = request;
            var timeout = setTimeout(() => request.abort(), 10000);
            scanButton.disabled = true;
            try {
                if (!media || (media.tagName === 'VIDEO' && media.readyState < 2)) {
                    clear();
                    status.textContent = '等待画面';
                    return;
                }
                var [width, height] = dimensions(media);
                if (!width || !height) {
                    clear();
                    status.textContent = '等待画面';
                    return;
                }
                var frame = document.createElement('canvas');
                var scale = Math.min(1, 1280 / Math.max(width, height));
                frame.width = Math.round(width * scale);
                frame.height = Math.round(height * scale);
                frame.getContext('2d').drawImage(media, 0, 0, frame.width, frame.height);
                status.textContent = '正在识别…';
                var result = await api('api/ai/recognition/scan', {
                    method: 'POST', signal: request.signal,
                    body: JSON.stringify({ did: did, createEvent: false, imageBase64: frame.toDataURL('image/jpeg', 0.9) })
                });
                if (token !== revision || state.previewDid !== did) return;
                clear();
                if (media !== activeMedia() || Date.now() - started > 5000) {
                    status.textContent = '画面已过期';
                    return;
                }
                var found = layers.get(media).show(result.detections);
                status.textContent = found ? '检测到 ' + result.detections.length + ' 个目标' : '未检测到目标';
                expiry = setTimeout(function () {
                    clear();
                    if (!pending) status.textContent = enabled.checked ? '等待下一帧' : '按需识别当前画面';
                }, enabled.checked ? 2600 : 4500);
            } catch (error) {
                if (token !== revision) return;
                clear();
                status.textContent = request.signal.aborted ? '识别超时' : '识别失败';
                status.title = error.message;
            } finally {
                clearTimeout(timeout);
                if (token === revision) {
                    pending = null;
                    scanButton.disabled = false;
                    if (enabled.checked) timer = setTimeout(scan, Math.max(500, 2000 - (Date.now() - started)));
                }
            }
        }

        enabled.addEventListener('change', reset);
        scanButton.addEventListener('click', scan);
        document.addEventListener('visibilitychange', reset);
        return { reset: reset, stop: function () { enabled.checked = false; reset(); } };
    };
})();
