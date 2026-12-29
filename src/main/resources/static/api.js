window.createAinvrApi = function (state, noteErr, scheduleGateRelock) {
    'use strict';
    /* ---------- 门禁令牌（不依赖 Cookie，兼容跨站 iframe） ---------- */
    var TOKEN_KEY = 'ainvr_access_token';
    function getToken() {
        try {
            var v = localStorage.getItem(TOKEN_KEY);
            if (v) { return v; }
        } catch (e) { /* 落到内存兜底 */ }
        return state.memToken || '';
    }
    function setToken(t) {
        state.memToken = t || '';
        try {
            if (t) { localStorage.setItem(TOKEN_KEY, t); }
            else { localStorage.removeItem(TOKEN_KEY); }
        } catch (e) { /* 存储被禁用时仅用内存兜底 */ }
    }

    /* v1.2.16「记住解锁」：服务端令牌会话只在内存，进程重启 / 会话过期 / WebView 重新加载
       都会掉解锁态。解锁成功时保存由访问密码派生的长期凭证，页面重新探测到未解锁时静默恢复，
       避免预览页按返回后又要重新输入访问密码。主动「锁定」即清除，等价于用户主动退出。
       （localStorage 与 Cookie 双通道互为兜底。） */
    var REMEMBER_KEY = 'ainvr_access_remember';
    function getRemember() {
        try { var v = localStorage.getItem(REMEMBER_KEY); if (v) return v; }
        catch (e) { /* 分区存储不可读时继续试 Cookie */ }
        // 兜底：部分 WebView / 跨站 iframe 会重建 localStorage 分区，而同源 Cookie 仍在
        try {
            var m = document.cookie.match(/(?:^|;\s*)ainvr_access_remember=([^;]*)/);
            if (m) return decodeURIComponent(m[1]);
        } catch (e) { return ''; }
        return '';
    }
    function setRemember(t) {
        try {
            if (t) { localStorage.setItem(REMEMBER_KEY, t); }
            else { localStorage.removeItem(REMEMBER_KEY); }
        } catch (e) { /* 存储被禁用时退化为每次输入密码 */ }
        try {
            document.cookie = REMEMBER_KEY + '=' + (t ? encodeURIComponent(t) : '')
                + '; path=/; max-age=' + (t ? 2592000 : 0) + '; SameSite=Lax';
        } catch (e) { /* Cookie 不可用不影响主路径 */ }
    }
    function clearRemember() { setRemember(''); }
    /** 给无法加自定义头的 URL（<video> 媒体、<a download> 下载）追加令牌查询参数。 */
    function withToken(path) {
        var t = getToken();
        if (!t) { return path; }
        return path + (path.indexOf('?') >= 0 ? '&' : '?') + '__ainvr_t=' + encodeURIComponent(t);
    }

    /** 把后端返回的相对应用根的绝对 API 路径（如 /api/events/101/snapshot）拼上 fnOS 网关
     *  context-path，生成可直用于 <img>/<video> 的完整 URL。fetch 用相对路径会自动基于当前页面
     *  解析到 /app/{appname}/ 下；但 <img> 传入前导 / 的绝对路径会落到域名根而绕开 context-path，
     *  故在此补齐前缀（与 snapshotApiUrl 的计算方式一致）。 */
    function snapFullUrl(u) {
        if (!u) return u;
        var p = location.pathname;
        var dir = p.substring(0, p.lastIndexOf('/') + 1);
        return dir + (u.charAt(0) === '/' ? u.substring(1) : u);
    }

    async function api(path, opts) {
        opts = opts || {};
        opts.headers = Object.assign({}, opts.headers);
        // v2.2.7 兜底：字符串 body 未显式指定 Content-Type 时自动补 application/json。
        // 背景：saveAi（api/settings/ai）漏带头触发 415；同类遗漏从此在出口处统一兜住。
        // 注意：FormData 等 blob 类 body 不能设（multipart 边界由浏览器生成），仅处理字符串。
        if (typeof opts.body === 'string' && !opts.headers['Content-Type']) {
            opts.headers['Content-Type'] = 'application/json';
        }
        var tk = getToken();
        if (tk && !opts.headers['Authorization']) {
            opts.headers['Authorization'] = 'Bearer ' + tk;
        }
        var res;
        try {
            res = await fetch(path, opts);
        } catch (netErr) {
            // v2.3.1 网络类失败也进错误记录（诊断报告可见）
            noteErr('网络异常 ' + path + '：' + netErr.message);
            throw netErr;
        }
        var ct = res.headers.get('content-type') || '';
        if (ct.indexOf('application/json') >= 0) {
            var data = await res.json();
            if (!res.ok) {
                var msg = data.error || ('请求失败 HTTP ' + res.status);
                var err = new Error(msg);
                err.status = res.status;
                err.code = data.code;
                // 门禁失效（服务重启 / 会话过期 / 未解锁）：自动回到设置或解锁页（门禁/登录接口除外）
                // noRelock：探测类请求（版本、运行时长、自动解锁）失败不应把用户踢回锁屏页
                if (res.status === 401 && data.code === 'ACCESS_LOCKED' && !opts.noRelock) { scheduleGateRelock(); }
                noteErr(path + ' → HTTP ' + res.status + ' ' + msg);
                throw err;
            }
            if (/^api\/access\/(status|setup|unlock|reauth|lock)$/.test(path)
                    && data && typeof data.token === 'string' && data.token) {
                setToken(data.token);
            }
            return data;
        }
        if (!res.ok) {
            if (res.status === 401 && !opts.noRelock) { scheduleGateRelock(); }
            noteErr(path + ' → HTTP ' + res.status);
            throw new Error('请求失败 HTTP ' + res.status);
        }
        return res;
    }

    return { api, getToken, setToken, getRemember, setRemember, clearRemember, withToken, snapFullUrl };
};
