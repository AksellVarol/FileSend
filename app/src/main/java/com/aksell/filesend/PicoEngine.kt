package com.aksell.filesend

import android.annotation.SuppressLint
import android.content.Context
import android.content.MutableContextWrapper
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import org.json.JSONObject
import org.json.JSONTokener

/**
 * Drives Picofile's own web page in a WebView (no guessed upload API endpoint).
 *
 * v0.1.1 fix after on-phone failure (stuck at 0% for 2+ minutes, with and
 * without VPN, on a connection fast enough that 1% should appear in ~17s):
 * the v0.1.0 WebView was never attached to a window, so Android/Chromium
 * could throttle its timers and the programmatic file-input click never
 * reliably opened the chooser. v0.1.1 showed the page visibly and upload
 * worked on-phone (2%, 0.3 MB/s); v0.1.2 hides it again at the user's
 * request but keeps it ATTACHED to the activity window at full size,
 * alpha 0, behind the opaque UI (never GONE/INVISIBLE/detached). The
 * start sequence is a
 * proper state machine with retries, every step reports a Persian status
 * line, and stuck-at-0% fails visibly within ~50s instead of silently.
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
 */
class PicoEngine(private val context: Context) {

    interface UploadCallback {
        fun onStatus(message: String)
        fun onProgress(percent: Int, loadedBytes: Long, totalBytes: Long)
        fun onDone(pageLink: String, deleteLink: String)
        fun onError(message: String)
    }

    interface DeleteCallback {
        fun onDone()
        fun onError(message: String)
    }

    private val handler = Handler(Looper.getMainLooper())
    private val contextWrapper = MutableContextWrapper(context)
    private var webView: WebView? = null
    private var pollRunnable: Runnable? = null
    private var finished = true

    // ---- upload state ----
    private var uploadCb: UploadCallback? = null
    private var pendingUri: Uri? = null
    private var fileSize: Long = -1
    private var pageLoaded = false
    private var clickAttempts = 0
    private var chooserSupplied = false
    private var suppliedAt = 0L
    private var retriedSelection = false
    private var termsClicked = false
    private var termsClickedAt = 0L
    private var termsAttempts = 0
    private var sawPercent = false
    private var lastPercent = -1
    private var lastProgressAt = 0L
    private var startedAt = 0L
    private var completeSince = 0L
    private var uploadingStatusSent = false

    // ---- delete state ----
    private var deleteCb: DeleteCallback? = null
    private var deleteStartedAt = 0L
    private var deleteClicked = false

    private val collectJs = """
        (function(){
          var vs=[];
          var inputs=document.querySelectorAll('input');
          for(var i=0;i<inputs.length;i++){ if(inputs[i].value) vs.push(inputs[i].value); }
          var fi=document.querySelector('input[type=file]');
          var fc=(fi&&fi.files)?fi.files.length:-1;
          var t=document.body?document.body.innerText:'';
          return JSON.stringify({t:t.slice(0,9000),v:vs,f:fc});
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
              var fi=document.querySelector('input[type=file]');
              var fc=(fi&&fi.files)?fi.files.length:-1;
              var t=document.body?document.body.innerText:'';
              FileSendBridge.onPage(JSON.stringify({t:t.slice(0,9000),v:vs,f:fc}));
            }catch(e){}
          },700);
          return 'installed';
        })()
    """.trimIndent()

    // Auto-start sequence (v0.1.2): Akxell reported v0.1.1 upload only
    // started after HE tapped the visible page, so a bare JS
    // input[type=file].click() is not enough (no user activation).
    // Attempts: 1 JS input click, 2 JS click dropzone/label/«آپلود فایل»
    // button, 3 real MotionEvent touch on that element, 4 real touch on
    // the file input's label/parent, 5 JS input click again.
    private fun clickSelectJs(attempt: Int): String = """
        (function(){
          var i=document.querySelector('input[type=file]');
          if($attempt===2){
            var best=null,bestLen=1e9;
            var els=document.querySelectorAll('button,a,label,div,span,p');
            for(var j=0;j<els.length;j++){
              var label=(els[j].innerText||'').trim();
              if(label.indexOf('آپلود فایل')>=0 ||
                 label.indexOf('فایل‌ها را اینجا رها کنید')>=0 ||
                 label.indexOf('از کامپیوتر انتخاب کنید')>=0 ||
                 label.indexOf('انتخاب فایل')>=0){
                if(label.length<bestLen){bestLen=label.length;best=els[j];}
              }
            }
            if(best){ best.click(); return 'element'; }
          }
          if(i){ i.click(); return 'input'; }
          return 'none';
        })()
    """.trimIndent()

