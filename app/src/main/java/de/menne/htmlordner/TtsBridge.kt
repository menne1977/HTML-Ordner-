package de.menne.htmlordner

import android.content.Context
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice
import android.webkit.JavascriptInterface
import android.webkit.WebView
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

/*
 * Vorlesen fuer WebView-Apps (WebView kennt speechSynthesis nicht selbst).
 * SCRIPT bildet speechSynthesis auf die Android-Sprachausgabe ab.
 */
class TtsBridge(context: Context, private val web: WebView) {
    private val prefs = context.getSharedPreferences("tts", Context.MODE_PRIVATE)
    private var ready = false
    private lateinit var engine: TextToSpeech

    init {
        engine = TextToSpeech(context.applicationContext) { status ->
            ready = status == TextToSpeech.SUCCESS
            if (ready) {
                engine.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                    override fun onStart(id: String) = emit(id, "start")
                    override fun onDone(id: String) = emit(id, "end")
                    @Deprecated("Deprecated in Java")
                    override fun onError(id: String) = emit(id, "error")
                    override fun onStop(id: String, interrupted: Boolean) = emit(id, "end")
                })
                js("window.__ttsVoices && window.__ttsVoices()")
            }
        }
    }

    private fun js(code: String) { web.post { web.evaluateJavascript(code, null) } }

    private fun emit(id: String, type: String) =
        js("window.__ttsEvent && window.__ttsEvent(${JSONObject.quote(id)},'$type')")

    private fun allVoices(): List<Voice> =
        try { engine.voices?.toList() ?: emptyList() } catch (e: Exception) { emptyList() }

    @JavascriptInterface
    fun voices(): String {
        val list = JSONArray()
        if (ready) allVoices()
            .sortedWith(compareBy({ it.locale.language != "de" }, { it.locale.toLanguageTag() }, { it.name }))
            .forEach {
                list.put(JSONObject()
                    .put("name", it.name)
                    .put("voiceURI", it.name)
                    .put("lang", it.locale.toLanguageTag())
                    .put("localService", !it.isNetworkConnectionRequired)
                    .put("default", false))
            }
        return list.toString()
    }

    @JavascriptInterface
    fun speak(id: String, text: String, lang: String, voice: String, rate: Float, pitch: Float, volume: Float) {
        if (!ready) { emit(id, "error"); return }
        engine.language = Locale.forLanguageTag(lang.ifBlank { "de-DE" })
        // Ohne Vorgabe der Seite gilt die in der App gewaehlte Stimme (bei gleicher Sprache)
        val language = Locale.forLanguageTag(lang.ifBlank { "de-DE" }).language
        val chosen = allVoices().firstOrNull { it.name == voice }
            ?: allVoices().firstOrNull { it.name == savedVoice && it.locale.language == language }
        chosen?.let { engine.voice = it }
        engine.setSpeechRate(rate)
        engine.setPitch(pitch)
        val params = android.os.Bundle()
        params.putFloat(TextToSpeech.Engine.KEY_PARAM_VOLUME, volume)
        val max = TextToSpeech.getMaxSpeechInputLength()
        val parts = split(text, max - 1)
        parts.forEachIndexed { i, part ->
            val partId = if (i == parts.lastIndex) id else "part-$i-of-$id"
            if (engine.speak(part, TextToSpeech.QUEUE_ADD, params, partId) != TextToSpeech.SUCCESS) emit(id, "error")
        }
        if (parts.isEmpty()) emit(id, "end")
    }

    private fun split(text: String, max: Int): List<String> {
        val out = mutableListOf<String>()
        var rest = text
        while (rest.length > max) {
            val cut = rest.lastIndexOf(' ', max).takeIf { it > 0 } ?: max
            out.add(rest.substring(0, cut))
            rest = rest.substring(cut)
        }
        if (rest.isNotBlank()) out.add(rest)
        return out
    }

    var savedVoice: String
        get() = prefs.getString("voice", "") ?: ""
        set(v) { prefs.edit().putString("voice", v).apply() }

    var savedRate: Float
        get() = prefs.getFloat("rate", 1f)
        set(v) { prefs.edit().putFloat("rate", v).apply() }

    /** Installierte Stimmen, Deutsch zuerst. */
    fun voiceList(): List<Voice> = if (!ready) emptyList() else allVoices()
        .sortedWith(compareBy({ it.locale.language != "de" }, { it.locale.displayName }, { it.name }))

    /** Liest Text der Seite mit der gewaehlten Stimme vor. */
    fun readAloud(text: String, pageLang: String) {
        stop()
        val voice = allVoices().firstOrNull { it.name == savedVoice }
        val lang = voice?.locale?.toLanguageTag() ?: pageLang.ifBlank { "de-DE" }
        speak("page", text, lang, voice?.name ?: "", savedRate, 1f, 1f)
    }

    @JavascriptInterface
    fun stop() { if (ready) engine.stop() }

    fun shutdown() { engine.stop(); engine.shutdown() }

    companion object {
        val SCRIPT = """
(function(){
 if(window.__ttsInstalled||!window.AndroidTts)return; window.__ttsInstalled=true;
 var pending={},n=0,listeners=[];
 function U(t){this.text=t||'';this.lang='';this.voice=null;this.rate=1;this.pitch=1;this.volume=1;
  this.onstart=null;this.onend=null;this.onerror=null;}
 U.prototype.addEventListener=function(t,f){this['on'+t]=f};
 var S={speaking:false,pending:false,paused:false,onvoiceschanged:null,
  getVoices:function(){return JSON.parse(AndroidTts.voices())},
  speak:function(u){var id='u'+(++n);pending[id]=u;this.speaking=true;
   var v=u.voice;AndroidTts.speak(id,String(u.text),u.lang||(v&&v.lang)||document.documentElement.lang||'de-DE',
   v?v.name:'',u.rate,u.pitch,u.volume)},
  cancel:function(){pending={};this.speaking=false;AndroidTts.stop()},
  pause:function(){},resume:function(){},
  addEventListener:function(t,f){if(t==='voiceschanged')listeners.push(f)},
  removeEventListener:function(t,f){listeners=listeners.filter(function(x){return x!==f})}};
 window.__ttsEvent=function(id,type){var u=pending[id];if(!u)return;
  if(type!=='start'){delete pending[id];S.speaking=Object.keys(pending).length>0}
  var f=u['on'+type];if(f)f.call(u,{type:type,utterance:u})};
 window.__ttsVoices=function(){var e={type:'voiceschanged'};
  if(S.onvoiceschanged)S.onvoiceschanged(e);listeners.forEach(function(f){f(e)})};
 Object.defineProperty(window,'speechSynthesis',{value:S,configurable:true});
 window.SpeechSynthesisUtterance=U;
 window.__ttsVoices();
})();
""".trimIndent()
    }
}
