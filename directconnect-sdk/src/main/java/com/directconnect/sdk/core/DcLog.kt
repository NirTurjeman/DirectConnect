package com.directconnect.sdk.core

import android.util.Log

internal object DcLog {
    private const val TAG = "DirectConnect"

    fun i(message: String) {
        Log.i(TAG, message)
    }

    fun e(message: String, error: Throwable? = null) {
        if (error == null) {
            Log.e(TAG, message)
        } else {
            Log.e(TAG, message, error)
        }
    }
}