    // Center rect (CSS px) + viewport width of the element to really touch.
    // mode 'select': dropzone/«آپلود فایل» button; 'input': file input
    // label/parent; 'terms': «تایید و ادامه» button; 'check': checkbox.
    private fun rectJs(mode: String): String = """
        (function(){
          var el=null;
          if('$mode'==='input'){
            var i=document.querySelector('input[type=file]');
            if(i){ el=(i.labels&&i.labels[0])||i.parentElement||i; }
          } else if('$mode'==='check'){
            var bestLen2=1e9;
            var els2=document.querySelectorAll('label,span,div,p');
            for(var j2=0;j2<els2.length;j2++){
              var t2=(els2[j2].innerText||'').trim();
              if(t2.indexOf('با قوانین و مقررات پیکوفایل موافقم')>=0 && t2.length<bestLen2){
                bestLen2=t2.length; el=els2[j2];
              }
            }
            if(!el){
              el=document.querySelector('input[type=checkbox]');
              if(el&&(el.labels&&el.labels[0])) el=el.labels[0];
            }
          } else {
            var want=('$mode'==='terms')?['تایید و ادامه']:
              ['آپلود فایل','فایل‌ها را اینجا رها کنید','از کامپیوتر انتخاب کنید','انتخاب فایل'];
            var bestLen=1e9;
            var els=document.querySelectorAll('button,a,label,div,span,p');
            for(var j=0;j<els.length;j++){
              var label=(els[j].innerText||els[j].value||'').trim();
              for(var k=0;k<want.length;k++){
                if(label.indexOf(want[k])>=0 && label.length<bestLen){
                  bestLen=label.length; el=els[j];
                }
              }
            }
          }
          if(!el) return 'none';
          el.scrollIntoView({block:'center'});
          var r=el.getBoundingClientRect();
          if(r.width<2||r.height<2) return 'none';
          return (r.left+r.width/2)+','+(r.top+r.height/2)+','+window.innerWidth;
        })()
    """.trimIndent()

    /** Real touch (user activation) at CSS-px coords inside the WebView. */
    private fun dispatchTouch(cssX: Float, cssY: Float, innerWidth: Float) {
        val wv = webView ?: return
        if (innerWidth <= 0 || wv.width == 0) return
        val scale = wv.width / innerWidth
        val x = cssX * scale
        val y = cssY * scale
        val now = SystemClock.uptimeMillis()
        val down = MotionEvent.obtain(now, now, MotionEvent.ACTION_DOWN, x, y, 0)
        val up = MotionEvent.obtain(now, now + 80, MotionEvent.ACTION_UP, x, y, 0)
        wv.dispatchTouchEvent(down)
        wv.dispatchTouchEvent(up)
        down.recycle(); up.recycle()
    }

    private fun touchElement(mode: String) {
        webView?.evaluateJavascript(rectJs(mode)) { result ->
            if (finished || result == null) return@evaluateJavascript
            val clean = result.trim('"')
            val parts = clean.split(",")
            if (parts.size == 3) {
                val x = parts[0].toFloatOrNull() ?: return@evaluateJavascript
                val y = parts[1].toFloatOrNull() ?: return@evaluateJavascript
                val iw = parts[2].toFloatOrNull() ?: return@evaluateJavascript
                // Let scrollIntoView settle before touching.
                handler.postDelayed({ if (!finished) dispatchTouch(x, y, iw) }, 250)
            }
        }
    }

    private val dispatchChangeJs = """
        (function(){
          var i=document.querySelector('input[type=file]');
          if(!i) return 'none';
          try{ i.dispatchEvent(new Event('input',{bubbles:true})); }catch(e){}
          try{ i.dispatchEvent(new Event('change',{bubbles:true})); }catch(e){}
          return 'files:'+((i.files)?i.files.length:-1);
        })()
    """.trimIndent()

    // Terms auto-accept (the exact broken link: Akxell had to tick the
    // checkbox and tap «تایید و ادامه» himself in v0.1.1). Click the
    // label/text element, verify checked (never toggle a checked box
    // off), dispatch input/change, wait for the button to enable, click.
    private val acceptTermsJs = """
        (function(){
          var els=document.querySelectorAll('button,a,input[type=button],input[type=submit]');
          var btn=null;
          for(var j=0;j<els.length;j++){
            var label=(els[j].innerText||els[j].value||'');
            if(label.indexOf('تایید و ادامه')>=0){ btn=els[j]; break; }
          }
          if(!btn) return 'waiting';
          var box=document.querySelector('input[type=checkbox]');
          if(box && !box.checked){
            var best=null,bestLen=1e9;
            var cand=document.querySelectorAll('label,span,div,p');
            for(var k=0;k<cand.length;k++){
              var t=(cand[k].innerText||'').trim();
              if(t.indexOf('با قوانین و مقررات پیکوفایل موافقم')>=0 && t.length<bestLen){
                bestLen=t.length; best=cand[k];
              }
            }
            if(best) best.click();
            if(!box.checked) box.click();
            try{ box.dispatchEvent(new Event('input',{bubbles:true})); }catch(e){}
            try{ box.dispatchEvent(new Event('change',{bubbles:true})); }catch(e){}
          }
          var tries=0;
          var iv=setInterval(function(){
            tries++;
            var b=document.querySelector('input[type=checkbox]');
            if((!b||b.checked) && !btn.disabled){
              clearInterval(iv);
              try{ btn.click(); }catch(e){}
            } else if(tries>20){ clearInterval(iv); }
          },200);
          return 'accepted';
        })()
    """.trimIndent()

