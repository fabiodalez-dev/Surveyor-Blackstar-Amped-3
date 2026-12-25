package com.example.amped3controller

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.view.KeyEvent
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : ComponentActivity() {
    private lateinit var controller:AmpedMidiController
    private var notice by mutableStateOf("")
    private val export=registerForActivityResult(ActivityResultContracts.CreateDocument("application/json")){ uri ->
        if(uri!=null) lifecycleScope.launch {
            notice = runCatching { withContext(Dispatchers.IO) {
                contentResolver.openOutputStream(uri)!!.bufferedWriter().use { it.write(controller.exportData()) }
            }; T("Libreria e backup esportati", "Library and backups exported") }
                .getOrElse { "Export: ${it.message}" }
        }
    }
    private val import=registerForActivityResult(ActivityResultContracts.OpenDocument()){uri ->
        if(uri!=null) lifecycleScope.launch {
            notice=runCatching { withContext(Dispatchers.IO) {
                val data = contentResolver.openInputStream(uri)!!.use { Recovery.readLimited(it, 32_000_000) }
                controller.importData(data.toString(Charsets.UTF_8))
            }}.getOrElse { "Import: ${it.message}" }
        }
    }
    private val importIr=registerForActivityResult(ActivityResultContracts.OpenDocument()){uri ->
        if(uri!=null) lifecycleScope.launch {
            runCatching {
                val bytes = withContext(Dispatchers.IO) {
                    contentResolver.openInputStream(uri)!!.use { Recovery.readLimited(it, 16*1024*1024) }
                }
                notice = controller.importAny(bytes, displayName(uri)) ?: ""
            }.onFailure { notice=it.message ?: "Import failed" }
        }
    }
    private val importIrs=registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()){uris ->
        if(uris.isNotEmpty()) lifecycleScope.launch {
            runCatching {
                val files = withContext(Dispatchers.IO) {
                    uris.take(40).map { uri ->
                        contentResolver.openInputStream(uri)!!.use { Recovery.readLimited(it, 16*1024*1024) } to displayName(uri)
                    }
                }
                controller.convertBatch(files, controller.irOptions.value)
            }.onFailure { notice=it.message ?: "Import failed" }
        }
    }
    /** The name the user sees in their file manager, not the opaque last segment of a content URI. */
    private fun displayName(uri: Uri): String = runCatching {
        contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) c.getString(0) else null
        }
    }.getOrNull()?.take(80) ?: uri.lastPathSegment?.substringAfterLast('/')?.take(80) ?: "impulse.wav"

    /** A reference recording for tone match, or a dry guitar track for the preview. */
    private var audioTarget: String = ""
    private val pickAudio=registerForActivityResult(ActivityResultContracts.OpenDocument()){uri ->
        if(uri!=null) lifecycleScope.launch {
            runCatching {
                val bytes = withContext(Dispatchers.IO) { contentResolver.openInputStream(uri)!!.use { Recovery.readLimited(it, 48*1024*1024) } }
                when (audioTarget) {
                    "reference" -> controller.loadReference(bytes, displayName(uri))
                    "source" -> controller.loadReferenceSource(bytes, displayName(uri))
                    else -> controller.loadDryTrack(bytes, displayName(uri))
                }
            }.onFailure { notice = it.message ?: "Import failed" }
        }
    }

    /** Files and links handed over by other apps: a WAV from a download, a shared profile, a QR link. */
    /** What another app or a link wants to import, waiting for the user's yes. */
    private class PendingImport(val description: String, val run: () -> Unit)
    private var pendingImport by mutableStateOf<PendingImport?>(null)

    private fun askLink(link: String) {
        val p = controller.profileInLink(link) ?: run { notice = T("Link non valido o che non contiene un profilo cassa", "Invalid link, or not a cabinet profile"); return }
        pendingImport = PendingImport(T("il profilo cassa \"${p.name}\" (da ${p.source})", "the cabinet profile \"${p.name}\" (from ${p.source})")) { notice = controller.importLink(link) }
    }

    // Everything here comes from outside the app, so nothing is imported until the user confirms.
    private fun receive(intent: Intent?) {
        intent ?: return
        val link = intent.data?.takeIf { it.scheme == "surveyor" }
        if (link != null) { askLink(link.toString()); return }
        val uri: Uri? = when (intent.action) {
            Intent.ACTION_VIEW -> intent.data
            Intent.ACTION_SEND -> if (android.os.Build.VERSION.SDK_INT >= 33) intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
                else @Suppress("DEPRECATION") intent.getParcelableExtra(Intent.EXTRA_STREAM)
            else -> null
        }
        if (uri == null) {
            intent.getStringExtra(Intent.EXTRA_TEXT)?.takeIf { intent.action == Intent.ACTION_SEND }?.let { text ->
                if (text.trim().startsWith("surveyor://")) askLink(text.trim())
                else pendingImport = PendingImport(T("il testo condiviso (%d caratteri)", "the shared text (%d characters)").format(text.length)) { notice = controller.importData(text) }
            }
            return
        }
        val name = displayName(uri)
        pendingImport = PendingImport(T("il file \"$name\"", "the file \"$name\"")) {
            lifecycleScope.launch {
                notice = runCatching {
                    val bytes = withContext(Dispatchers.IO) { contentResolver.openInputStream(uri)!!.use { Recovery.readLimited(it, 32*1024*1024) } }
                    controller.importAny(bytes, name) ?: ""
                }.getOrElse { it.message ?: "Import failed" }
            }
        }
    }

    override fun onDestroy() { if (isFinishing) Footswitch.stopMidi(); super.onDestroy() }

    override fun onNewIntent(intent: Intent) { super.onNewIntent(intent); setIntent(intent); receive(intent) }

    // a page turner or keyboard footswitch, while the stage screen is open: taken here, before Compose
    // would spend arrows, page keys and Enter on moving the focus and pressing whatever holds it
    @android.annotation.SuppressLint("RestrictedApi")   // public on Activity; only the androidx override is marked
    override fun dispatchKeyEvent(event: KeyEvent): Boolean = Footswitch.handleKey(event) || super.dispatchKeyEvent(event)

    private fun share(text: String, subject: String) {
        startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain")
            .putExtra(Intent.EXTRA_SUBJECT, subject).putExtra(Intent.EXTRA_TEXT, text), subject))
    }

    private var afterMicrophone: (() -> Unit)? = null
    private val microphone=registerForActivityResult(ActivityResultContracts.RequestPermission()){ granted ->
        if (granted) { clearMicNotice(); afterMicrophone?.invoke() } else notice = micNotice()
        afterMicrophone = null
    }
    private fun micNotice() = T("Serve il permesso del microfono per misurare. Se Android non lo chiede più, concedilo nelle impostazioni dell'app, alla voce Autorizzazioni.", "Measuring needs the microphone permission. If Android no longer asks, allow it in the app's settings, under Permissions.")
    /** Once the microphone is allowed the old refusal no longer applies. */
    private fun clearMicNotice() { if (notice == micNotice()) notice = "" }
    private fun withMicrophone(block: () -> Unit) {
        if (checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) == android.content.pm.PackageManager.PERMISSION_GRANTED) { clearMicNotice(); block() }
        else { afterMicrophone = block; microphone.launch(android.Manifest.permission.RECORD_AUDIO) }
    }
    private var wavToSave: ByteArray? = null
    private val saveWav=registerForActivityResult(ActivityResultContracts.CreateDocument("audio/wav")){ uri ->
        val bytes = wavToSave
        if(uri!=null && bytes!=null) lifecycleScope.launch {
            notice = runCatching { withContext(Dispatchers.IO) { contentResolver.openOutputStream(uri)!!.use { it.write(bytes) } }; T("WAV salvato", "WAV saved") }
                .getOrElse { "WAV: ${it.message}" }
        }
    }

    private var profileToExport: String? = null
    private val exportProfile=registerForActivityResult(ActivityResultContracts.CreateDocument("application/json")){ uri ->
        val id = profileToExport
        if(uri!=null && id!=null) lifecycleScope.launch {
            notice = runCatching { withContext(Dispatchers.IO) {
                val text = controller.exportCustom(id) ?: error("profile not found")
                contentResolver.openOutputStream(uri)!!.bufferedWriter().use { it.write(text) }
            }; T("Profilo esportato", "Profile exported") }.getOrElse { "Export: ${it.message}" }
        }
    }
    override fun onCreate(savedInstanceState:Bundle?){
        super.onCreate(savedInstanceState);enableEdgeToEdge()
        AppPrefs.init(this)
        Footswitch.startMidi(this)
        val model=ViewModelProvider(this)[ControllerModel::class.java]
        controller=model.controller
        setContent {
            MaterialTheme(colorScheme=darkColorScheme(primary=Red,onPrimary=Coal,background=Coal,surface=Coal,surfaceVariant=Panel,onSurface=Paper,onSurfaceVariant=Muted,secondary=Red)) {
                val wav = arrayOf("audio/wav","audio/x-wav","audio/aiff","audio/x-aiff","audio/flac","audio/x-flac","application/zip","application/octet-stream","*/*")
                val audio = arrayOf("audio/*","application/octet-stream")
                AmpedApp(controller,notice,UiActions(
                    export={export.launch("Amped3-preset-e-backup.json")},
                    import={import.launch(arrayOf("application/json","text/plain","text/xml","application/xml","*/*"))},
                    importIr={importIr.launch(wav)},
                    importIrs={importIrs.launch(wav)},
                    exportProfile={ p -> profileToExport = p.id; exportProfile.launch("${p.name.replace(Regex("[^A-Za-z0-9 _-]"),"")}.cab.json") },
                    pickReference={ audioTarget = "reference"; pickAudio.launch(audio) },
                    pickReferenceSource={ audioTarget = "source"; pickAudio.launch(audio) },
                    pickDryTrack={ audioTarget = "dry"; pickAudio.launch(audio) },
                    share={ text, subject -> share(text, subject) },
                    withMicrophone={ withMicrophone(it) },
                    saveWav={ bytes -> wavToSave = bytes; saveWav.launch("surveyor-misura.wav") }))
                pendingImport?.let { p ->
                    AlertDialog(onDismissRequest = { pendingImport = null },
                        title = { Text(T("Importare?", "Import?")) },
                        text = { Text(T("Un'altra app o un link vuole importare ${p.description} nella libreria del telefono. Non viene scritto nulla sulla pedaliera.",
                            "Another app or a link wants to import ${p.description} into the phone's library. Nothing is written to the pedal.")) },
                        confirmButton = { TextButton(onClick = { pendingImport = null; p.run() }) { Text(T("Importa", "Import")) } },
                        dismissButton = { TextButton(onClick = { pendingImport = null }) { Text(T("Annulla", "Cancel")) } })
                }
            }
        }
        val debug = (applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0
        model.startOnce { if (debug && intent?.getBooleanExtra("demo", false) == true) it.enableDemo() else it.connectToAmp() }
        if (savedInstanceState == null) receive(intent)
        // debug-only hook so the conversion path can be exercised without driving the file picker:
        //   adb shell am start ... --ez demo true --es ir /sdcard/Download/some.wav
        if (debug && savedInstanceState == null) intent?.getStringExtra("ir")?.let { path ->
            runCatching { java.io.File(path).inputStream().use { Recovery.readLimited(it, 16*1024*1024) } }
                .onSuccess { controller.convertIr(it, java.io.File(path).name) }
                .onFailure { notice = T("IR non leggibile: ${it.message}", "Cannot read that IR: ${it.message}") }
        }
    }

}

/** Persisted by [AppPrefs]; change it through [AppPrefs.setLanguage]. */
var lang by mutableStateOf("en")
fun T(it: String, en: String) = if (lang == "it") it else en
