package com.cxscan.app

import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import android.print.PageRange
import android.print.PrintAttributes
import android.print.PrintDocumentAdapter
import android.print.PrintDocumentInfo
import android.print.PrintManager
import android.view.Gravity
import android.view.View
import android.widget.*
import androidx.activity.ComponentActivity
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.FileProvider
import com.google.mlkit.vision.documentscanner.GmsDocumentScannerOptions
import com.google.mlkit.vision.documentscanner.GmsDocumentScanning
import com.google.mlkit.vision.documentscanner.GmsDocumentScanningResult
import java.io.File
import kotlin.concurrent.thread

/** The Rust library (rust/src/lib.rs). */
object Core {
    init { System.loadLibrary("cxcore") }
    external fun buildPdf(spec: String, gray: Boolean, actualSize: Boolean, out: String): String
}

private data class Doc(val id: String, val title: String, val hint: String, val card: Boolean)

private val DOCS = listOf(
    Doc("aadhaar", "Aadhaar Card", "Front + back on one page", true),
    Doc("pan", "PAN Card", "One page", true),
    Doc("rc", "RC Book", "Front + back on one page", true),
    Doc("insurance", "Insurance", "Full A4, up to 10 pages", false),
)

private val BLUE = Color.parseColor("#1746A2")

class MainActivity : ComponentActivity() {
    private var scanning: String? = null
    private var toSave: File? = null
    private lateinit var list: LinearLayout
    private lateinit var name: EditText
    private lateinit var blackWhite: Switch
    private lateinit var actualSize: Switch

    private val scanDir by lazy { File(filesDir, "scans").apply { mkdirs() } }
    private val pdfDir by lazy { File(cacheDir, "pdf").apply { mkdirs() } }

    private val scanner = registerForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { result ->
        val id = scanning ?: return@registerForActivityResult
        if (result.resultCode != RESULT_OK) return@registerForActivityResult
        val pages = GmsDocumentScanningResult.fromActivityResultIntent(result.data)?.pages
            ?: return@registerForActivityResult
        try {
            pagesOf(id).forEach { it.delete() }
            pages.forEachIndexed { i, page ->
                contentResolver.openInputStream(page.imageUri)!!.use { input ->
                    File(scanDir, "${id}_%02d.jpg".format(i)).outputStream().use { input.copyTo(it) }
                }
            }
        } catch (e: Exception) {
            toast("Could not save scan: ${e.message}")
        }
        refresh()
    }

    private val saver = registerForActivityResult(ActivityResultContracts.CreateDocument("application/pdf")) { uri: Uri? ->
        val source = toSave
        if (uri != null && source != null) {
            try {
                contentResolver.openOutputStream(uri)!!.use { out -> source.inputStream().use { it.copyTo(out) } }
                toast("Saved")
            } catch (e: Exception) {
                toast("Could not save: ${e.message}")
            }
        }
    }

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        scanning = state?.getString("scanning")
        toSave = state?.getString("toSave")?.let { File(it) }
        window.statusBarColor = BLUE

