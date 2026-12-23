package com.network.app

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.webkit.JavascriptInterface
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import java.io.File
import java.io.FileInputStream
import java.io.InputStream
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * The studio (video editor, animation, background remover) on the phone. It is a web app packed in assets/studio and shown full screen here;
 * the phone's own video decoder and encoder do the heavy work. StudioServer hands it its files, the person's media and a place to save.
 */
class StudioActivity : ComponentActivity() {
    private var web: WebView? = null
    private lateinit var frame: FrameLayout
    private val many = registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { StudioPhone.picked(it) }
    private val one = registerForActivityResult(ActivityResultContracts.OpenDocument()) { StudioPhone.picked(listOfNotNull(it)) }

    override fun onCreate(s: Bundle?) {
        super.onCreate(s)
        enableEdgeToEdge(SystemBarStyle.dark(Color.TRANSPARENT), SystemBarStyle.dark(Color.TRANSPARENT))
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)            // an export stops if the screen turns off
        Net.init(this); StudioPhone.now = this
        frame = FrameLayout(this).apply { setBackgroundColor(Color.rgb(22, 22, 23)) }
        ViewCompat.setOnApplyWindowInsetsListener(frame) { v, i ->
            val b = i.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout() or WindowInsetsCompat.Type.ime())
            v.setPadding(b.left, b.top, b.right, b.bottom); WindowInsetsCompat.CONSUMED
        }
        setContentView(frame)
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() { val w = web; if (w == null) finish() else w.evaluateJavascript("!!(window.studioBack&&studioBack())") { if (it != "true") finish() } }
        })
        load()
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun load() {
        val url = try { StudioServer.url(StudioPhone, intent.getStringExtra("screen") ?: "editor") } catch (_: Exception) { Toast.makeText(this, "Couldn't start the studio", Toast.LENGTH_LONG).show(); finish(); return }
        val w = try { WebView(this) } catch (_: Exception) { Toast.makeText(this, "Android System WebView is missing or switched off", Toast.LENGTH_LONG).show(); finish(); return }
        web = w
        w.settings.apply { javaScriptEnabled = true; domStorageEnabled = true; mediaPlaybackRequiresUserGesture = false; allowFileAccess = false; allowContentAccess = false; textZoom = 100 }
        w.setBackgroundColor(Color.rgb(22, 22, 23)); w.overScrollMode = View.OVER_SCROLL_NEVER; w.isVerticalScrollBarEnabled = false; w.isHorizontalScrollBarEnabled = false
        w.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(v: WebView, r: WebResourceRequest) = r.url.host != "127.0.0.1"       // nothing else is ever opened in here
            override fun onRenderProcessGone(v: WebView, d: RenderProcessGoneDetail): Boolean {
                // the phone ran out of memory and stopped the page. The project was saved, so start the page again
                frame.removeView(v); v.destroy(); if (web === v) web = null
                Toast.makeText(this@StudioActivity, "The phone ran low on memory. Your project was saved", Toast.LENGTH_LONG).show(); if (!isFinishing) load(); return true
            }
        }
        frame.addView(w, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        w.loadUrl(url)
    }
    fun pick(types: Array<String>, several: Boolean) = if (several) many.launch(types) else one.launch(types)
    override fun onPause() { super.onPause(); web?.evaluateJavascript("dispatchEvent(new Event('pagehide'))", null) }          // save now, in case Android closes the app
    override fun onDestroy() { if (StudioPhone.now === this) { StudioPhone.now = null; StudioPhone.picked(emptyList()) }; web?.let { frame.removeView(it); it.destroy() }; web = null; super.onDestroy() }

    companion object { fun open(c: Context, screen: String) = c.startActivity(Intent(c, StudioActivity::class.java).putExtra("screen", screen)) }
}

object StudioPhone : StudioHost {
    @Volatile var now: StudioActivity? = null
    override val platform = "phone"
    override val dir get() = File(Net.app.filesDir, "studio")
    override fun asset(path: String): InputStream? = try { Net.app.assets.open("studio/$path") } catch (_: Exception) { null }

    @Volatile private var wait: CountDownLatch? = null
    @Volatile private var got = emptyList<Uri>()
    fun picked(l: List<Uri>) { got = l; wait?.countDown() }
    init { StudioServer.routes["close"] = { _, res -> now?.runOnUiThread { now?.finish() }; res.json(org.json.JSONObject()) } }

