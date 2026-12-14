package com.example.docscannerpdf

import android.app.Activity
import android.app.Dialog
import android.content.ClipData
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import android.util.LruCache
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.ImageView
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.FileProvider
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.mlkit.vision.documentscanner.GmsDocumentScannerOptions
import com.google.mlkit.vision.documentscanner.GmsDocumentScanning
import com.google.mlkit.vision.documentscanner.GmsDocumentScanningResult
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

class MainActivity : AppCompatActivity() {

    private lateinit var tvStatus: TextView
    private lateinit var tvEmptyHint: TextView
    private lateinit var rvPdfPages: RecyclerView
    private lateinit var btnScan: Button
    private lateinit var btnOpenPdf: Button
    private lateinit var btnSavePdf: Button
    private lateinit var btnSharePdf: Button

    private lateinit var pageAdapter: PdfPageAdapter
    private var pendingPdfUri: Uri? = null
    private var pendingPageCount: Int = 0
    private var pendingFileName: String? = null

    // Hai luồng đơn tách biệt: renderExecutor chuyên trách PdfRenderer (tránh xung đột đa luồng),
    // ioExecutor chuyên sao chép file khi Lưu hoặc Chia sẻ
    private val renderExecutor = Executors.newSingleThreadExecutor()
    private val ioExecutor = Executors.newSingleThreadExecutor()

    private var pdfPfd: ParcelFileDescriptor? = null
    private var pdfRenderer: PdfRenderer? = null
    private var zoomDialog: Dialog? = null

    @Volatile
    private var renderGeneration: Int = 0

    // Bộ nhớ đệm trang PDF (tính theo KB, giới hạn tối đa 48 MB để cuộn mượt không tràn RAM)
    private val pageCache: LruCache<String, Bitmap> by lazy {
        val maxCacheKb = ((Runtime.getRuntime().maxMemory() / 1024L) / 6L)
            .toInt()
            .coerceIn(8 * 1024, 48 * 1024)
        object : LruCache<String, Bitmap>(maxCacheKb) {
            override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount / 1024
        }
    }

    // Cấu hình ML Kit: chế độ FULL (cắt 4 góc, làm trắng nền, tẩy vết bẩn/ngón tay),
    // hỗ trợ nhập ảnh từ thư viện, quét nhiều trang (tối đa 100 trang/lần) và xuất trực tiếp PDF
    private val scannerOptions = GmsDocumentScannerOptions.Builder()
        .setGalleryImportAllowed(true)
        .setPageLimit(100)
        .setResultFormats(GmsDocumentScannerOptions.RESULT_FORMAT_PDF)
        .setScannerMode(GmsDocumentScannerOptions.SCANNER_MODE_FULL)
        .build()

