package com.sharks.beerleague.ui

import android.annotation.SuppressLint
import android.content.pm.ApplicationInfo
import android.graphics.Bitmap
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.OnBackPressedCallback
import androidx.fragment.app.Fragment
import com.sharks.beerleague.AppData
import com.sharks.beerleague.model.IceviteGame
import com.sharks.beerleague.model.IceviteRsvpState
import com.sharks.beerleague.databinding.FragmentIceviteBinding
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener

/** Implemented by the host activity so the schedule list can drive RSVPs through this WebView. */
interface IceviteCoordinator {
    fun submitRsvp(
        iceviteGameId: String,
        state: IceviteRsvpState,
        note: String,
        onResult: (IceviteRsvpState?) -> Unit
    )
}

/** Implemented by the host activity to be told when a fresh icevite sync has landed. */
interface IceviteSyncListener {
    fun onIceviteSynced()
}

class IceviteFragment : Fragment() {

    companion object {
        private const val START_URL    = "https://www.icevite.com/ice/"
        private const val SCHEDULE_URL = "https://icevite.com/ice/schedule/"
        private const val SCHEDULE_MARKER = "/ice/schedule"
    }

    private var _binding: FragmentIceviteBinding? = null
    private val binding get() = _binding!!

    // RSVP result callbacks awaiting their htmx swap, keyed by icevite gameId.
    private val pendingRsvp = HashMap<String, (IceviteRsvpState?) -> Unit>()
    // Actions deferred until the WebView is back on the schedule page.
    private val pendingActions = ArrayList<() -> Unit>()

    override fun onCreateView(
        inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?
    ): View {
        _binding = FragmentIceviteBinding.inflate(inflater, container, false)
        return binding.root
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        // Allow inspecting the icevite pages via chrome://inspect on debug builds only.
        if (0 != (requireContext().applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE)) {
            WebView.setWebContentsDebuggingEnabled(true)
        }

        CookieManager.getInstance().setAcceptCookie(true)
        CookieManager.getInstance().setAcceptThirdPartyCookies(binding.webView, true)

        // Opt the WebView into the Android Autofill Framework so Google Password Manager
        // offers to fill — and save — the icevite email/password fields.
        binding.webView.importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_YES

        val settings = binding.webView.settings
        settings.javaScriptEnabled = true
        settings.domStorageEnabled = true
        settings.useWideViewPort = true
        settings.loadWithOverviewMode = true

        binding.webView.addJavascriptInterface(RsvpBridge(), "AndroidRsvp")

        binding.webView.webViewClient = object : WebViewClient() {
            override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                binding.progressBar.visibility = View.VISIBLE
            }
            override fun onPageFinished(view: WebView?, url: String?) {
                binding.progressBar.visibility = View.GONE
                if (url != null && url.contains(SCHEDULE_MARKER)) {
                    runDiscovery()
                }
            }
        }

        if (binding.webView.url == null) {
            binding.webView.loadUrl(START_URL)
        }

