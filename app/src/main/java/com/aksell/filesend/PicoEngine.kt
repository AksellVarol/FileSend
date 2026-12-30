package com.aksell.filesend

import android.annotation.SuppressLint
import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import org.json.JSONObject
import org.json.JSONTokener

/**
 * Drives Picofile's own web page in a WebView (no guessed upload API endpoint).
 *
 * Verified page behaviour (2026-12-30):
 * - Homepage offers upload without account; first file selection shows a terms
 *   modal (checkbox «با قوانین و مقررات پیکوفایل موافقم», «تایید و ادامه»).
 * - Upload starts automatically; progress text like «0 B / 3.6 KB (0%)»;
 *   completion text «آپلود کامل شد».
 * - Result card has readonly textboxes: page link https://www.picofile.com/f/{id}/{name}
 *   and delete link https://www.picofile.com/f/{id}/delete?token={hex}.
 * - Rejected extension shows «پسوند این فایل مجاز نیست».
 * - Delete link opens a confirmation page; button «بله، حذف کن»; success text
 *   «فایل حذف شد» / «این فایل با موفقیت حذف شد و دیگر در دسترس نیست.»
 *
 * Links are extracted by value pattern, never by DOM id/class.
 * The WebView lives in UploadService (foreground), 1px/offscreen with software
 * rendering; a Kotlin-side poll backs up the in-page JS interval in case
 * Android throttles timers of a non-visible WebView.
 */
class PicoEngine(private val context: Context) {

    interface UploadCallback {
        fun onProgress(percent: Int, loadedBytes: Long, totalBytes: Long)
        fun onDone(pageLink: String, deleteLink: String)
        fun onError(message: String)
    }

    interface DeleteCallback {
        fun onDone()
        fun onError(message: String)
    }

    private val handler = Handler(Looper.getMainLooper())
    private var webView: WebView? = null
    private var pollRunnable: Runnable? = null
    private var finished = true

    // ---- upload state ----
    private var uploadCb: UploadCallback? = null
    private var pendingUri: Uri? = null
    private var fileSize: Long = -1
    private var chooserSupplied = false
    private var pageLoaded = false
    private var sawPercent = false
    private var lastPercent = -1
    private var lastProgressAt = 0L
    private var startedAt = 0L
    private var completeSince = 0L

    // ---- delete state ----
    private var deleteCb: DeleteCallback? = null
    private var deleteStartedAt = 0L

    private val collectJs = """
        (function(){
          var vs=[];
          var inputs=document.querySelectorAll('input');
          for(var i=0;i<inputs.length;i++){ if(inputs[i].value) vs.push(inputs[i].value); }
          var t=document.body?document.body.innerText:'';
          return JSON.stringify({t:t.slice(0,9000),v:vs});
        })()
    """.trimIndent()

    private val installBridgeJs = """
        (function(){
          if(window.__fsTimer) return 'already';
          window.__fsTimer=setInterval(function(){
            try{
              var vs=[];
              var inputs=document.querySelectorAll('input');
              for(var i=0;i<inputs.length;i++){ if(inputs[i].value) vs.push(inputs[i].value); }
              var t=document.body?document.body.innerText:'';
              FileSendBridge.onPage(JSON.stringify({t:t.slice(0,9000),v:vs}));
            }catch(e){}
          },700);
          return 'installed';
        })()
    """.trimIndent()

    private val clickFileInputJs = """
        (function(){
          var i=document.querySelector('input[type=file]');
          if(i){ i.click(); return 'clicked'; }
          return 'none';
        })()
    """.trimIndent()

    private val acceptTermsJs = """
        (function(){
          var boxes=document.querySelectorAll('input[type=checkbox]');
          for(var i=0;i<boxes.length;i++){ if(!boxes[i].checked) boxes[i].click(); }
          var els=document.querySelectorAll('button,a,input[type=button],input[type=submit]');
          for(var j=0;j<els.length;j++){
            var label=(els[j].innerText||els[j].value||'');
            if(label.indexOf('تایید و ادامه')>=0){ els[j].click(); return 'accepted'; }
          }
          return 'waiting';
        })()
    """.trimIndent()

    private val clickDeleteJs = """
        (function(){
          var els=document.querySelectorAll('button,a,input[type=button],input[type=submit]');
          for(var j=0;j<els.length;j++){
            var label=(els[j].innerText||els[j].value||'');
            if(label.indexOf('بله، حذف کن')>=0){ els[j].click(); return 'clicked'; }
          }
          return 'waiting';
        })()
    """.trimIndent()

