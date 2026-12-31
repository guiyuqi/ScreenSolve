package com.fragranstea.screensolve.ui

import androidx.annotation.StringRes
import com.fragranstea.screensolve.R
import com.fragranstea.screensolve.recognize.SolveError

/** 悬浮卡片和历史会话使用同一套可操作的提示。 */
@StringRes
fun SolveError.messageRes(): Int = when (this) {
    SolveError.NO_API_KEY -> R.string.error_no_api_key
    SolveError.INVALID_KEY -> R.string.error_invalid_key
    SolveError.NO_BALANCE -> R.string.error_no_balance
    SolveError.RATE_LIMIT -> R.string.error_rate_limit
    SolveError.NETWORK -> R.string.error_network
    SolveError.TIMEOUT -> R.string.error_timeout
    SolveError.EMPTY_RESPONSE -> R.string.error_empty_response
    SolveError.BAD_RESPONSE -> R.string.error_bad_response
    SolveError.REQUEST_TOO_LARGE -> R.string.error_request_too_large
    SolveError.UNKNOWN -> R.string.error_unknown
    SolveError.OCR_EMPTY -> R.string.error_ocr_empty
    SolveError.CHANNEL_CHANGED -> R.string.error_channel_changed
}