    // 1. Nhận kết quả file PDF sau khi người dùng quét xong các trang trong ML Kit
    private val scannerLauncher = registerForActivityResult(
        ActivityResultContracts.StartIntentSenderForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            val scanResult = GmsDocumentScanningResult.fromActivityResultIntent(result.data)
            val pdf = scanResult?.pdf
            if (pdf != null) {
                pendingPdfUri = pdf.uri
                pendingPageCount = pdf.pageCount
                val timestamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.getDefault()).format(Date())
                pendingFileName = "TaiLieu_$timestamp.pdf"

                updateUiState("Đã quét xong $pendingPageCount trang. Vui lòng chọn nơi lưu hoặc xem trực tiếp.")
                openPdfForViewing(pdf.uri, statusLabel = "Đã quét xong")
                // Mở ngay hộp thoại hỏi vị trí lưu file PDF
                askSaveLocation()
            } else {
                Toast.makeText(this, "Không nhận được dữ liệu PDF từ trình quét.", Toast.LENGTH_SHORT).show()
            }
        }
    }

    // 2. Chọn mở một file PDF có sẵn trong bộ nhớ điện thoại
    private val openPdfLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { selectedUri ->
        if (selectedUri != null) {
            try {
                contentResolver.takePersistableUriPermission(
                    selectedUri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION
                )
            } catch (_: Exception) {
                // Một số nguồn dữ liệu không cấp quyền bền vững; vẫn đọc bình thường trong phiên hiện tại
            }
            openExternalPdf(selectedUri)
        }
    }

    // 3. Mở hộp thoại hệ thống để chọn thư mục lưu và đặt tên file PDF
    private val createPdfLauncher = registerForActivityResult(
        ActivityResultContracts.CreateDocument("application/pdf")
    ) { targetUri ->
        val sourceUri = pendingPdfUri
        if (targetUri != null && sourceUri != null) {
            copyPdfToDestination(sourceUri, targetUri)
        } else if (targetUri == null && sourceUri != null) {
            val fileName = getDefaultFileName()
            updateUiState("$fileName ($pendingPageCount trang). Cuộn để xem, chạm trang để phóng to.")
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        tvStatus = findViewById(R.id.tvStatus)
        tvEmptyHint = findViewById(R.id.tvEmptyHint)
        rvPdfPages = findViewById(R.id.rvPdfPages)
        btnScan = findViewById(R.id.btnScan)
        btnOpenPdf = findViewById(R.id.btnOpenPdf)
        btnSavePdf = findViewById(R.id.btnSavePdf)
        btnSharePdf = findViewById(R.id.btnSharePdf)

        val listTargetWidth = resources.displayMetrics.widthPixels.coerceIn(720, 1080)
        pageAdapter = PdfPageAdapter(
            getCachedBitmap = { key -> pageCache.get(key) },
            requestPageBitmap = { generation, pageIndex, callback ->
                renderPageAsync(
                    generation = generation,
                    pageIndex = pageIndex,
                    targetWidth = listTargetWidth,
                    useCache = true,
                    onRendered = callback
                )
            },
            onPageClick = { pageIndex -> showZoomDialog(pageIndex) }
        )

        rvPdfPages.layoutManager = LinearLayoutManager(this)
        rvPdfPages.adapter = pageAdapter

        if (savedInstanceState != null) {
            savedInstanceState.getString(KEY_PDF_URI)?.let { pendingPdfUri = Uri.parse(it) }
            pendingPageCount = savedInstanceState.getInt(KEY_PAGE_COUNT, 0)
            pendingFileName = savedInstanceState.getString(KEY_FILE_NAME)
            pendingPdfUri?.let { uri ->
                val name = getDefaultFileName()
                updateUiState("Đang mở: $name ($pendingPageCount trang). Chạm trang để phóng to.")
                openPdfForViewing(uri, statusLabel = name)
            }
        } else {
            // Kiểm tra xem ứng dụng có được mở trực tiếp từ file .pdf trong Quản lý tệp / Zalo hay không
            handleIncomingIntent(intent)
        }

        btnScan.setOnClickListener { startDocumentScanner() }
        btnOpenPdf.setOnClickListener { openPdfLauncher.launch(arrayOf("application/pdf")) }
        btnSavePdf.setOnClickListener { askSaveLocation() }
        btnSharePdf.setOnClickListener { sharePendingPdf() }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIncomingIntent(intent)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(KEY_PDF_URI, pendingPdfUri?.toString())
        outState.putInt(KEY_PAGE_COUNT, pendingPageCount)
        outState.putString(KEY_FILE_NAME, pendingFileName)
    }

    override fun onDestroy() {
        super.onDestroy()
        zoomDialog?.dismiss()
        zoomDialog = null
        renderGeneration++
        pageCache.evictAll()
        renderExecutor.execute { closePdfResourcesOnRenderThread() }
        renderExecutor.shutdown()
        ioExecutor.shutdown()
    }

    private fun handleIncomingIntent(incomingIntent: Intent?) {
        if (incomingIntent?.action == Intent.ACTION_VIEW) {
            val pdfUri = incomingIntent.data
            if (pdfUri != null) {
                openExternalPdf(pdfUri)
            }
        }
    }

    private fun openExternalPdf(pdfUri: Uri) {
        val displayName = resolveDisplayName(pdfUri)
        pendingPdfUri = pdfUri
        pendingFileName = displayName
        pendingPageCount = 0
        updateUiState("Đang mở file: $displayName...")
        openPdfForViewing(pdfUri, statusLabel = displayName)
    }

    private fun resolveDisplayName(uri: Uri): String {
        var rawName: String? = null
        try {
            contentResolver.query(
                uri,
                arrayOf(OpenableColumns.DISPLAY_NAME),
                null,
                null,
                null
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (idx >= 0) {
                        rawName = cursor.getString(idx)
                    }
                }
            }
        } catch (_: Exception) {
        }

        if (rawName.isNullOrBlank()) {
            rawName = uri.lastPathSegment?.substringAfterLast('/')
        }

        val sanitized = (rawName ?: "")
            .map { ch -> if (ch in "\\/:*?\"<>|") '_' else ch }
            .joinToString("")
            .replace("..", "_")
            .trim()

        if (sanitized.isBlank()) {
            val timestamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.getDefault()).format(Date())
            return "TaiLieu_$timestamp.pdf"
        }

        return if (sanitized.lowercase(Locale.ROOT).endsWith(".pdf")) {
            sanitized
        } else {
            "$sanitized.pdf"
        }
    }

    private fun updateUiState(statusMessage: String) {
        tvStatus.text = statusMessage
        val hasPdf = pendingPdfUri != null
        btnSavePdf.isEnabled = hasPdf
        btnSharePdf.isEnabled = hasPdf
    }

    private fun setActionButtonsEnabled(enabled: Boolean) {
        btnScan.isEnabled = enabled
        btnOpenPdf.isEnabled = enabled
        btnSavePdf.isEnabled = enabled && pendingPdfUri != null
        btnSharePdf.isEnabled = enabled && pendingPdfUri != null
    }

    private fun getDefaultFileName(): String {
        val existing = pendingFileName
        if (!existing.isNullOrBlank()) return existing
        val timestamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.getDefault()).format(Date())
        return "TaiLieu_$timestamp.pdf".also { pendingFileName = it }
    }

    private fun closePdfResourcesOnRenderThread() {
        try {
            pdfRenderer?.close()
        } catch (_: Exception) {
        }
        pdfRenderer = null
        try {
            pdfPfd?.close()
        } catch (_: Exception) {
        }
        pdfPfd = null
    }

    private fun openPdfForViewing(pdfUri: Uri, statusLabel: String) {
        zoomDialog?.dismiss()
        val generation = ++renderGeneration
        pageCache.evictAll()
        tvEmptyHint.visibility = View.GONE
        pageAdapter.setDocument(generation, 0)

        renderExecutor.execute {
            closePdfResourcesOnRenderThread()
            try {
                val pfd = contentResolver.openFileDescriptor(pdfUri, "r")
                    ?: throw IllegalStateException("Không thể truy cập tệp PDF này")
                val renderer = PdfRenderer(pfd)
                pdfPfd = pfd
                pdfRenderer = renderer
                val totalPages = renderer.pageCount

                runOnUiThread {
                    if (generation != renderGeneration || isFinishing || isDestroyed) return@runOnUiThread
                    pendingPageCount = totalPages
                    pageAdapter.setDocument(generation, totalPages)
                    rvPdfPages.scrollToPosition(0)
                    tvEmptyHint.visibility = if (totalPages > 0) View.GONE else View.VISIBLE
                    if (totalPages > 0) {
                        updateUiState("$statusLabel ($totalPages trang). Chạm trang bất kỳ để phóng to.")
                    } else {
                        tvEmptyHint.text = "File PDF này không có trang nào để hiển thị."
                        updateUiState("File PDF trống (0 trang).")
                    }
                }
            } catch (_: SecurityException) {
                runOnUiThread {
                    if (generation != renderGeneration || isFinishing || isDestroyed) return@runOnUiThread
                    tvEmptyHint.visibility = View.VISIBLE
                    tvEmptyHint.text = "Không thể mở file PDF này.\nFile có thể đang đặt mật khẩu bảo vệ hoặc chưa được cấp quyền đọc."
                    updateUiState("Không mở được file PDF (có mật khẩu hoặc thiếu quyền đọc).")
                }
            } catch (e: Exception) {
                runOnUiThread {
                    if (generation != renderGeneration || isFinishing || isDestroyed) return@runOnUiThread
                    tvEmptyHint.visibility = View.VISIBLE
                    tvEmptyHint.text = "Không thể đọc file PDF: ${e.message}"
                    updateUiState("Lỗi mở file PDF.")
                }
            }
        }
    }

    private fun renderPageAsync(
        generation: Int,
        pageIndex: Int,
        targetWidth: Int,
        useCache: Boolean,
        onRendered: (Bitmap?) -> Unit
    ) {
        val cacheKey = "$generation:$pageIndex"
        if (useCache) {
            pageCache.get(cacheKey)?.let { cached ->
                onRendered(cached)
                return
            }
        }

        renderExecutor.execute {
            if (generation != renderGeneration) return@execute
            val renderer = pdfRenderer
            if (renderer == null || pageIndex < 0 || pageIndex >= renderer.pageCount) {
                runOnUiThread {
                    if (generation == renderGeneration && !isFinishing && !isDestroyed) {
                        onRendered(null)
                    }
                }
                return@execute
            }

            val renderedBitmap = try {
                renderer.openPage(pageIndex).use { page ->
                    val safeWidth = targetWidth.coerceAtLeast(320)
                    val targetHeight = (page.height * (safeWidth.toFloat() / page.width))
                        .toInt()
                        .coerceAtLeast(1)
                    val bitmap = Bitmap.createBitmap(safeWidth, targetHeight, Bitmap.Config.ARGB_8888)
                    bitmap.eraseColor(Color.WHITE)
                    page.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                    bitmap
                }
            } catch (_: Exception) {
                null
            }

            if (renderedBitmap != null && useCache && generation == renderGeneration) {
                pageCache.put(cacheKey, renderedBitmap)
            }

            runOnUiThread {
                if (generation == renderGeneration && !isFinishing && !isDestroyed) {
                    onRendered(renderedBitmap)
                }
            }
        }
    }

    // Hiển thị hộp thoại toàn màn hình với ZoomableImageView và nút chuyển trang Trước / Sau
    private fun showZoomDialog(initialPageIndex: Int) {
        val totalPages = pageAdapter.itemCount
        if (totalPages <= 0) return

        zoomDialog?.dismiss()
        val dialog = Dialog(this, R.style.Theme_DocScanner_FullscreenDialog)
        dialog.setContentView(R.layout.dialog_zoom_page)
        dialog.window?.setLayout(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT
        )

        val btnPrev = dialog.findViewById<Button>(R.id.btnPrevPage)
        val btnNext = dialog.findViewById<Button>(R.id.btnNextPage)
        val btnClose = dialog.findViewById<Button>(R.id.btnCloseZoom)
        val tvTitle = dialog.findViewById<TextView>(R.id.tvZoomTitle)
        val zoomView = dialog.findViewById<ZoomableImageView>(R.id.zoomImageView)
        val pbLoading = dialog.findViewById<ProgressBar>(R.id.pbZoomLoading)

        val docGeneration = renderGeneration
        var currentIndex = initialPageIndex.coerceIn(0, totalPages - 1)
        var zoomRequestToken = 0
        val highResWidth = (resources.displayMetrics.widthPixels * 2).coerceIn(1400, 2000)

        fun loadZoomPage(index: Int) {
            currentIndex = index
            val token = ++zoomRequestToken
            tvTitle.text = "Trang ${index + 1} / $totalPages"
            btnPrev.isEnabled = index > 0
            btnNext.isEnabled = index < totalPages - 1
            pbLoading.visibility = View.VISIBLE
            zoomView.setImageBitmap(null)

            renderPageAsync(
                generation = docGeneration,
                pageIndex = index,
                targetWidth = highResWidth,
                useCache = false
            ) { bitmap ->
                if (dialog.isShowing && token == zoomRequestToken) {
                    pbLoading.visibility = View.GONE
                    if (bitmap != null) {
                        zoomView.setImageBitmap(bitmap)
                    } else {
                        Toast.makeText(this, "Không tải được trang ${index + 1}", Toast.LENGTH_SHORT).show()
                    }
                }
            }
        }

        btnPrev.setOnClickListener {
            if (currentIndex > 0) loadZoomPage(currentIndex - 1)
        }
        btnNext.setOnClickListener {
            if (currentIndex < totalPages - 1) loadZoomPage(currentIndex + 1)
        }
        btnClose.setOnClickListener { dialog.dismiss() }
        dialog.setOnDismissListener {
            zoomView.setImageBitmap(null)
            if (zoomDialog === dialog) zoomDialog = null
        }

        zoomDialog = dialog
        dialog.show()
        loadZoomPage(currentIndex)
    }

    private fun startDocumentScanner() {
        btnScan.isEnabled = false
        val scanner = GmsDocumentScanning.getClient(scannerOptions)
        scanner.getStartScanIntent(this)
            .addOnSuccessListener { intentSender ->
                btnScan.isEnabled = true
                scannerLauncher.launch(IntentSenderRequest.Builder(intentSender).build())
            }
            .addOnFailureListener { e ->
                btnScan.isEnabled = true
                Toast.makeText(
                    this,
                    "Không khởi chạy được trình quét ML Kit: ${e.message}",
                    Toast.LENGTH_LONG
                ).show()
            }
    }

    private fun askSaveLocation() {
        if (pendingPdfUri == null) return
        createPdfLauncher.launch(getDefaultFileName())
    }

    private fun copyPdfToDestination(sourceUri: Uri, targetUri: Uri) {
        setActionButtonsEnabled(false)
        tvStatus.text = "Đang lưu file PDF ($pendingPageCount trang)..."

        ioExecutor.execute {
            try {
                contentResolver.openInputStream(sourceUri)?.use { input ->
                    contentResolver.openOutputStream(targetUri)?.use { output ->
                        input.copyTo(output)
                    } ?: throw IllegalStateException("Không mở được vị trí ghi file")
                } ?: throw IllegalStateException("Không đọc được file PDF nguồn")

                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    setActionButtonsEnabled(true)
                    updateUiState("Đã lưu thành công ($pendingPageCount trang). Có thể xem lại hoặc Chia sẻ.")
                    Toast.makeText(this, "Đã lưu file PDF thành công!", Toast.LENGTH_LONG).show()
                }
            } catch (e: Exception) {
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    setActionButtonsEnabled(true)
                    updateUiState("Lỗi khi lưu file: ${e.message}")
                    Toast.makeText(this, "Lỗi lưu PDF: ${e.message}", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    // Sao chép bản đang mở sang thư mục FileProvider rồi mở bảng chia sẻ hệ thống (Zalo, Gmail, Telegram...)
    private fun sharePendingPdf() {
        val sourceUri = pendingPdfUri ?: return
        val fileName = getDefaultFileName()

        setActionButtonsEnabled(false)
        tvStatus.text = "Đang chuẩn bị file PDF để chia sẻ..."

        ioExecutor.execute {
            try {
                val shareDir = File(cacheDir, "shared_pdfs").apply { mkdirs() }
                shareDir.listFiles()?.forEach { oldFile ->
                    if (oldFile.name != fileName) {
                        oldFile.delete()
                    }
                }

                val shareFile = File(shareDir, fileName)
                contentResolver.openInputStream(sourceUri)?.use { input ->
                    shareFile.outputStream().use { output ->
                        input.copyTo(output)
                    }
                } ?: throw IllegalStateException("Không đọc được file PDF nguồn")

                val shareUri = FileProvider.getUriForFile(
                    this,
                    "$packageName.fileprovider",
                    shareFile
                )

                val shareIntent = Intent(Intent.ACTION_SEND).apply {
                    type = "application/pdf"
                    putExtra(Intent.EXTRA_STREAM, shareUri)
                    putExtra(Intent.EXTRA_SUBJECT, fileName)
                    clipData = ClipData.newRawUri(fileName, shareUri)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }

                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    setActionButtonsEnabled(true)
                    updateUiState("$fileName ($pendingPageCount trang). Chạm trang để phóng to.")
                    try {
                        startActivity(Intent.createChooser(shareIntent, "Chia sẻ file PDF qua..."))
                    } catch (e: Exception) {
                        Toast.makeText(
                            this,
                            "Không tìm thấy ứng dụng hỗ trợ chia sẻ PDF: ${e.message}",
                            Toast.LENGTH_LONG
                        ).show()
                    }
                }
            } catch (e: Exception) {
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    setActionButtonsEnabled(true)
                    updateUiState("Lỗi chuẩn bị chia sẻ: ${e.message}")
                    Toast.makeText(this, "Lỗi chia sẻ PDF: ${e.message}", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    companion object {
        private const val KEY_PDF_URI = "pending_pdf_uri"
        private const val KEY_PAGE_COUNT = "pending_pdf_page_count"
        private const val KEY_FILE_NAME = "pending_pdf_file_name"
    }
}

private class PdfPageAdapter(
    private val getCachedBitmap: (String) -> Bitmap?,
    private val requestPageBitmap: (Int, Int, (Bitmap?) -> Unit) -> Unit,
    private val onPageClick: (Int) -> Unit
) : RecyclerView.Adapter<PdfPageAdapter.PageViewHolder>() {

    private var documentGeneration: Int = 0
    private var totalPages: Int = 0

    class PageViewHolder(view: View) : RecyclerView.ViewHolder(view) {
        val tvPageLabel: TextView = view.findViewById(R.id.tvPageLabel)
        val ivPageImage: ImageView = view.findViewById(R.id.ivPageImage)
        val pbPageLoading: ProgressBar = view.findViewById(R.id.pbPageLoading)
        var boundKey: String = ""
    }

    fun setDocument(generation: Int, pageCount: Int) {
        documentGeneration = generation
        totalPages = pageCount
        notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): PageViewHolder {
        val view = LayoutInflater.from(parent.context)
            .inflate(R.layout.item_pdf_page, parent, false)
        return PageViewHolder(view)
    }

    override fun onBindViewHolder(holder: PageViewHolder, position: Int) {
        val gen = documentGeneration
        val key = "$gen:$position"
        holder.boundKey = key
        holder.tvPageLabel.text = "Trang ${position + 1} / $totalPages  •  Chạm để phóng to"

        holder.itemView.setOnClickListener {
            val currentPos = holder.bindingAdapterPosition
            if (currentPos != RecyclerView.NO_POSITION) {
                onPageClick(currentPos)
            }
        }

        val cached = getCachedBitmap(key)
        if (cached != null) {
            holder.pbPageLoading.visibility = View.GONE
            holder.ivPageImage.setImageBitmap(cached)
        } else {
            holder.ivPageImage.setImageBitmap(null)
            holder.pbPageLoading.visibility = View.VISIBLE
            requestPageBitmap(gen, position) { bitmap ->
                if (holder.boundKey == key) {
                    holder.pbPageLoading.visibility = View.GONE
                    if (bitmap != null) {
                        holder.ivPageImage.setImageBitmap(bitmap)
                    }
                }
            }
        }
    }

    override fun getItemCount(): Int = totalPages
}