    inner class Bridge {
        @JavascriptInterface
        fun onPage(json: String) {
            handler.post { handlePage(json) }
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun newWebView(): WebView {
        val wv = WebView(context)
        wv.setLayerType(WebView.LAYER_TYPE_SOFTWARE, null)
        with(wv.settings) {
            javaScriptEnabled = true
            domStorageEnabled = true
            allowFileAccess = true
            allowContentAccess = true
            mediaPlaybackRequiresUserGesture = false
            javaScriptCanOpenWindowsAutomatically = true
            cacheMode = WebSettings.LOAD_DEFAULT
        }
        CookieManager.getInstance().setAcceptCookie(true)
        wv.addJavascriptInterface(Bridge(), "FileSendBridge")
        wv.webChromeClient = object : WebChromeClient() {
            override fun onShowFileChooser(
                view: WebView?,
                callback: ValueCallback<Array<Uri>>?,
                params: FileChooserParams?
            ): Boolean {
                val uri = pendingUri
                if (uri != null && callback != null) {
                    chooserSupplied = true
                    callback.onReceiveValue(arrayOf(uri))
                } else {
                    callback?.onReceiveValue(null)
                }
                return true
            }
        }
        wv.webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView?, url: String?) {
                pageLoaded = true
                view?.evaluateJavascript(installBridgeJs, null)
            }

            override fun onReceivedError(
                view: WebView?,
                request: WebResourceRequest?,
                error: WebResourceError?
            ) {
                if (request?.isForMainFrame == true && !finished) {
                    fail("صفحه پیکوفایل باز نشد. اینترنت رو بررسی کن و دوباره تلاش کن.")
                }
            }
        }
        return wv
    }

    private fun startPolling() {
        stopPolling()
        val r = object : Runnable {
            override fun run() {
                if (finished) return
                webView?.evaluateJavascript(collectJs) { result ->
                    if (!finished && result != null && result != "null") {
                        try {
                            val decoded = JSONTokener(result).nextValue()
                            if (decoded is String) handlePage(decoded)
                        } catch (e: Exception) {
                            // ignore malformed poll result; next poll retries
                        }
                    }
                }
                checkTimeouts()
                if (!finished) handler.postDelayed(this, 900)
            }
        }
        pollRunnable = r
        handler.postDelayed(r, 900)
    }

    private fun stopPolling() {
        pollRunnable?.let { handler.removeCallbacks(it) }
        pollRunnable = null
    }

    private fun cleanup() {
        finished = true
        stopPolling()
        webView?.let { wv ->
            try {
                wv.stopLoading()
                wv.removeJavascriptInterface("FileSendBridge")
                wv.destroy()
            } catch (e: Exception) {
                // already gone
            }
        }
        webView = null
        uploadCb = null
        deleteCb = null
        pendingUri = null
    }

    fun cancel() {
        if (finished) return
        val cb = uploadCb
        cleanup()
        cb?.onError("آپلود لغو شد.")
    }

    // ---------------- upload ----------------

    fun upload(uri: Uri, size: Long, cb: UploadCallback) {
        cleanup()
        finished = false
        uploadCb = cb
        deleteCb = null
        pendingUri = uri
        fileSize = size
        chooserSupplied = false
        pageLoaded = false
        sawPercent = false
        lastPercent = -1
        completeSince = 0L
        startedAt = System.currentTimeMillis()
        lastProgressAt = startedAt
        val wv = newWebView()
        webView = wv
        wv.loadUrl("https://www.picofile.com/")
        startPolling()
    }

    // ---------------- delete ----------------

    fun delete(deleteUrl: String, cb: DeleteCallback) {
        cleanup()
        finished = false
        deleteCb = cb
        uploadCb = null
        pageLoaded = false
        deleteStartedAt = System.currentTimeMillis()
        val wv = newWebView()
        webView = wv
        wv.loadUrl(deleteUrl)
        startPolling()
    }

    private fun fail(message: String) {
        if (finished) return
        val u = uploadCb
        val d = deleteCb
        cleanup()
        u?.onError(message)
        d?.onError(message)
    }

    private fun checkTimeouts() {
        if (finished) return
        val now = System.currentTimeMillis()
        if (deleteCb != null) {
            if (now - deleteStartedAt > 60_000) {
                fail("حذف از سرور تأیید نشد. فایل هنوز حذف‌شده حساب نمی‌شه؛ دوباره تلاش کن.")
            }
            return
        }
        if (uploadCb == null) return
        if (!sawPercent && now - startedAt > 120_000) {
            fail("آپلود شروع نشد. شاید پیکوفایل این فایل رو قبول نمی‌کنه یا اینترنت قطعه.")
        } else if (sawPercent && lastPercent in 0..99 && now - lastProgressAt > 240_000) {
            fail("آپلود متوقف شد و جلو نمی‌ره. اینترنت رو بررسی کن و دوباره تلاش کن.")
        }
    }