        val root = column().apply { setPadding(dp(16), dp(16), dp(16), dp(32)) }
        root.addView(text("CX Scan", 26f, BLUE))
        name = EditText(this).apply {
            id = View.generateViewId()
            hint = "Customer name"
            isSingleLine = true
        }
        root.addView(name)
        list = column()
        root.addView(list)
        blackWhite = Switch(this).apply { text = "Black & white print"; isChecked = true }
        actualSize = Switch(this).apply { text = "Real card size (off = large)" }
        root.addView(blackWhite, spaced())
        root.addView(actualSize, spaced())
        root.addView(button("Print all") { make(DOCS) { print(it) } }, spaced())
        root.addView(button("Share PDF (WhatsApp, email)") { make(DOCS) { share(it) } }, spaced())
        root.addView(button("Save PDF to phone") { make(DOCS) { save(it) } }, spaced())
        root.addView(button("New customer (delete scans)") { confirmClear() }, spaced())
        setContentView(ScrollView(this).apply { addView(root) })
        refresh()
    }

    override fun onSaveInstanceState(out: Bundle) {
        super.onSaveInstanceState(out)
        out.putString("scanning", scanning)
        out.putString("toSave", toSave?.path)
    }

    private fun pagesOf(id: String): List<File> =
        scanDir.listFiles { f -> f.name.startsWith("${id}_") }?.sortedBy { it.name } ?: emptyList()

    private fun refresh() {
        list.removeAllViews()
        for (doc in DOCS) {
            val count = pagesOf(doc.id).size
            val box = column().apply {
                setPadding(dp(16), dp(12), dp(16), dp(12))
                background = GradientDrawable().apply {
                    cornerRadius = dp(12).toFloat()
                    setColor(Color.parseColor(if (count > 0) "#E5F4EA" else "#F1F3F8"))
                }
            }
            box.addView(text(doc.title, 18f, Color.BLACK))
            box.addView(text(if (count > 0) "✓ $count photo(s) scanned" else doc.hint, 13f, Color.DKGRAY))
            box.addView(button(if (count > 0) "Scan again" else "Scan") { scan(doc) })
            if (count > 0) box.addView(button("Print only this") { make(listOf(doc)) { print(it) } })
            list.addView(box, spaced())
        }
    }

    private fun scan(doc: Doc) {
        scanning = doc.id
        val options = GmsDocumentScannerOptions.Builder()
            .setGalleryImportAllowed(true)
            .setPageLimit(if (doc.card) 2 else 10)
            .setResultFormats(GmsDocumentScannerOptions.RESULT_FORMAT_JPEG)
            .setScannerMode(GmsDocumentScannerOptions.SCANNER_MODE_FULL)
            .build()
        GmsDocumentScanning.getClient(options).getStartScanIntent(this)
            .addOnSuccessListener { scanner.launch(IntentSenderRequest.Builder(it).build()) }
            .addOnFailureListener { toast("Scanner not available: ${it.message}") }
    }

    /** Asks Rust to lay out the pages, off the main thread. */
    private fun make(docs: List<Doc>, then: (File) -> Unit) {
        val spec = StringBuilder()
        for (doc in docs) {
            val files = pagesOf(doc.id)
            if (files.isEmpty()) continue
            // Cards share one page; insurance gets one page per photo.
            val pages = if (doc.card) listOf(files) else files.map { listOf(it) }
            for (page in pages) {
                spec.append(if (doc.card) "card" else "full")
                page.forEach { spec.append('\t').append(it.path) }
                spec.append('\n')
            }
        }
        val safe = name.text.toString().replace(Regex("[^\\p{L}\\p{M}\\p{N} _-]"), "").trim()
        val label = safe.ifEmpty { "Customer" } + if (docs.size == 1) " ${docs[0].title}" else " Documents"
        val out = File(pdfDir, "$label.pdf")
        val gray = blackWhite.isChecked
        val actual = actualSize.isChecked
        toast("Making PDF…")
        thread {
            val error = Core.buildPdf(spec.toString(), gray, actual, out.path)
            runOnUiThread { if (error.isEmpty()) then(out) else toast(error) }
        }
    }

    private fun print(file: File) {
        val adapter = object : PrintDocumentAdapter() {
            override fun onLayout(old: PrintAttributes?, new: PrintAttributes, signal: CancellationSignal,
                                  callback: LayoutResultCallback, extras: Bundle?) {
                if (signal.isCanceled) return callback.onLayoutCancelled()
                val info = PrintDocumentInfo.Builder(file.name)
                    .setContentType(PrintDocumentInfo.CONTENT_TYPE_DOCUMENT).build()
                callback.onLayoutFinished(info, old != new)
            }

            override fun onWrite(pages: Array<out PageRange>, destination: ParcelFileDescriptor,
                                 signal: CancellationSignal, callback: WriteResultCallback) {
                try {
                    file.inputStream().use { input ->
                        ParcelFileDescriptor.AutoCloseOutputStream(destination.dup()).use { input.copyTo(it) }
                    }
                    callback.onWriteFinished(arrayOf(PageRange.ALL_PAGES))
                } catch (e: Exception) {
                    callback.onWriteFailed(e.message)
                }
            }
        }
        val attributes = PrintAttributes.Builder()
            .setMediaSize(PrintAttributes.MediaSize.ISO_A4)
            .setColorMode(if (blackWhite.isChecked) PrintAttributes.COLOR_MODE_MONOCHROME
                          else PrintAttributes.COLOR_MODE_COLOR)
            .build()
        (getSystemService(Context.PRINT_SERVICE) as PrintManager).print(file.name, adapter, attributes)
    }

    private fun share(file: File) {
        val uri = FileProvider.getUriForFile(this, "com.cxscan.app.files", file)
        val intent = Intent(Intent.ACTION_SEND).setType("application/pdf")
            .putExtra(Intent.EXTRA_STREAM, uri)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        startActivity(Intent.createChooser(intent, "Share PDF"))
    }

    private fun save(file: File) {
        toSave = file
        saver.launch(file.name)
    }

    private fun confirmClear() {
        AlertDialog.Builder(this)
            .setMessage("Delete all scans of this customer from the app?")
            .setPositiveButton("Delete") { _, _ ->
                scanDir.listFiles()?.forEach { it.delete() }
                pdfDir.listFiles()?.forEach { it.delete() }
                name.setText("")
                refresh()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
    private fun toast(message: String) = Toast.makeText(this, message, Toast.LENGTH_LONG).show()
    private fun column() = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
    private fun spaced() = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(10) }

    private fun text(value: String, size: Float, color: Int) = TextView(this).apply {
        text = value
        textSize = size
        setTextColor(color)
    }

    private fun button(label: String, action: () -> Unit) = Button(this).apply {
        text = label
        isAllCaps = false
        gravity = Gravity.CENTER
        setTextColor(Color.WHITE)
        background = GradientDrawable().apply { cornerRadius = dp(10).toFloat(); setColor(BLUE) }
        setOnClickListener { action() }
        layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) }
    }
}