        requireActivity().onBackPressedDispatcher.addCallback(
            viewLifecycleOwner,
            object : OnBackPressedCallback(true) {
                override fun handleOnBackPressed() {
                    if (!isHidden && binding.webView.canGoBack()) {
                        binding.webView.goBack()
                    } else {
                        isEnabled = false
                        requireActivity().onBackPressedDispatcher.onBackPressed()
                        isEnabled = true
                    }
                }
            }
        )
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }

    fun navigateTo(url: String) {
        _binding?.webView?.loadUrl(url)
    }

    /** Sets the user's RSVP for [iceviteGameId]; [onResult] gets the confirmed new state (or null on failure). */
    fun submitRsvp(
        iceviteGameId: String,
        state: IceviteRsvpState,
        note: String,
        onResult: (IceviteRsvpState?) -> Unit
    ) {
        val wv = _binding?.webView ?: return onResult(null)
        pendingRsvp[iceviteGameId] = onResult
        val action = { evaluateRespond(iceviteGameId, state.code, note) }
        if (wv.url?.contains(SCHEDULE_MARKER) == true) {
            action()
        } else {
            pendingActions.add(action)
            wv.loadUrl(SCHEDULE_URL)
        }
    }

    // ── Discovery ─────────────────────────────────────────────────────────────

    private fun runDiscovery() {
        val wv = _binding?.webView ?: return
        wv.evaluateJavascript(DISCOVERY_JS) { raw ->
            parseDiscovery(raw)
            (activity as? IceviteSyncListener)?.onIceviteSynced()
            if (pendingActions.isNotEmpty()) {
                val acts = ArrayList(pendingActions)
                pendingActions.clear()
                acts.forEach { it() }
            }
        }
    }

    private fun parseDiscovery(raw: String?) {
        try {
            if (raw == null || raw == "null") { AppData.iceviteGames = emptyList(); return }
            val inner = JSONTokener(raw).nextValue()
            val arrText = if (inner is String) inner else raw
            val arr = JSONArray(arrText)
            val list = ArrayList<IceviteGame>(arr.length())
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                list.add(
                    IceviteGame(
                        gameId   = o.optString("gameId"),
                        timeText = o.optString("timeText"),
                        rink     = o.optString("rink"),
                        team     = o.optString("team"),
                        opponent = o.optString("opponent"),
                        division = o.optString("division"),
                        state    = IceviteRsvpState.fromCode(o.optString("state"))
                    )
                )
            }
            AppData.iceviteGames = list
        } catch (_: Exception) {
            // Leave previous data in place on a parse hiccup.
        }
    }

    // ── RSVP submission ─────────────────────────────────────────────────────────

    private fun evaluateRespond(gameId: String, code: String, note: String) {
        val js = RESPOND_JS
            .replace("__GID__", JSONObject.quote(gameId))
            .replace("__CODE__", JSONObject.quote(code))
            .replace("__NOTE__", JSONObject.quote(note))
        _binding?.webView?.evaluateJavascript(js, null)
    }

    private inner class RsvpBridge {
        @JavascriptInterface
        fun onRsvpResult(gameId: String, newState: String, ok: Boolean) {
            _binding?.webView?.post {
                val cb = pendingRsvp.remove(gameId)
                val state = if (ok) IceviteRsvpState.fromCode(newState) else null
                if (ok && state != null) {
                    AppData.iceviteGames = AppData.iceviteGames.map {
                        if (it.gameId == gameId) it.copy(state = state) else it
                    }
                }
                cb?.invoke(state)
            }
        }
    }
}

// ── Injected JavaScript ─────────────────────────────────────────────────────────

/** Reads every game card on the icevite schedule page into a JSON array. */
private const val DISCOVERY_JS = """
(function(){
  var out=[];
  document.querySelectorAll('[id^="response_"]').forEach(function(r){
    function txt(sel){var e=r.querySelector(sel);return e?e.textContent.trim():'';}
    var title=txt('.card-title');
    var team=title.split('(')[0].trim();
    var p=r.querySelector('.card-text');
    var opponent='';
    if(p){var cl=p.cloneNode(true);var b=cl.querySelector('.badge');if(b)b.remove();opponent=cl.textContent.replace('@','').trim();}
    out.push({
      gameId:r.id.replace('response_',''),
      timeText:txt('.game-time'),
      rink:txt('.game-rink'),
      team:team,
      opponent:opponent,
      division:txt('.card-text .badge'),
      state:r.getAttribute('data-response-value')||''
    });
  });
  return JSON.stringify(out);
})();
"""

/**
 * Submits a response for one game by setting the note + a hidden response input on the inline
 * htmx form and triggering submit (bypassing the Maybe modal — the note is supplied by the app).
 * Reports the swapped-in data-response-value back to Android once htmx settles.
 */
private const val RESPOND_JS = """
(function(gid,code,note){
  var c=document.getElementById('response_'+gid);
  if(!c){AndroidRsvp.onRsvpResult(gid,'',false);return;}
  var form=c.querySelector('form');
  if(!form){AndroidRsvp.onRsvpResult(gid,'',false);return;}
  var n=form.querySelector('input[name=note]');if(n)n.value=note;
  var resp=document.createElement('input');resp.type='hidden';resp.name='response';resp.value=code;form.appendChild(resp);
  var done=false;
  function handler(){
    if(done)return;
    var nc=document.getElementById('response_'+gid);
    if(nc){done=true;document.body.removeEventListener('htmx:afterSettle',handler);
      AndroidRsvp.onRsvpResult(gid,nc.getAttribute('data-response-value')||'',true);}
  }
  document.body.addEventListener('htmx:afterSettle',handler);
  try{
    if(form.requestSubmit){form.requestSubmit();}
    else{form.dispatchEvent(new Event('submit',{cancelable:true,bubbles:true}));}
  }catch(e){AndroidRsvp.onRsvpResult(gid,'',false);return;}
  setTimeout(function(){
    if(!done){var nc=document.getElementById('response_'+gid);
      AndroidRsvp.onRsvpResult(gid,nc?(nc.getAttribute('data-response-value')||''):'',!!nc);}
  },7000);
})(__GID__,__CODE__,__NOTE__);
"""
