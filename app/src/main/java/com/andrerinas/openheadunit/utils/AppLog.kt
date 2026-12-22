package com.andrerinas.openheadunit.utils

import android.util.Log
import com.example.BuildConfig

/**
 * Lightweight logger for open-headunit protocol engines.
 * Hot debug logs stay silent on Topway TS7 unless ENABLE_HOT_LOGS is enabled.
 */
object AppLog {
    private const val TAG = "CarPlayTS7"

    @JvmStatic
    fun d(msg: String) {
        if (BuildConfig.DEBUG && BuildConfig.ENABLE_HOT_LOGS) Log.d(TAG, msg)
    }

    @JvmStatic
    fun d(tag: String, msg: String) {
        if (BuildConfig.DEBUG && BuildConfig.ENABLE_HOT_LOGS) Log.d(tag, msg)
    }

    @JvmStatic
    fun i(msg: String) {
        Log.i(TAG, msg)
    }

    @JvmStatic
    fun i(tag: String, msg: String) {
        Log.i(tag, msg)
    }

    @JvmStatic
    fun w(msg: String) {
        Log.w(TAG, msg)
    }

    @JvmStatic
    fun w(tag: String, msg: String) {
        Log.w(tag, msg)
    }

    @JvmStatic
    fun w(msg: String, tr: Throwable?) {
        Log.w(TAG, msg, tr)
    }

    @JvmStatic
    fun e(msg: String) {
        Log.e(TAG, msg)
    }

    @JvmStatic
    fun e(msg: String, tr: Throwable?) {
        Log.e(TAG, msg, tr)
    }

    @JvmStatic
    fun e(tag: String, msg: String, tr: Throwable?) {
        Log.e(tag, msg, tr)
    }
}