    override fun pick(kind: String, many: Boolean): List<StudioHost.Picked> {
        val a = now ?: return emptyList(); val l = CountDownLatch(1); got = emptyList(); wait = l
        a.runOnUiThread { try { a.pick(when (kind) { "video" -> arrayOf("video/*"); "audio" -> arrayOf("audio/*"); "image" -> arrayOf("image/*"); else -> arrayOf("video/*", "image/*", "audio/*") }, many) } catch (_: Exception) { l.countDown() } }
        l.await(20, TimeUnit.MINUTES); wait = null
        return got.map { u ->
            val r = Net.app.contentResolver; var name = "file"
            try { r.query(u, null, null, null, null)?.use { if (it.moveToFirst()) name = it.getString(it.getColumnIndexOrThrow(OpenableColumns.DISPLAY_NAME)) ?: name } } catch (_: Exception) {}
            val mime = r.getType(u) ?: StudioServer.mimeOf(name)
            // keep access after a restart. Some apps don't allow that, or give a file that can't be read from the middle: those are copied
            val keep = try { r.takePersistableUriPermission(u, Intent.FLAG_GRANT_READ_URI_PERMISSION); open(u.toString()).use { it.channel.position(0); it.channel.size() > 0 } } catch (_: Exception) { false }
            if (keep) StudioHost.Picked(u.toString(), name, mime)
            else { val f = File(File(dir, "media").apply { mkdirs() }, UUID.randomUUID().toString().take(8) + "_" + StudioServer.safeName(name)); r.openInputStream(u)!!.use { i -> f.outputStream().use { i.copyTo(it, 1 shl 17) } }; StudioHost.Picked(f.absolutePath, name, mime) }
        }
    }
    override fun open(ref: String): FileInputStream = ParcelFileDescriptor.AutoCloseInputStream(Net.app.contentResolver.openFileDescriptor(Uri.parse(ref), "r")!!)

    override fun publish(tmp: File, name: String): Pair<File, String> {
        val out = Environment.getExternalStorageDirectory(); val stem = name.substringBeforeLast('.'); val ext = name.substringAfterLast('.'); var n = name; var k = 1
        while (File(out, "Networkapp/Studio/$n").exists() || File(out, "Download/Networkapp/Studio/$n").exists()) n = "$stem (${k++}).$ext"
        val keep = File(File(Net.app.filesDir, "in").apply { mkdirs() }, UUID.randomUUID().toString().take(8) + "_" + n); if (!tmp.renameTo(keep)) { tmp.copyTo(keep); tmp.delete() }
        val pub = Net.publicCopy(keep, n, "", "Studio"); Handler(Looper.getMainLooper()).post { Net.log("Saved “$n” from the studio") }
        if (pub.isEmpty()) return keep to "Saved inside Network. Use Share to keep a copy"
        val f = File(out, pub.trimStart('/')); if (f.canRead() && f.length() == keep.length()) { keep.delete(); return f to "Saved in ${pub.substringBeforeLast('/')}" }
        return keep to "Saved in ${pub.substringBeforeLast('/')}"
    }
    override fun view(f: File) { val a = now ?: return; a.runOnUiThread { openFile(a, f.absolutePath) } }
    override fun share(f: File) { val a = now ?: return; a.runOnUiThread { try { AudioEditor.share(a, f, "Share") } catch (_: Exception) { Toast.makeText(a, "Couldn't share that", Toast.LENGTH_SHORT).show() } } }
}

/**
 * Runs JavaScript for the video downloader. YouTube asks for a small puzzle to be solved with JavaScript before it hands out a video; on a PC the
 * downloader uses Deno, here it uses the phone's own browser engine. The code runs in a worker inside a page that is never shown and has
 * no address, so it can't reach the app, the network or anything on the phone. Called from dl.py, on a background thread.
 */
object JsBox {
    private const val PAGE = """
<script>
var w = new Worker(URL.createObjectURL(new Blob(["['location','navigator','XMLHttpRequest'].forEach(function(k){Object.defineProperty(self,k,{value:undefined,writable:true,configurable:true})});onmessage=function(e){var o=[],l=function(){o.push([].slice.call(arguments).join(' '))};console.log=l;try{(0,eval)(e.data);postMessage(['ok',o.join('\\n')])}catch(x){postMessage(['no',String(x&&x.stack||x)])}}"], {type: 'text/javascript'})));
w.onmessage = function (e) { box.done(e.data[0], e.data[1]); }; w.onerror = function (e) { box.done('no', e.message || 'error'); };
w.postMessage(box.code());
</script>
"""
    private class Bridge(private val code: String) {
        val done = CountDownLatch(1); @Volatile var ok = false; @Volatile var text = "No answer"
        @JavascriptInterface fun code() = code
        @JavascriptInterface fun done(kind: String, value: String) { ok = kind == "ok"; text = value; done.countDown() }
    }
    @SuppressLint("SetJavaScriptEnabled")
    @JvmStatic fun run(code: String): String {
        val b = Bridge(code); val main = Handler(Looper.getMainLooper()); var w: WebView? = null
        main.post {
            try { w = WebView(Net.app).apply { settings.javaScriptEnabled = true; settings.blockNetworkLoads = true; addJavascriptInterface(b, "box"); loadDataWithBaseURL("https://network.invalid/", PAGE, "text/html", "utf-8", null) } }
            catch (e: Exception) { b.done("no", e.message ?: "The browser engine didn't start") }
        }
        val answered = b.done.await(90, TimeUnit.SECONDS); main.post { w?.destroy() }
        if (!answered || !b.ok) throw IllegalStateException(b.text.take(300))
        return b.text
    }
}
