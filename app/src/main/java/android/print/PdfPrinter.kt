package android.print

import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import java.io.File

/**
 * يكتب ما يعرضه WebView إلى ملف PDF حقيقي (نص قابل للبحث والنسخ).
 * موجود في حزمة android.print لأن دوال الاستدعاء فيها غير عامة.
 */
class PdfPrinter(private val attrs: PrintAttributes) {
    fun print(adapter: PrintDocumentAdapter, file: File, done: (Boolean, String?) -> Unit) {
        adapter.onStart()
        adapter.onLayout(null, attrs, CancellationSignal(), object : PrintDocumentAdapter.LayoutResultCallback() {
            override fun onLayoutFinished(info: PrintDocumentInfo?, changed: Boolean) {
                val pfd = ParcelFileDescriptor.open(file,
                    ParcelFileDescriptor.MODE_READ_WRITE or ParcelFileDescriptor.MODE_CREATE or ParcelFileDescriptor.MODE_TRUNCATE)
                adapter.onWrite(arrayOf(PageRange.ALL_PAGES), pfd, CancellationSignal(), object : PrintDocumentAdapter.WriteResultCallback() {
                    override fun onWriteFinished(pages: Array<out PageRange>?) {
                        pfd.close(); adapter.onFinish(); done(true, null)
                    }
                    override fun onWriteFailed(error: CharSequence?) {
                        pfd.close(); adapter.onFinish(); done(false, error?.toString())
                    }
                    override fun onWriteCancelled() { pfd.close(); adapter.onFinish(); done(false, "cancelled") }
                })
            }
            override fun onLayoutFailed(error: CharSequence?) { adapter.onFinish(); done(false, error?.toString()) }
            override fun onLayoutCancelled() { adapter.onFinish(); done(false, "cancelled") }
        }, null)
    }
}
