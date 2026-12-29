window.createAinvrDashboard = function (state, api, updateEvBadge, loadCamEvents, refreshCardSnaps) {
    'use strict';
    var $ = function (id) { return document.getElementById(id); };
    var fmtSize = window.ainvrFormat.fmtSize;
    /* ---------- v1.2.7 首页概览（/api/dashboard，30 秒刷新） ---------- */
    function statSet(numId, subId, value, sub, cls) {
        var n = $(numId), s = $(subId);
        if (n) { n.textContent = value; }
        if (s) { s.textContent = sub || ''; }
        var card = n ? n.parentNode : null;
        if (card && card.classList) {
            card.classList.remove('ok', 'warn', 'danger');
            if (cls) { card.classList.add(cls); }
        }
    }

    async function loadDashboard() {
        try {
            var d = await api('api/dashboard');
            state.lastLoads.dashboard = Date.now(); // 新鲜度标记：解锁后 30s 内复用缓存画面
            var dev = d.devices || {}, ev = d.events || {}, rec = d.recordings || {},
                st = d.streams || {}, mo = d.motion || {};
            // v2.3.1 统计条压缩：休眠/离线/录像中并入摄像头副行；未处理并入事件副行
            var devSub = (dev.online == null ? '-' : dev.online) + ' 在线 · '
                + (dev.sleeping || 0) + ' 休眠 · ' + (dev.offline || 0) + ' 离线'
                + (dev.recording ? ' · ' + dev.recording + ' 路录像中' : '')
                + (dev.recordingFaults ? ' · ' + dev.recordingFaults + ' 路录像异常' : '');
            statSet('dsDevTotal', 'dsDevSub', dev.total == null ? '-' : dev.total,
                devSub, dev.recordingFaults ? 'danger' : (dev.offline ? 'warn' : 'ok'));
            statSet('dsToday', 'dsTodaySub', ev.today == null ? 0 : ev.today,
                '未处理 ' + (ev.unhandled == null ? 0 : ev.unhandled) + ' 条',
                ev.unhandled ? 'warn' : 'ok');
            updateEvBadge(ev.unhandled);
            statSet('dsRecFiles', 'dsRecSub', rec.files == null ? 0 : rec.files,
                fmtSize(rec.bytes));
            statSet('dsStreams', 'dsStreamsSub', st.activeUpstreams == null ? 0 : st.activeUpstreams,
                (st.activeFrameSources || 0) + ' 路兼容帧');
        } catch (e) {
            // 概览失败不打断主流程（门禁失效由 api() 统一处理）
        }
        loadCamEvents(); // 与概览同频（30 秒）刷新卡片快照，内部有签名判重
        refreshCardSnaps(); // v2.3.0 卡顶快照同频刷新
    }

    return loadDashboard;
};