    private fun handlePage(json: String) {
        if (finished) return
        val obj = try {
            JSONObject(json)
        } catch (e: Exception) {
            return
        }
        val text = obj.optString("t")
        val values = ArrayList<String>()
        val arr = obj.optJSONArray("v")
        if (arr != null) {
            for (i in 0 until arr.length()) values.add(arr.optString(i))
        }
        if (deleteCb != null) handleDeletePage(text) else handleUploadPage(text, values)
    }

    private fun handleDeletePage(text: String) {
        when {
            text.contains("فایل حذف شد") ||
                text.contains("با موفقیت حذف شد") ||
                text.contains("این فایل در دسترس نیست") -> {
                val cb = deleteCb
                cleanup()
                cb?.onDone()
            }
            text.contains("بله، حذف کن") -> {
                webView?.evaluateJavascript(clickDeleteJs, null)
            }
        }
    }

    private fun handleUploadPage(text: String, values: List<String>) {
        val cb = uploadCb ?: return

        // Server-side rejection, e.g. «پسوند این فایل مجاز نیست»
        val errorLine = text.lineSequence()
            .map { it.trim() }
            .firstOrNull { it.contains("مجاز نیست") }
        if (errorLine != null && !text.contains("آپلود کامل شد")) {
            fail("پیکوفایل قبول نکرد: $errorLine")
            return
        }

        // Terms modal on first selection
        if (text.contains("تایید و ادامه") || text.contains("قوانین و مقررات پیکوفایل")) {
            webView?.evaluateJavascript(acceptTermsJs, null)
        }

        // Kick off file selection once the page is up
        if (pageLoaded && !chooserSupplied && !sawPercent) {
            webView?.evaluateJavascript(clickFileInputJs, null)
        }

        // Progress: «0 B / 3.6 KB (0%)»
        val pctMatch = Regex("""\((\d{1,3})%\)""").find(text)
        if (pctMatch != null) {
            val pct = pctMatch.groupValues[1].toInt().coerceIn(0, 100)
            sawPercent = true
            if (pct != lastPercent) {
                lastPercent = pct
                lastProgressAt = System.currentTimeMillis()
            }
            val loaded = parseLoadedBytes(text) ?: if (fileSize > 0) fileSize * pct / 100 else -1L
            cb.onProgress(pct, loaded, fileSize)
        }

        // Result links by value pattern
        var pageLink = ""
        var deleteLink = ""
        for (v in values) {
            if (v.contains("/delete?token=")) deleteLink = v.trim()
            else if (v.contains("picofile.com/f/")) pageLink = v.trim()
        }
        if (pageLink.isEmpty()) {
            val m = Regex("""https://www\.picofile\.com/f/[^\s"']+""").find(text)
            if (m != null && !m.value.contains("/delete")) pageLink = m.value
        }
        if (deleteLink.isEmpty()) {
            val m = Regex("""https://www\.picofile\.com/f/[^\s"']+/delete\?token=[0-9a-fA-F]+""").find(text)
            if (m != null) deleteLink = m.value
        }

        val complete = text.contains("آپلود کامل شد")
        if (complete && completeSince == 0L) completeSince = System.currentTimeMillis()

        if (pageLink.isNotEmpty() && deleteLink.isNotEmpty()) {
            val done = uploadCb
            cleanup()
            done?.onDone(pageLink, deleteLink)
            return
        }
        if (complete && pageLink.isNotEmpty() &&
            System.currentTimeMillis() - completeSince > 15_000
        ) {
            // Upload finished but delete link never appeared: still deliver the
            // page link; caller warns that auto-delete is unavailable.
            val done = uploadCb
            cleanup()
            done?.onDone(pageLink, "")
        }
    }

    private fun parseLoadedBytes(text: String): Long? {
        val m = Regex("""([\d.]+)\s*(B|KB|MB|GB)\s*/\s*([\d.]+)\s*(B|KB|MB|GB)""").find(text)
            ?: return null
        val value = m.groupValues[1].toDoubleOrNull() ?: return null
        val mult = when (m.groupValues[2]) {
            "KB" -> 1024.0
            "MB" -> 1024.0 * 1024
            "GB" -> 1024.0 * 1024 * 1024
            else -> 1.0
        }
        return (value * mult).toLong()
    }
}
