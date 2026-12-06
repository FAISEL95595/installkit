package com.faisel.installkit.sample

import android.app.Activity
import android.app.admin.DeviceAdminReceiver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.view.View
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import com.faisel.installkit.InstallKit
import com.faisel.installkit.InstallResult
import com.faisel.installkit.InstallSource
import com.faisel.installkit.Languages
import com.faisel.installkit.Method
import com.faisel.installkit.PackageSourceType
import com.faisel.installkit.SplitSelection
import com.faisel.installkit.dhizuku.DhizukuBackend
import com.faisel.installkit.root.RootBackend
import com.faisel.installkit.shizuku.ShizukuBackend
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

class SampleAdmin : DeviceAdminReceiver()

object Kit {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    @Volatile
    private var kit: InstallKit? = null

    fun get(context: Context): InstallKit =
        kit ?: synchronized(this) {
            if (BuildConfig.DEBUG) runCatching {
                Class.forName("com.topjohnwu.superuser.Shell").getField("enableVerboseLogging").setBoolean(null, true)
            }
            kit ?: InstallKit(context.applicationContext, RootBackend(), ShizukuBackend(), DhizukuBackend()).also { kit = it }
        }
}

class MainActivity : Activity() {

    private lateinit var caps: TextView
    private lateinit var details: TextView
    private lateinit var log: TextView
    private lateinit var method: Spinner
    private lateinit var pkg: EditText
    private lateinit var allSplits: CheckBox
    private lateinit var downgrade: CheckBox
    private var picked: List<Uri> = emptyList()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val pad = (16 * resources.displayMetrics.density).toInt()
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
        }
        fun add(v: View) = root.addView(v, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        fun button(text: Int, onClick: () -> Unit) = Button(this).apply {
            setText(text)
            setOnClickListener { onClick() }
        }
        caps = TextView(this)
        add(caps)
        add(TextView(this).apply { setText(R.string.method) })
        method = Spinner(this).apply {
            adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_dropdown_item, Method.entries.map { it.name })
        }
        add(method)
        add(button(R.string.prepare) { prepare() })
        add(button(R.string.refresh) { refresh() })
        add(button(R.string.pick) { pick() })
        details = TextView(this).apply { setTextIsSelectable(true) }
        add(details)
        allSplits = CheckBox(this).apply { setText(R.string.all_splits) }
        add(allSplits)
        downgrade = CheckBox(this).apply { setText(R.string.downgrade) }
        add(downgrade)
        add(button(R.string.install) { installPicked() })
        pkg = EditText(this).apply {
            setHint(R.string.package_hint)
            setSingleLine()
        }
        add(pkg)
        add(button(R.string.uninstall) { uninstall(pkg.text.toString().trim(), selectedMethod()) })
        log = TextView(this).apply { setTextIsSelectable(true) }
        add(log)
        setContentView(ScrollView(this).apply { addView(root) })
        refresh()
        handleAutomation(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleAutomation(intent)
    }

    private fun selectedMethod(): Method = Method.valueOf(method.selectedItem as String)

    private fun refresh() {
        val c = Kit.get(this).capabilities()
        caps.text = "API ${c.sdkInt} · auto=${c.autoMethod}\nDO=${c.isDeviceOwner} PO=${c.isProfileOwner} system=${c.hasInstallPermission}\n" +
            "unknown sources=${c.canRequestPackageInstalls} silent updates=${c.canUpdateWithoutUserAction}\n" +
            c.backends.entries.joinToString(" ") { "${it.key}=${it.value}" }
    }

    private fun prepare() {
        val m = selectedMethod()
        Kit.scope.launch {
            val ok = Kit.get(this@MainActivity).prepare(m)
            append("prepare $m: $ok")
            refresh()
        }
    }

    private fun pick() {
        val i = Intent(Intent.ACTION_OPEN_DOCUMENT)
            .addCategory(Intent.CATEGORY_OPENABLE)
            .setType("*/*")
            .putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
        startActivityForResult(i, 1)
    }

    @Deprecated("platform API")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != 1 || resultCode != RESULT_OK || data == null) return
        val uris = ArrayList<Uri>()
        data.clipData?.let { clip -> for (i in 0 until clip.itemCount) uris.add(clip.getItemAt(i).uri) }
        if (uris.isEmpty()) data.data?.let { uris.add(it) }
        picked = uris
        val source = sourceOf(uris) ?: return
        Kit.scope.launch {
            val text = try {
                val d = Kit.get(this@MainActivity).inspect(source, selection())
                pkg.setText(d.packageName)
                "${d.label ?: ""} ${d.packageName}\n${d.format} v${d.versionName} (${d.versionCode}) min ${d.minSdk} target ${d.targetSdk}\n" +
                    "installed: ${d.installedVersionCode ?: "-"}  problems: ${d.problems}\n" +
                    "signer: ${d.signers.joinToString()}\n" +
                    d.splits.joinToString("\n") { "${if (it.selected) "✓" else "·"} ${it.kind} ${it.name.ifEmpty { "base" }} ${it.size / 1024} KB" } +
                    (if (d.obbFiles.isNotEmpty()) "\nOBB: " + d.obbFiles.joinToString() else "")
            } catch (e: Exception) {
                "inspect failed: ${e.message}"
            }
            details.text = text
        }
    }

    private fun sourceOf(uris: List<Uri>): InstallSource? = when {
        uris.isEmpty() -> null
        uris.size == 1 -> InstallSource.of(uris[0])
        else -> InstallSource.ofSplitUris(uris)
    }

    private fun selection(): SplitSelection = if (allSplits.isChecked) SplitSelection.All else SplitSelection.Auto()

    private fun installPicked() {
        val source = sourceOf(picked) ?: return
        install(source, selectedMethod(), selection(), downgrade.isChecked, null, null, "install")
    }

    private fun install(
        source: InstallSource,
        m: Method,
        splits: SplitSelection,
        allowDowngrade: Boolean,
        sha: String?,
        signer: String?,
        tag: String,
        addTo: String? = null,
        delayMs: Long = 0,
    ) {
        Kit.scope.launch {
            if (delayMs > 0) kotlinx.coroutines.delay(delayMs)
            val kit = Kit.get(this@MainActivity)
            val configure: com.faisel.installkit.InstallOptions.() -> Unit = {
                method = m
                this.splits = splits
                this.allowDowngrade = allowDowngrade
                expectedSha256 = sha
                expectedSigners = signer?.let { setOf(it) } ?: emptySet()
                packageSource = PackageSourceType.STORE
                onProgress = { p -> Log.d(TAG, "progress ${p.stage} ${p.fraction}") }
            }
            val r = if (addTo != null) kit.addSplits(addTo, source, configure) else kit.install(source, configure)
            report(tag, r)
        }
    }

    private fun uninstall(name: String, m: Method, tag: String = "uninstall") {
        if (name.isEmpty()) return
        Kit.scope.launch {
            val r = Kit.get(this@MainActivity).uninstall(name) { method = m }
            report(tag, r)
        }
    }

    private suspend fun report(tag: String, r: InstallResult) {
        val line = when (r) {
            is InstallResult.Success -> "RESULT $tag OK ${r.packageName} method=${r.method} obb=${r.obbFilesCopied}"
            is InstallResult.Failure -> "RESULT $tag FAIL ${r.error} method=${r.method} status=${r.systemStatus} installed=${r.installed} msg=${r.message}"
        }
        Log.i(TAG, line)
        withContext(Dispatchers.IO) {
            runCatching { File(filesDir, "results.log").appendText(line + "\n") }
        }
        append(line)
        refresh()
    }

    private fun append(line: String) {
        log.text = line + "\n" + log.text
    }

    private fun handleAutomation(intent: Intent?) {
        val op = intent?.getStringExtra("op") ?: return
        intent.removeExtra("op")
        val m = intent.getStringExtra("method")?.let { Method.valueOf(it) } ?: Method.AUTO
        val tag = intent.getStringExtra("tag") ?: op
        val splits = when (intent.getStringExtra("splits")) {
            "all" -> SplitSelection.All
            "lang_all" -> SplitSelection.Auto(Languages.ALL)
            else -> SplitSelection.Auto()
        }
        when (op) {
            "install" -> {
                val paths = intent.getStringExtra("path")?.split(',')?.map { File(it) } ?: return
                val source = if (paths.size == 1) InstallSource.of(paths[0]) else InstallSource.ofSplits(paths)
                val background = intent.getBooleanExtra("background", false)
                if (background) moveTaskToBack(true)
                install(source, m, splits, intent.getBooleanExtra("downgrade", false), intent.getStringExtra("sha256"), intent.getStringExtra("signer"), tag, null, if (background) 3000 else 0)
            }
            "addsplits" -> {
                val paths = intent.getStringExtra("path")?.split(',')?.map { File(it) } ?: return
                val source = if (paths.size == 1) InstallSource.of(paths[0]) else InstallSource.ofSplits(paths)
                install(source, m, splits, false, null, null, tag, intent.getStringExtra("pkg") ?: return)
            }
            "uninstall" -> uninstall(intent.getStringExtra("pkg") ?: return, m, tag)
            "prepare" -> Kit.scope.launch {
                val ok = Kit.get(this@MainActivity).prepare(m)
                Log.i(TAG, "RESULT $tag prepare $m $ok")
                withContext(Dispatchers.IO) { runCatching { File(filesDir, "results.log").appendText("RESULT $tag prepare $m $ok\n") } }
            }
            "caps" -> {
                val c = Kit.get(this).capabilities()
                val line = "RESULT $tag caps auto=${c.autoMethod} DO=${c.isDeviceOwner} system=${c.hasInstallPermission} silentUpdates=${c.canUpdateWithoutUserAction} backends=${c.backends} sdk=${Build.VERSION.SDK_INT}"
                Log.i(TAG, line)
                runCatching { File(filesDir, "results.log").appendText(line + "\n") }
            }
        }
    }

    companion object {
        private const val TAG = "InstallKitSample"
    }
}
