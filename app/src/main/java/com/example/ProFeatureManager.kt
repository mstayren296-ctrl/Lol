package com.example

/**
 * Central Pro Feature Manager.
 * By default, all developer diagnostics, API Replay, and export features are unlocked (`isProUser = true`).
 * You can toggle this flag or integrate Google Play Billing here later if needed.
 */
object ProFeatureManager {

    @Volatile
    var isProUser: Boolean = true

    fun canUseApiReplay(): Boolean = isProUser

    fun canUseCertificateTools(): Boolean = isProUser

    fun canExportDiagnosticReports(): Boolean = isProUser
}
