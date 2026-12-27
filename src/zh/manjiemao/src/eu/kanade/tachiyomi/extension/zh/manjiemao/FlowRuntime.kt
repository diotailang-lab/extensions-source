package eu.kanade.tachiyomi.extension.zh.manjiemao

import android.util.Base64
import app.cash.quickjs.QuickJs
import keiyoushi.utils.applicationContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.util.concurrent.Callable
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors

/**
 * 运行漫界猫阅读器脚本（reader-ui.*.js）的 QuickJS 沙箱。
 *
 * 站点正文使用自研的字节码流变换（[Wu]），并做了商业级混淆，无法脱离其脚本运行；
 * 这里把官方脚本下载后在 QuickJS 里求值，只调用其 [Wu] 完成字节变换，RSA/AES 由 Kotlin 侧完成。
 *
 * QuickJS 的栈溢出检查以「创建运行时的线程」的栈地址为基准：若在别的线程（如 OkHttp 图片线程）
 * 调用同一引擎，算出的栈差会巨大并误报 "stack overflow"。因此引擎的所有调用都提交到这个
 * 单线程执行器，保证创建与使用始终在同一线程。
 *
 * 脚本正文与地址会缓存到应用 cacheDir：进程被重建后，即使本次会话没先走过 getPageList，
 * 首次解密时也能自动从磁盘（缺失时按固定地址下载）恢复沙箱，不依赖内存会话。
 */