    private val checkboxCheckedJs =
        "(function(){var c=document.querySelector('input[type=checkbox]');" +
            "return c?String(c.checked):'none';})()"

    /** Touch fallback: tick only if unchecked, then touch confirm. */
    private fun touchTermsSequence() {
        webView?.evaluateJavascript(checkboxCheckedJs) { result ->
            if (finished) return@evaluateJavascript
            if (result?.trim('"') != "true") touchElement("check")
            handler.postDelayed({ if (!finished) touchElement("terms") }, 900)
        }
    }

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

    fun currentWebView(): WebView? = webView

    /** Attach (hidden, alpha 0, behind UI) so the page actually runs. */
    fun attachTo(container: FrameLayout, activityContext: Context) {
        val wv = webView ?: return
        contextWrapper.baseContext = activityContext
        if (wv.parent === container) return
        (wv.parent as? ViewGroup)?.removeView(wv)
        container.addView(
            wv,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        )
        wv.alpha = 0f
        wv.isClickable = false
        wv.isFocusable = false
        wv.onResume()
        wv.resumeTimers()
    }

    fun detach() {
        val wv = webView ?: return
        (wv.parent as? ViewGroup)?.removeView(wv)
        contextWrapper.baseContext = context
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun newWebView(): WebView {
        val wv = WebView(contextWrapper)
        with(wv.settings) {
            javaScriptEnabled = true
            domStorageEnabled = true
            allowFileAccess = true
            allowContentAccess = true
            mediaPlaybackRequiresUserGesture = false
            javaScriptCanOpenWindowsAutomatically = true
            cacheMode = WebSettings.LOAD_DEFAULT
            useWideViewPort = true
            loadWithOverviewMode = true
            @Suppress("DEPRECATION")
            mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
        }
        val cm = CookieManager.getInstance()
        cm.setAcceptCookie(true)
        cm.setAcceptThirdPartyCookies(wv, true)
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
                    suppliedAt = System.currentTimeMillis()
                    status("فایل به صفحه داده شد؛ منتظر شروع آپلودم…")
                    callback.onReceiveValue(arrayOf(uri))
                    // Some frameworks miss the native change event when the
                    // value is supplied programmatically; nudge it.
                    handler.postDelayed({
                        if (!finished) webView?.evaluateJavascript(dispatchChangeJs, null)
                    }, 600)
                } else {
                    callback?.onReceiveValue(null)
                }
                return true
            }
        }
        wv.webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView?, url: String?) {
                val firstLoad = !pageLoaded
                pageLoaded = true
                view?.evaluateJavascript(installBridgeJs, null)
                if (firstLoad && uploadCb != null && !finished) {
                    status("صفحه پیکوفایل باز شد؛ فایل رو بهش می‌دم…")
                    // Short hydration delay: clicking before the page's own
                    // handlers attach can set the file on a replaced input.
                    handler.postDelayed({ tryClickSelect() }, 1500)
                }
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

    private fun status(message: String) {
        uploadCb?.onStatus(message)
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
        handler.removeCallbacksAndMessages(null)
        detach()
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
        pageLoaded = false
        clickAttempts = 0
        chooserSupplied = false
        suppliedAt = 0L
        retriedSelection = false
        termsClicked = false
        termsAttempts = 0
        sawPercent = false
        lastPercent = -1
        completeSince = 0L
        uploadingStatusSent = false
        startedAt = System.currentTimeMillis()
        lastProgressAt = startedAt
        status("در حال باز کردن پیکوفایل…")
        val wv = newWebView()
        webView = wv
        wv.loadUrl("https://www.picofile.com/")
        startPolling()
    }

    private fun tryClickSelect() {
        if (finished || uploadCb == null || chooserSupplied || sawPercent) return
        clickAttempts++
        status("فایل رو به صفحه می‌دم… (تلاش ${clickAttempts})")
        when (clickAttempts) {
            3 -> touchElement("select")
            4 -> touchElement("input")
            else -> webView?.evaluateJavascript(clickSelectJs(clickAttempts), null)
        }
        handler.postDelayed({
            if (finished || chooserSupplied || sawPercent) return@postDelayed
            if (clickAttempts < 5) {
                tryClickSelect()
            } else {
                fail(
                    "انتخاب‌گر فایل پیکوفایل باز نشد و آپلود شروع نشد. " +
                        "دوباره تلاش کن."
                )
            }
        }, 6000)
    }

    private fun retrySelectionOnce() {
        retriedSelection = true
        chooserSupplied = false
        suppliedAt = 0L
        sawPercent = false
        lastPercent = -1
        clickAttempts = 0
        termsClicked = false
        termsAttempts = 0
        status("آپلود شروع نشد؛ یک بار دیگه فایل رو به صفحه می‌دم…")
        tryClickSelect()
    }

    // ---------------- delete ----------------

    fun delete(deleteUrl: String, cb: DeleteCallback) {
        cleanup()
        finished = false
        deleteCb = cb
        uploadCb = null
        pageLoaded = false
        deleteClicked = false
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
        // Stuck at 0% (or no percent at all) after the file was handed to
        // the page: retry selection once at ~50s, then fail visibly.
        // v0.1.0 waited 120-240s and the user saw only a silent ۰٪.
        if (chooserSupplied && lastPercent <= 0 && suppliedAt > 0 &&
            now - suppliedAt > 50_000
        ) {
            if (!retriedSelection) {
                retrySelectionOnce()
            } else {
                fail(
                    "آپلود روی صفر درصد موند و جلو نرفت. " +
                        "دوباره تلاش کن."
                )
            }
            return
        }
        if (sawPercent && lastPercent in 1..99 && now - lastProgressAt > 240_000) {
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
        val text = normalizeDigits(obj.optString("t"))
        val values = ArrayList<String>()
        val arr = obj.optJSONArray("v")
        if (arr != null) {
            for (i in 0 until arr.length()) values.add(arr.optString(i))
        }
        if (deleteCb != null) handleDeletePage(text) else handleUploadPage(text, values)
    }

    /** Persian/Arabic digits and ٪ -> ASCII, so progress parsing works either way. */
    private fun normalizeDigits(s: String): String {
        val sb = StringBuilder(s.length)
        for (c in s) {
            sb.append(
                when (c) {
                    in '۰'..'۹' -> '0' + (c - '۰')
                    in '٠'..'٩' -> '0' + (c - '٠')
                    '٪' -> '%'
                    '٫' -> '.'
                    else -> c
                }
            )
        }
        return sb.toString()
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
            text.contains("بله، حذف کن") && !deleteClicked -> {
                deleteClicked = true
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

        // Terms modal: only when it is actually present, once per appearance.
        if (text.contains("تایید و ادامه")) {
            val nowMs = System.currentTimeMillis()
            if (!termsClicked || (termsAttempts < 3 && nowMs - termsClickedAt > 4000)) {
                termsClicked = true
                termsClickedAt = nowMs
                termsAttempts++
                status("در انتظار تأیید قوانین پیکوفایل…")
                if (termsAttempts >= 2) {
                    // JS click did not take: real touch tick + confirm.
                    touchTermsSequence()
                } else {
                    webView?.evaluateJavascript(acceptTermsJs, null)
                }
            }
        } else if (termsClicked && chooserSupplied) {
            // Modal gone after acceptance; allow a fresh accept if it
            // reappears on the selection retry.
            termsClicked = false
            }

        // Progress: «0 B / 3.6 KB (0%)» (digits already normalized)
        val pctMatch = Regex("""\((\d{1,3})%\)""").find(text)
        if (pctMatch != null) {
            val pct = pctMatch.groupValues[1].toInt().coerceIn(0, 100)
            sawPercent = true
            if (pct != lastPercent) {
                lastPercent = pct
                lastProgressAt = System.currentTimeMillis()
            }
            if (pct > 0 && !uploadingStatusSent) {
                uploadingStatusSent = true
                status("در حال آپلود…")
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
        val m = Regex(
            """([\d.]+)\s*(B|KB|MB|GB|بایت|کیلوبایت|مگابایت|گیگابایت)\s*/\s*([\d.]+)\s*(B|KB|MB|GB|بایت|کیلوبایت|مگابایت|گیگابایت)"""
        ).find(text) ?: return null
        val value = m.groupValues[1].toDoubleOrNull() ?: return null
        val mult = when (m.groupValues[2]) {
            "KB", "کیلوبایت" -> 1024.0
            "MB", "مگابایت" -> 1024.0 * 1024
            "GB", "گیگابایت" -> 1024.0 * 1024 * 1024
            else -> 1.0
        }
        return (value * mult).toLong()
    }
}
