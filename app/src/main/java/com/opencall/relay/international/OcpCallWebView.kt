package com.opencall.relay.international

import android.Manifest
import android.annotation.SuppressLint
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.http.SslError
import android.webkit.PermissionRequest
import android.webkit.SslErrorHandler
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat

/**
 * PART 1.1: hosts https://opencall.space/ directly — native app chrome
 * (built by [InternationalCallScreen]) around a full-site WebView, not a
 * scoped calling-path embed. No browser UI (no address bar, no
 * find-in-page, no download manager) is ever attached to this WebView.
 *
 * PART 1.3: [WebViewClient] below reports load failures ([onLoadFailed])
 * instead of letting the platform render its own browser-style error page
 * inside the WebView — [InternationalCallScreen] turns that into the native
 * error state.
 *
 * PART 2B: the page's own OCP identity (name/number registration form, OCP
 * address block, handle claim, back-up link, install card) is suppressed —
 * NOT via a JS↔native bridge, only a one-shot, load-time query string (see
 * [resolveLoadUrl]). [injectAppModeSafetyNet] does the actual hiding+
 * auto-advance today, entirely client-side against the LIVE opencall.space
 * (which has not been redeployed with the local PWA's app-embed branch —
 * see that function's own doc for the diagnosis). Once opencall.space IS
 * redeployed, its own app-embed CSS/JS will do this server-side and
 * injectAppModeSafetyNet becomes a true no-op (same elements, already
 * hidden, nothing left for the MutationObserver to catch) — both paths are
 * written to coexist without conflict.
 *
 * A1.4: the `@JavascriptInterface` credential bridge (OcpNativeBridge) that
 * exposed the SIP username/password to page JS has been removed; this WebView
 * has no native bridge of any kind.
 */
class OcpCallWebView(private val activity: AppCompatActivity) {

    companion object {
        private const val PREF_CAMERA_ANSWERED = "webview_camera_answered"

        const val HOME_URL = "https://opencall.space/"

        /** Pure: the URL Tab 1 loads. No query string, so no name or phone number ever leaves the device in it. */
        fun loadUrl(): String = HOME_URL

        /** True only for pages on exactly the https://opencall.space origin. */
        fun isDialTarget(url: String?): Boolean {
            if (url == null) return false
            val u = url.lowercase()
            return u == "https://opencall.space" || u.startsWith("https://opencall.space/") || u.startsWith("https://opencall.space?") || u.startsWith("https://opencall.space#")
        }

        /** True only for the https://opencall.space origin itself, as [PermissionRequest.getOrigin] reports it. */
        fun isTrustedOrigin(origin: String?): Boolean =
            origin?.lowercase()?.removeSuffix("/") == "https://opencall.space"

        enum class Navigation { ALLOW, EXTERNAL, BLOCK }

        /** Main-frame navigation: our pages stay, other web links go to the system browser, everything else is dropped. */
        fun navigationFor(url: String): Navigation = when {
            isDialTarget(url) -> Navigation.ALLOW
            url.startsWith("https://", ignoreCase = true) || url.startsWith("http://", ignoreCase = true) -> Navigation.EXTERNAL
            else -> Navigation.BLOCK
        }

        /** The marker the dial script returns when the page has no `window.ocpDial` function. */
        const val DIAL_FN_MISSING = "missing"

        /** Pure: the script [dial] runs. Returns the string [DIAL_FN_MISSING] when the page has no `ocpDial`; otherwise
         *  it calls it (fire and forget) and returns "ok". [quotedNumber] must already be a JSON string literal. */
        fun dialScript(quotedNumber: String): String =
            "(typeof window.ocpDial==='function')?(window.ocpDial($quotedNumber),'ok'):'$DIAL_FN_MISSING'"

        /** Pure: true when [evaluateJavascript]'s result for [dialScript] says the page has no `ocpDial` function. */
        fun isDialFunctionMissing(jsResult: String?): Boolean = jsResult == "\"$DIAL_FN_MISSING\""
    }

    // PART 2B: set by [resolveLoadUrl] on every (re)load — whether the URL
    // we asked for actually carried the app-mode query string, so
    // [injectAppModeSafetyNet] only ever runs when it's meaningful.
    private var appModeActive = false

    /** True only between a successful main-frame load of the opencall.space page and the next navigation start.
     *  [dial] never fires before this — a half-loaded page may not have defined `window.ocpDial` yet. */
    @Volatile private var pageReady = false

    /** Called (main thread) when the page loaded but has no `window.ocpDial`. The call is NOT placed and never falls
     *  back to the SIM. */
    var onDialFunctionMissing: (() -> Unit)? = null

