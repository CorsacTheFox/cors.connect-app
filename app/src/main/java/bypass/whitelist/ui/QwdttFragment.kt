package bypass.whitelist.ui

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.graphics.Color
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.webkit.JavascriptInterface
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.ImageButton
import androidx.core.view.isVisible
import androidx.fragment.app.Fragment
import bypass.whitelist.R
import bypass.whitelist.tunnel.QwdttController
import bypass.whitelist.tunnel.QwdttLink
import bypass.whitelist.tunnel.VpnStatus
import bypass.whitelist.util.BLANK_URL
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/** Owns one qWDTT session; visible only while VK wants a captcha. */
class QwdttFragment : Fragment(), JoinSessionShutdown {

    private var controller: QwdttController? = null
    private lateinit var webView: WebView
    private val shutdownOnce = AtomicBoolean(false)

    private val host: JoinFragmentHost?
        get() = activity as? JoinFragmentHost

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?,
    ): View = inflater.inflate(R.layout.fragment_headless_vk, container, false)

    @SuppressLint("SetJavaScriptEnabled")
    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        webView = view.findViewById(R.id.captchaWebView)
        view.findViewById<ImageButton>(R.id.captchaBackButton).setOnClickListener { host?.onJoinCancel() }
        webView.settings.javaScriptEnabled = true
        webView.settings.domStorageEnabled = true
        webView.setBackgroundColor(Color.WHITE)
        webView.isVisible = false
        webView.addJavascriptInterface(CaptchaBridge(), "CorsCaptcha")
        webView.webViewClient = object : WebViewClient() {
            override fun onPageStarted(v: WebView, url: String?, icon: Bitmap?) = hook(v, url)
            override fun onPageFinished(v: WebView, url: String?) = hook(v, url)
        }

        val link = QwdttLink.parse(requireArguments().getString(ARG_URL, ""))
        if (link == null) {
            host?.appendLog("Tunnel: bad link")
            host?.onJoinStatus(VpnStatus.CALL_FAILED)
            return
        }
        controller = QwdttController(
            requireContext().applicationContext,
            link,
            onLog = { if (alive()) host?.appendLog(it) },
            onStatus = { if (alive()) host?.onJoinStatus(it) },
            onCaptcha = { url -> ui { if (url != null) showCaptcha(url) else hideCaptcha() } },
            onTunReady = {
                ui {
                    host?.onJoinStatusText(getString(R.string.relay_ready_starting_vpn))
                    host?.requestVpn()
                }
            },
        ).also { it.start() }
    }

    private inner class CaptchaBridge {
        @JavascriptInterface
        fun done(token: String) {
            controller?.sendCaptcha(token)
            ui { hideCaptcha() }
        }
    }

    private fun hook(v: WebView, url: String?) {
        if (url != null && QwdttController.isVkUrl(url)) v.evaluateJavascript(HOOK, null)
    }

    private fun showCaptcha(url: String) {
        host?.setJoinUiVisible(true)
        webView.isVisible = true
        webView.loadUrl(url)
    }

    private fun hideCaptcha() {
        if (!webView.isVisible) return
        webView.stopLoading()
        webView.loadUrl(BLANK_URL)
        webView.isVisible = false
        host?.setJoinUiVisible(false)
    }

    private fun alive() = !shutdownOnce.get()

    private fun ui(block: () -> Unit) {
        activity?.runOnUiThread { if (alive()) block() }
    }

    override fun onDestroyView() {
        shutdownSession()
        if (::webView.isInitialized) runCatching { webView.destroy() }
        super.onDestroyView()
    }

    override fun shutdownSession() {
        if (!shutdownOnce.compareAndSet(false, true)) return
        if (::webView.isInitialized) runCatching { webView.stopLoading() }
        val c = controller ?: return
        controller = null
        thread(name = "qwdtt-stop") { c.stop() }
    }

    companion object {
        private const val ARG_URL = "url"

        /** Reports VK's own success token once the user has passed the captcha. */
        private const val HOOK = """(function(){
 if(window.__corsHook)return; window.__corsHook=1;
 function take(t){try{var r=JSON.parse(t).response;if(r&&r.success_token)CorsCaptcha.done(r.success_token)}catch(e){}}
 var f=window.fetch; window.fetch=function(a){var u=(a&&a.url)||String(a);
  return f.apply(this,arguments).then(function(r){if(u.indexOf('captchaNotRobot.check')>=0)r.clone().text().then(take);return r})};
 var o=XMLHttpRequest.prototype.open; XMLHttpRequest.prototype.open=function(m,u){
  if(String(u).indexOf('captchaNotRobot.check')>=0)this.addEventListener('load',function(){take(this.responseText)});
  return o.apply(this,arguments)};
})();"""

        fun newInstance(url: String) = QwdttFragment().apply {
            arguments = Bundle().apply { putString(ARG_URL, url) }
        }
    }
}
