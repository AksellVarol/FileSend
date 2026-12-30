package com.aksell.filesend

/**
 * In-memory UI state shared between UploadService (writer) and MainActivity (reader).
 * Process death during an upload loses the upload itself; history on disk survives.
 */
object UiState {
    /** 1 = انتخاب فایل, 2 = آپلود, 3 = لینک آماده */
    @Volatile var step: Int = 1
    @Volatile var percent: Int = 0
    @Volatile var speedBps: Double = 0.0
    @Volatile var etaSec: Long = -1
    @Volatile var fileName: String = ""
    @Volatile var fileSize: Long = -1
    @Volatile var resultId: String? = null
    @Volatile var error: String? = null
    @Volatile var busy: Boolean = false

    /** Live Persian status line of the upload start sequence / progress. */
    @Volatile var status: String = ""

    /** Engine owning the hidden-but-attached Picofile WebView; set by UploadService. */
    @Volatile var engine: PicoEngine? = null

    @Volatile var listener: (() -> Unit)? = null

    fun notifyChanged() {
        listener?.invoke()
    }

    fun resetToPick() {
        step = 1
        percent = 0
        status = ""
        speedBps = 0.0
        etaSec = -1
        busy = false
        notifyChanged()
    }
}
