package com.andrerinas.openheadunit

/**
 * Thin BuildConfig bridge so upstream open-headunit protocol engines share
 * this app's real generated BuildConfig (com.custom.autolink / versionName).
 */
object BuildConfig {
    val DEBUG: Boolean get() = com.example.BuildConfig.DEBUG
    val APPLICATION_ID: String get() = com.example.BuildConfig.APPLICATION_ID
    val VERSION_CODE: Int get() = com.example.BuildConfig.VERSION_CODE
    val VERSION_NAME: String get() = com.example.BuildConfig.VERSION_NAME
}