    // PART 0: same Activity-alive guard as every other permission-result
    // path in this app — see PhoneTabController's own doc for why.
    private val capturePermissionLauncher = activity.registerForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        if (Manifest.permission.CAMERA in results) {
            prefs().edit().putBoolean(PREF_CAMERA_ANSWERED, true).apply()
        }
        if (!activity.isFinishing && !activity.isDestroyed) answerPending()
    }
    /** The page's request while the rationale or the system prompt is up. One at a time. */
    private var pendingRequest: PermissionRequest? = null

    private var webViewRef: WebView? = null

    @SuppressLint("SetJavaScriptEnabled")
    fun build(onLoadFailed: () -> Unit, onLoadSucceeded: () -> Unit): WebView {
        val webView = WebView(activity)
        webViewRef = webView
        webView.settings.javaScriptEnabled = true
        // PART 1.2: WebRTC's getUserMedia needs a user-gesture-free media
        // element AND DOM storage (JsSIP/the calling UI's own state).
        webView.settings.mediaPlaybackRequiresUserGesture = false
        webView.settings.domStorageEnabled = true

        // A1.4: no JS<->native bridge. The former OcpNativeBridge handed the SIP
        // username/password to whatever script ran on the page.
        webView.webChromeClient = object : WebChromeClient() {
            override fun onPermissionRequest(request: PermissionRequest) {
                activity.runOnUiThread { handleCaptureRequest(request) }
            }

            override fun onPermissionRequestCanceled(request: PermissionRequest) {
                if (pendingRequest === request) pendingRequest = null
            }
        }

        // PART 1.3: never the platform's own browser error page — report
        // failure natively instead. onReceivedError fires for the main
        // frame AND for sub-resources (images, scripts); only a main-frame
        // failure on the URL we actually asked for counts as "the page
        // can't load" — a failed sub-resource (an ad blocker'd tracker, a
        // flaky third-party script) must not blank the whole call screen.
        webView.webViewClient = object : WebViewClient() {
            private var mainFrameFailed = false

            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                if (!request.isForMainFrame) return false
                return when (navigationFor(request.url.toString())) {
                    Navigation.ALLOW -> false
                    Navigation.EXTERNAL -> {
                        try {
                            activity.startActivity(android.content.Intent(android.content.Intent.ACTION_VIEW, request.url))
                        } catch (e: android.content.ActivityNotFoundException) {
                            android.util.Log.w("OcpCallWebView", "no browser for an external link")
                        }
                        true
                    }
                    Navigation.BLOCK -> true
                }
            }

            override fun onPageStarted(view: WebView, url: String?, favicon: Bitmap?) {
                mainFrameFailed = false
                pageReady = false
            }

            override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
                super.onReceivedError(view, request, error)
                if (request.isForMainFrame) {
                    mainFrameFailed = true
                    onLoadFailed()
                }
            }

            override fun onReceivedHttpError(
                view: WebView,
                request: WebResourceRequest,
                errorResponse: android.webkit.WebResourceResponse
            ) {
                super.onReceivedHttpError(view, request, errorResponse)
                if (request.isForMainFrame) {
                    mainFrameFailed = true
                    onLoadFailed()
                }
            }

            override fun onReceivedSslError(view: WebView, handler: SslErrorHandler, error: SslError) {
                // Never silently accept a bad cert — the platform default
                // (cancel) is correct; report it as a native load failure
                // too rather than leaving the WebView on a blank page.
                handler.cancel()
                mainFrameFailed = true
                onLoadFailed()
            }

            override fun onPageFinished(view: WebView, url: String?) {
                super.onPageFinished(view, url)
                if (!mainFrameFailed) {
                    pageReady = isDialTarget(url)
                    if (appModeActive) injectAppModeSafetyNet(view)
                    onLoadSucceeded()
                }
            }
        }

        if (isOnline()) {
            webView.loadUrl(resolveLoadUrl())
        } else {
            onLoadFailed()
        }
        return webView
    }

    /** A1.5: the load URL is always the plain [HOME_URL] — no personal data in the query string. The
     *  `?app=1&name=...&number=...` app-mode URL is gone with the SIM number (it was only ever built when a
     *  number was on file, which nothing sets any more). Without a number the page's auto-advance can't run, and
     *  hiding the page's own registration form would leave a blank screen, so app mode is off: the PWA shows its
     *  ordinary browser-mode registration form. */
    private fun resolveLoadUrl(): String {
        appModeActive = false
        return loadUrl()
    }

    /** PART 2B-FIX: this is now the ONLY suppression in play — opencall.space
     *  has not been redeployed with the local PWA's app-embed branch, so
     *  none of that (register-form-card, dialer-identity-card, etc.) exists
     *  on the live DOM; confirmed by fetching https://opencall.space/
     *  directly and diffing (see the batch report — that's the diagnosis
     *  2B-F.1 asked for). This targets ONLY ids/classes ALREADY present on
     *  the live, unmodified site today — #screen-register, #screen-dialer,
     *  .app-container, .card, .app-header, #ocp-address-display,
     *  #ocp-addr-dialer, #install-hint-card — the same anchors the site's
     *  own onclick handlers already depend on, so they can't vanish without
     *  the site breaking itself. Nothing here is an id/class this app
     *  invented.
     *
     *  Runs via MutationObserver (2B-F.3), not once — installed on first
     *  run per document, re-applied on every mutation so anything the PWA's
     *  own client JS re-renders stays hidden. A fresh onPageFinished (a
     *  real navigation, e.g. answer.html/relay.html) gets a fresh JS
     *  context and reinstalls from scratch automatically.
     *
     *  Also auto-advances past #screen-register (2B-F.5): fills the site's
     *  OWN #input-name/#input-number from the SAME name/number
     *  [resolveLoadUrl] already put in the URL's query string, then clicks
     *  the site's OWN #btn-claim — the exact same localStorage-write +
     *  initSignalServer() path a real user tapping "Claim my number" would
     *  trigger. Only ever fires once per document, only while
     *  #screen-register is actually the visible screen (a returning user
     *  with `claimed` already in localStorage lands straight on
     *  #screen-dialer and this is a no-op for them).
     *
     *  Hides via style.display, never element.remove() (2B-F.4) — the
     *  PWA's own JS still expects every one of these nodes to exist
     *  (getElementById calls throughout, e.g. copyOCPAddress/backupIdentity)
     *  and must never NPE on a node this app deleted out from under it. */
    private fun injectAppModeSafetyNet(view: WebView) {
        android.util.Log.d("OcpCallWebView", "PART 2B-FIX: injectAppModeSafetyNet firing, url=${view.url}")
        val js = """
            (function(){
              if (window.__ocpAppModeInstalled) {
                var again = window.__ocpAppModeApply();
                return JSON.stringify({reinstalled:false, hidden:again, advanced:false});
              }
              window.__ocpAppModeInstalled = true;

              function hide(el){ if (el && el.style) el.style.setProperty('display','none','important'); }

              function findByText(root, tag, needle){
                var els = root.querySelectorAll(tag);
                for (var i = 0; i < els.length; i++) {
                  var t = (els[i].textContent || '').trim();
                  if (t.indexOf(needle) !== -1) return els[i];
                }
                return null;
              }

              function apply(){
                var count = 0;
                var reg = document.getElementById('screen-register');
                if (reg) {
                  var container = reg.querySelector('.app-container');
                  if (container && container.firstElementChild) { hide(container.firstElementChild); count++; } // logo/tagline block
                  var card = reg.querySelector('.card');
                  if (card) { hide(card); count++; } // name/number/signal-server/claim button
                  var addr = document.getElementById('ocp-address-display');
                  if (addr && addr.parentElement && addr.parentElement.parentElement) { hide(addr.parentElement.parentElement); count++; } // OCP address block + copy link
                  var backup = findByText(reg, 'span', 'back up identity');
                  if (backup && backup.parentElement) { hide(backup.parentElement); count++; }
                }
                var header = document.querySelector('.app-header');
                if (header) { hide(header); count++; }
                var dialerAddr = document.getElementById('ocp-addr-dialer');
                if (dialerAddr) { var idCard = dialerAddr.closest('.card'); if (idCard) { hide(idCard); count++; } }
                var installHint = document.getElementById('install-hint-card');
                if (installHint) { hide(installHint); count++; }
                return count;
              }
              window.__ocpAppModeApply = apply;

              function autoAdvance(){
                if (window.__ocpAutoAdvanced) return false;
                var reg = document.getElementById('screen-register');
                if (!reg || getComputedStyle(reg).display === 'none') return false;
                var params = new URLSearchParams(location.search);
                var name = params.get('name');
                var number = params.get('number');
                if (!name || !number) return false;
                var nameInp = document.getElementById('input-name');
                var numInp = document.getElementById('input-number');
                var claimBtn = document.getElementById('btn-claim');
                if (!nameInp || !numInp || !claimBtn) return false;
                nameInp.value = name;
                numInp.value = number;
                window.__ocpAutoAdvanced = true;
                claimBtn.click();
                return true;
              }
              window.__ocpAutoAdvance = autoAdvance;

              var firstCount = apply();
              var advanced = autoAdvance();

              var mo = new MutationObserver(function(){ apply(); autoAdvance(); });
              mo.observe(document.body, {childList:true, subtree:true, attributes:true, attributeFilter:['style','class']});

              return JSON.stringify({reinstalled:true, hidden:firstCount, advanced:advanced});
            })();
        """.trimIndent()
        view.evaluateJavascript(js) { result ->
            android.util.Log.d("OcpCallWebView", "PART 2B-FIX: injectAppModeSafetyNet result=$result")
        }
    }

    /** PART 1.1: "native back handling" — the WebView's own history first,
     *  system back only once it has none. Called from MainActivity's
     *  OnBackPressedCallback while Tab 1 is the visible tab. */
    fun handleBackPressed(): Boolean {
        val webView = webViewRef ?: return false
        if (webView.canGoBack()) {
            webView.goBack()
            return true
        }
        return false
    }

    /** A2.5: asks the opencall.space page to dial [number] with its own JsSIP (`window.ocpDial(number)`). The call is
     *  made ONLY while the WebView is showing https://opencall.space — any other origin (a redirect, an injected
     *  navigation) gets nothing. There is no native-to-page bridge object: this is one evaluateJavascript with the
     *  number embedded as a JSON string, never the other way round. Returns false when not possible right now. */
    fun dial(number: String): Boolean {
        val wv = webViewRef ?: return false
        if (!pageReady || !isDialTarget(wv.url)) return false
        if (!number.matches(Regex("^[0-9+*#() -]{1,32}$"))) return false
        wv.evaluateJavascript(dialScript(org.json.JSONObject.quote(number))) { result ->
            if (isDialFunctionMissing(result)) {
                android.util.Log.w("OcpCallWebView", "A3: window.ocpDial is missing on the page — call not placed")
                onDialFunctionMissing?.invoke()
            }
        }
        return true
    }

    fun reload() {
        if (isOnline()) webViewRef?.loadUrl(resolveLoadUrl())
    }

    private fun handleCaptureRequest(request: PermissionRequest) {
        val origin = request.origin?.toString()
        val wanted = wantedBy(request)
        val ask = WebCapturePolicy.ask(
            origin, wanted, holds(Manifest.permission.RECORD_AUDIO), holds(Manifest.permission.CAMERA),
            prefs().getBoolean(PREF_CAMERA_ANSWERED, false)
        )
        if (ask.none) { answer(request); return }
        if (pendingRequest != null) { request.deny(); return }
        pendingRequest = request
        val permissions = listOfNotNull(
            Manifest.permission.RECORD_AUDIO.takeIf { ask.audio },
            Manifest.permission.CAMERA.takeIf { ask.video }
        )
        // PART 4.3: a rationale first; the system dialog only appears after "Continue".
        val (title, message) = when {
            ask.audio && ask.video -> "Camera and microphone" to "OpenCall needs the camera and microphone for this video call."
            ask.video -> "Camera access" to "OpenCall needs the camera so the other person can see you on this video call."
            else -> "Microphone access" to "OpenCall needs the microphone to place this call."
        }
        androidx.appcompat.app.AlertDialog.Builder(activity)
            .setTitle(title)
            .setMessage(message)
            .setPositiveButton("Continue") { _, _ -> capturePermissionLauncher.launch(permissions.toTypedArray()) }
            // Declining still grants whatever the app already holds (audio stays usable without the camera).
            .setNegativeButton("Not now") { _, _ -> answerPending() }
            .setOnCancelListener { answerPending() }
            .show()
    }

    private fun answerPending() {
        val request = pendingRequest ?: return
        pendingRequest = null
        answer(request)
    }

    private fun answer(request: PermissionRequest) {
        val granted = WebCapturePolicy.grant(
            request.origin?.toString(), wantedBy(request),
            holds(Manifest.permission.RECORD_AUDIO), holds(Manifest.permission.CAMERA)
        )
        if (granted.none) { request.deny(); return }
        request.grant(listOfNotNull(
            PermissionRequest.RESOURCE_AUDIO_CAPTURE.takeIf { granted.audio },
            PermissionRequest.RESOURCE_VIDEO_CAPTURE.takeIf { granted.video }
        ).toTypedArray())
    }

    private fun wantedBy(request: PermissionRequest) = WebCapturePolicy.Capture(
        audio = PermissionRequest.RESOURCE_AUDIO_CAPTURE in request.resources,
        video = PermissionRequest.RESOURCE_VIDEO_CAPTURE in request.resources
    )

    private fun holds(permission: String): Boolean =
        ContextCompat.checkSelfPermission(activity, permission) == PackageManager.PERMISSION_GRANTED

    private fun prefs() = activity.getSharedPreferences("opencall", android.content.Context.MODE_PRIVATE)

    /** PART 5.3 (prior pass)/1.3: checked before ever loading the page — a
     *  blank/hung WebView is not an acceptable "no internet" state. */
    fun isOnline(): Boolean {
        val cm = ContextCompat.getSystemService(activity, ConnectivityManager::class.java) ?: return false
        val network: Network = cm.activeNetwork ?: return false
        val caps: NetworkCapabilities = cm.getNetworkCapabilities(network) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }
}
