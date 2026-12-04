const call = globalThis.__oxtvHost;
const callAsync = globalThis.__oxtvHostAsync;
const sync = (name, ...args) => JSON.parse(call(name, JSON.stringify(args)));
const asyncCall = async (name, ...args) => JSON.parse(await callAsync(name, JSON.stringify(args)));

function fromBase64(value) {
    return Uint8Array.from(sync('atob', value), char => char.charCodeAt(0));
}

function toBase64(bytes) {
    let text = '';
    for (let offset = 0; offset < bytes.length; offset += 8192) {
        text += String.fromCharCode(...bytes.subarray(offset, offset + 8192));
    }
    return sync('btoa', text);
}

function bytesOf(value) {
    if (value instanceof ArrayBuffer) return new Uint8Array(value);
    if (ArrayBuffer.isView(value)) return new Uint8Array(value.buffer, value.byteOffset, value.byteLength);
    if (Array.isArray(value) && value.every(item => Number.isInteger(item) && item >= 0 && item <= 255)) {
        return Uint8Array.from(value);
    }
    throw new TypeError('Proxy body requires text, bytes or a network stream');
}

globalThis.atob ??= value => sync('atob', String(value));
globalThis.btoa ??= value => sync('btoa', String(value));
globalThis.console ??= {log() {}, debug() {}, info() {}, warn() {}, error() {}};
globalThis.TextEncoder ??= class {
    encode(value = '') { return fromBase64(sync('encodeUtf8', String(value))); }
};
globalThis.TextDecoder ??= class {
    constructor(encoding = 'utf-8') { this.encoding = String(encoding); }
    decode(value = new Uint8Array()) { return sync('decodeText', toBase64(bytesOf(value)), this.encoding); }
};

function attach(spider) {
    Object.defineProperty(globalThis, '__oxtvInvoke', {
        async value(name, args) {
            const result = await spider[name](...args);
            if (name !== 'proxy') return result ?? '';
            if (!Array.isArray(result) || result.length < 3) throw new TypeError('Invalid proxy response');
            const [status, mime, body, headers] = result;
            if (!Number.isInteger(status) || status < 100 || status > 599 || typeof mime !== 'string') {
                throw new TypeError('Invalid proxy status or MIME');
            }
            const payload = typeof body === 'string' ? {text: body} :
                body?.$tvStream != null ? {stream: body.$tvStream} : {data: toBase64(bytesOf(body))};
            return JSON.stringify({status, mime, headers: headers ?? {}, ...payload});
        }
    });
}

function requestOptions(options) {
    const {netId, ...settings} = options ?? {};
    if (settings.body instanceof ArrayBuffer || ArrayBuffer.isView(settings.body)) {
        settings.body = Array.from(bytesOf(settings.body));
    }
    return {settings, netId};
}

async function req(url, options) {
    const {settings, netId} = requestOptions(options);
    const result = await asyncCall('request', url, settings, netId);
    if (result.error == null) {
        if (settings.buffer === 1) result.content = Array.from(fromBase64(result.content));
        if (settings.buffer === 3) result.content = fromBase64(result.content).buffer;
    }
    return result;
}

async function stream(url, options) {
    const {settings, netId} = requestOptions(options);
    const {stream: token, ...result} = await asyncCall('stream', url, settings, netId);
    return {...result, token};
}

const cache = new Map();
const pending = new Map();
const tasks = new Map();
let nextTicket = 0;
const cacheKey = (key, id) => JSON.stringify([id ?? null, key]);
const cacheLocal = key => '__quickjs_cache__' + key;

function loadCached(key, id, settings, loader) {
    const address = cacheKey(key, id);
    const existing = pending.get(address);
    if (existing) return existing;
    const ticket = ++nextTicket;
    const job = new Promise((resolve, reject) => tasks.set(ticket, {resolve, reject}))
        .then(value => {
            const entry = {expires: Date.now() + settings.ttl, value};
            cache.set(address, entry);
            if (settings.persist && id == null) sync('local', 'set', cacheLocal(address), JSON.stringify(entry));
            return value;
        })
        .finally(() => pending.delete(address));
    pending.set(address, job);
    loader(ticket);
    return job;
}

function cached(key, options, id, loader, finish, refresh) {
    const settings = JSON.parse(options);
    const address = cacheKey(key, id);
    const entry = cache.get(address) ?? (settings.persist && id == null ?
        sync('local', 'get', cacheLocal(address)).value : null);
    if (!refresh && entry && entry.expires > Date.now()) {
        finish(entry.value, null, null);
    } else {
        const job = loadCached(key, id, settings, loader);
        if (!refresh && settings.stale && entry) {
            finish(entry.value, null, null);
            job.catch(() => {});
        } else {
            job.then(value => finish(value, null, null), reason => finish(null, null, {reason}));
        }
    }
    return true;
}

function clearCache(key, id) {
    const scope = id ?? null;
    if (key != null) {
        const address = cacheKey(key, scope);
        cache.delete(address);
        if (scope == null) sync('local', 'delete', cacheLocal(address));
    } else {
        for (const address of cache.keys()) if (JSON.parse(address)[0] === scope) cache.delete(address);
        if (scope == null) sync('clearPersistentCache');
    }
    return '';
}

const unsupported = name => () => { throw new Error(name + ' is unavailable on Desktop'); };

export default Object.freeze({
    siteKey: sync('siteKey'),
    attach, req, stream, openStream: stream,
    async streamRead(token, size) {
        const value = await asyncCall('read', token, size);
        return value == null ? null : fromBase64(value).buffer;
    },
    streamClose: token => sync('closeStream', token),
    session: () => sync('session'),
    closeSession(id) { clearCache(null, id); return sync('closeSession', id); },
    getUserAgent: () => sync('getUserAgent'),
    getCookie: (url, id) => sync('getCookie', url, id),
    setCookie: (url, cookie, id) => sync('setCookie', url, cookie, id),
    sleep: (ms, id) => asyncCall('sleep', ms, id),
    proxyUrl: params => sync('proxyUrl', params),
    local: (...args) => JSON.stringify(sync('local', ...args)),
    joinUrl: (...args) => sync('joinUrl', ...args),
    htmlQuery: (...args) => sync('htmlQuery', ...args),
    md5X: (...args) => sync('md5X', ...args),
    sha256X: (...args) => sync('sha256X', ...args),
    randomX: (...args) => sync('randomX', ...args),
    aesX: (...args) => sync('aesX', ...args),
    desX: (...args) => sync('desX', ...args),
    rsaX: (...args) => sync('rsaX', ...args),
    eval: (...args) => asyncCall('eval', ...args),
    cached, clearCache,
    peek(key, id) {
        const address = cacheKey(key, id);
        const entry = cache.get(address) ?? (id == null ? sync('local', 'get', cacheLocal(address)).value : null);
        return JSON.stringify(entry ? {found: true, value: JSON.parse(entry.value)} : {found: false});
    },
    cacheResolve(ticket, value, failure) {
        const task = tasks.get(ticket);
        if (!task) return;
        tasks.delete(ticket);
        if (failure) task.reject(failure.reason);
        else task.resolve(value);
    },
    openWeb: () => false,
    dialog: unsupported('Dialog'),
    emitDanmaku: unsupported('Live danmaku'),
    danmakuUrl: unsupported('Live danmaku'),
    streamBody: unsupported('Generator-backed stream'),
    download: unsupported('Managed download'),
    ws: unsupported('WebSocket'),
    connect: unsupported('WebSocket'),
    s2t: unsupported('Text conversion'),
    t2s: unsupported('Text conversion')
});