internal object FlowRuntime {
    private val executor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "manjiemao-quickjs").apply { isDaemon = true }
    }
    private var engine: QuickJs? = null
    private var loadedUrl: String? = null

    private const val SCRIPT_URL_CACHE = "manjiemao_reader_script.url"
    private const val SCRIPT_BODY_CACHE = "manjiemao_reader_script.js"
    private const val LEGACY_SCRIPT_URL = "https://www.manjiemao.com/js/reader-ui.35ce2fc69c38.js"
    private const val UA = "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36"

    private fun <T> onEngineThread(block: () -> T): T {
        val future = executor.submit(Callable { block() })
        try {
            return future.get()
        } catch (e: ExecutionException) {
            val cause = e.cause
            if (cause is IllegalStateException) throw cause
            throw IllegalStateException("漫界猫：阅读器脚本执行失败（${cause?.message ?: e.message}）", cause ?: e)
        } catch (e: InterruptedException) {
            future.cancel(true)
            Thread.currentThread().interrupt()
            throw IllegalStateException("漫界猫：阅读器脚本执行被中断", e)
        }
    }

    /** 由 getPageList 显式加载：缓存脚本并在引擎线程上初始化沙箱。 */
    fun ensureLoaded(scriptUrl: String, scriptSource: String) {
        saveScript(scriptUrl, scriptSource)
        onEngineThread {
            if (engine != null && loadedUrl == scriptUrl) return@onEngineThread
            prepareSync(scriptUrl, scriptSource)
        }
    }

    /** Wu(1)：配置明文 -> JSON 文本。 */
    fun wuConfigToJson(intermediate: ByteArray): String = onEngineThread {
        val qjs = ensureEngine()
        val b64 = Base64.encodeToString(intermediate, Base64.NO_WRAP)
        val out = qjs.evaluate("JSON.stringify(__mjm.Wu(1, __u8('$b64')))")
        out as? String ?: error("漫界猫：配置解析失败")
    }

    /** Wu(3)：图片响应字节 -> AES-CBC 密文（长度对齐 16）。 */
    fun wuImage(data: ByteArray): ByteArray = onEngineThread {
        val qjs = ensureEngine()
        val b64 = Base64.encodeToString(data, Base64.NO_WRAP)
        val out = qjs.evaluate("__b64(__mjm.Wu(3, __u8('$b64')))")
        val text = out as? String ?: error("漫界猫：图片数据变换失败")
        Base64.decode(text, Base64.DEFAULT)
    }

    // 以下函数只在引擎线程内调用
    private fun ensureEngine(): QuickJs {
        engine?.let { return it }
        val dir = applicationContext.cacheDir
        val bodyFile = File(dir, SCRIPT_BODY_CACHE)
        val urlFile = File(dir, SCRIPT_URL_CACHE)
        val cachedUrl = if (urlFile.exists()) urlFile.readText().trim() else ""
        val url = cachedUrl.ifEmpty { LEGACY_SCRIPT_URL }
        val source = if (bodyFile.exists()) bodyFile.readText() else fetchScript(url)
        prepareSync(url, source)
        return engine ?: error("漫界猫：阅读器脚本尚未初始化")
    }

    private fun prepareSync(scriptUrl: String, scriptSource: String) {
        reset()

        val idx = scriptSource.indexOf(IIFE_OPEN)
        check(idx >= 0) { "漫界猫：阅读器脚本结构已变更" }
        val cut = idx + IIFE_OPEN.length
        val patched = scriptSource.substring(0, cut) +
            "globalThis.__expose=()=>{globalThis.__mjm={Wu};};" +
            scriptSource.substring(cut)

        val qjs = QuickJs.create()
        try {
            qjs.evaluate(PRELUDE)
            // 脚本可能在 DOM 初始化阶段抛错，但 __expose 在 IIFE 入口就通过闭包登记了 Wu
            runCatching { qjs.evaluate(patched) }
            qjs.evaluate("__expose()")
            val ok = qjs.evaluate("typeof __mjm === 'object' && typeof __mjm.Wu === 'function'")
            check(ok == true) { "漫界猫：阅读器脚本初始化失败" }
        } catch (e: Exception) {
            runCatching { qjs.close() }
            throw IllegalStateException("漫界猫：阅读器脚本初始化失败（${e.message}）", e)
        }
        engine = qjs
        loadedUrl = scriptUrl
        saveScript(scriptUrl, scriptSource)
    }

    private fun saveScript(scriptUrl: String, scriptSource: String) {
        runCatching {
            val dir = applicationContext.cacheDir
            File(dir, SCRIPT_BODY_CACHE).writeText(scriptSource)
            File(dir, SCRIPT_URL_CACHE).writeText(scriptUrl)
        }
    }

    private fun fetchScript(url: String): String {
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", UA)
            .header("Referer", "https://www.manjiemao.com/")
            .build()
        OkHttpClient().newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw IllegalStateException("漫界猫：阅读器脚本下载失败（HTTP ${response.code}）")
            return response.body.string()
        }
    }

    private fun reset() {
        runCatching { engine?.close() }
        engine = null
        loadedUrl = null
    }

    private const val IIFE_OPEN = "(()=>{"

    // 纯 JS 的浏览器环境桩：QuickJS 没有 DOM / atob / btoa / 定时器等，按脚本实际用到的最小集补齐。
    private const val PRELUDE = """
globalThis.window = globalThis;
globalThis.self = globalThis;
if (typeof atob === 'undefined') {
  const ALPHA = 'ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/';
  const LOOK = {};
  for (let i = 0; i < ALPHA.length; i++) LOOK[ALPHA[i]] = i;
  globalThis.atob = function (s) {
    s = String(s).replace(/[ \t\n\f\r]/g, '').replace(/=+$/, '');
    let out = '', buf = 0, bits = 0;
    for (let i = 0; i < s.length; i++) {
      const c = s[i];
      let v;
      if (c === '-') v = 62; else if (c === '_') v = 63; else { v = LOOK[c]; if (v === undefined) throw new Error('bad base64'); }
      buf = (buf << 6) | v; bits += 6;
      if (bits >= 8) { bits -= 8; out += String.fromCharCode((buf >> bits) & 0xff); }
    }
    return out;
  };
  globalThis.btoa = function (str) {
    let out = '';
    for (let i = 0; i < str.length; i += 3) {
      const a = str.charCodeAt(i) & 0xff;
      const b = i + 1 < str.length ? str.charCodeAt(i + 1) & 0xff : 0;
      const c = i + 2 < str.length ? str.charCodeAt(i + 2) & 0xff : 0;
      out += ALPHA[a >> 2] + ALPHA[((a & 3) << 4) | (b >> 4)]
        + (i + 1 < str.length ? ALPHA[((b & 15) << 2) | (c >> 6)] : '=')
        + (i + 2 < str.length ? ALPHA[c & 63] : '=');
    }
    return out;
  };
}
function stubEl(tag) {
  return {
    tagName: String(tag || 'div').toUpperCase(), style: {}, dataset: {}, hidden: false, textContent: '', innerHTML: '', className: '', children: [],
    classList: { add() {}, remove() {}, toggle() {}, contains() { return false; } },
    addEventListener() {}, removeEventListener() {}, append() {}, appendChild(c) { return c; }, replaceChildren() {},
    removeAttribute() {}, setAttribute() {}, getAttribute() { return null; },
    querySelector() { return stubEl('div'); }, querySelectorAll() { return []; },
    closest() { return null; }, focus() {}, click() {}, remove() {},
  };
}
globalThis.document = {
  getElementById() { return stubEl('section'); },
  querySelector() { return stubEl('div'); },
  querySelectorAll() { return []; },
  createElement(tag) { return stubEl(tag); },
  addEventListener() {}, removeEventListener() {}, body: stubEl('body'), documentElement: stubEl('html'), hidden: false, visibilityState: 'visible',
};
globalThis.location = { href: 'https://www.manjiemao.com/', pathname: '/', host: 'www.manjiemao.com', hostname: 'www.manjiemao.com', protocol: 'https:', origin: 'https://www.manjiemao.com' };
globalThis.navigator = { userAgent: 'Mozilla/5.0' };
try { globalThis.localStorage = { getItem() { return null; }, setItem() {}, removeItem() {} }; } catch (e) {}
globalThis.addEventListener = function () {};
globalThis.removeEventListener = function () {};
globalThis.IntersectionObserver = class { constructor() {} observe() {} unobserve() {} disconnect() {} };
globalThis.ResizeObserver = class { constructor() {} observe() {} unobserve() {} disconnect() {} };
if (typeof globalThis.URL === 'undefined') { globalThis.URL = function () {}; }
globalThis.URL.createObjectURL = function () { return 'blob:stub'; };
globalThis.URL.revokeObjectURL = function () {};
if (typeof globalThis.AbortController === 'undefined') {
  globalThis.AbortController = function () { this.signal = { aborted: false, addEventListener() {}, removeEventListener() {} }; };
  globalThis.AbortController.prototype.abort = function () { this.signal.aborted = true; };
}
if (typeof globalThis.AbortSignal === 'undefined') { globalThis.AbortSignal = { abort() {} }; }
if (typeof globalThis.DOMException === 'undefined') { globalThis.DOMException = function (m, n) { this.message = m; this.name = n || 'Error'; }; }
if (typeof globalThis.Event === 'undefined') { globalThis.Event = function (t) { this.type = t; }; }
if (typeof globalThis.CustomEvent === 'undefined') { globalThis.CustomEvent = function (t, o) { this.type = t; this.detail = o && o.detail; }; }
globalThis.setTimeout = function () { return 0; };
globalThis.clearTimeout = function () {};
globalThis.setInterval = function () { return 0; };
globalThis.clearInterval = function () {};
globalThis.requestAnimationFrame = function () { return 0; };
globalThis.cancelAnimationFrame = function () {};
globalThis.queueMicrotask = function (f) { try { f(); } catch (e) {} };
if (typeof globalThis.performance === 'undefined') { globalThis.performance = { now() { return 0; } }; }
globalThis.matchMedia = function () { return { matches: false, addEventListener() {}, removeEventListener() {} }; };
globalThis.getComputedStyle = function () { return { getPropertyValue() { return ''; } }; };
globalThis.Blob = class { constructor(parts) { this.parts = parts; } };
globalThis.TextEncoder = class { encode(s) { const a = []; for (let i = 0; i < s.length; i++) { const c = s.charCodeAt(i); if (c < 0x80) a.push(c); else if (c < 0x800) { a.push(0xc0 | (c >> 6), 0x80 | (c & 0x3f)); } else { a.push(0xe0 | (c >> 12), 0x80 | ((c >> 6) & 0x3f), 0x80 | (c & 0x3f)); } } return new Uint8Array(a); } };
globalThis.TextDecoder = class { decode(buf) { const u = new Uint8Array(buf); let s = ''; for (let i = 0; i < u.length; i++) s += String.fromCharCode(u[i]); return s; } };
globalThis.crypto = { getRandomValues(arr) { for (let i = 0; i < arr.length; i++) arr[i] = (Math.random() * 256) | 0; return arr; } };
globalThis.fetch = function () { return new Promise(function () {}); };
globalThis.__u8 = function (b64) { const s = atob(b64); const a = new Uint8Array(s.length); for (let i = 0; i < s.length; i++) a[i] = s.charCodeAt(i); return a; };
globalThis.__b64 = function (a) { let s = ''; for (let i = 0; i < a.length; i++) s += String.fromCharCode(a[i]); return btoa(s); };
globalThis.console = { log() {}, warn() {}, error() {}, info() {}, debug() {} };
"""
}
