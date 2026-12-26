package com.omarsalama58.snapdoc.scan

import android.app.Activity
import android.content.Context
import android.net.Uri
import com.google.android.gms.common.ConnectionResult
import com.google.android.gms.common.GoogleApiAvailability
import com.google.mlkit.vision.documentscanner.GmsDocumentScannerOptions
import com.google.mlkit.vision.documentscanner.GmsDocumentScanning
import com.google.mlkit.vision.documentscanner.GmsDocumentScanningResult

/**
 * Wrapper around Google ML Kit Document Scanner (free, on-device, powered by Google Play Services).
 * Provides CamScanner-grade live boundary detection, auto-capture, perspective correction,
 * and shadow/stain/finger removal without adding large ML models to the APK.
 */
object MlKitScanner {

    fun isPlayServicesAvailable(ctx: Context): Boolean {
        return try {
            GoogleApiAvailability.getInstance()
                .isGooglePlayServicesAvailable(ctx) == ConnectionResult.SUCCESS
        } catch (e: Throwable) {
            false
        }
    }

    fun start(
        activity: Activity,
        pageLimit: Int = 50,
        allowGalleryImport: Boolean = true,
        onIntentSender: (android.content.IntentSender) -> Unit,
        onUnavailable: (String) -> Unit
    ) {
        if (!isPlayServicesAvailable(activity)) {
            onUnavailable("Google Play Services unavailable — using built-in scanner")
            return
        }
        try {
            val options = GmsDocumentScannerOptions.Builder()
                .setGalleryImportAllowed(allowGalleryImport)
                .setPageLimit(pageLimit.coerceIn(1, 100))
                .setResultFormats(GmsDocumentScannerOptions.RESULT_FORMAT_JPEG)
                .setScannerMode(GmsDocumentScannerOptions.SCANNER_MODE_FULL)
                .build()
            val scanner = GmsDocumentScanning.getClient(options)
            scanner.getStartScanIntent(activity)
                .addOnSuccessListener { intentSender -> onIntentSender(intentSender) }
                .addOnFailureListener { err ->
                    onUnavailable(err.localizedMessage ?: "Smart scanner unavailable — using built-in scanner")
                }
        } catch (e: Throwable) {
            onUnavailable(e.localizedMessage ?: "Smart scanner unavailable — using built-in scanner")
        }
    }

    fun extractImageUris(resultData: android.content.Intent?): List<Uri> {
        if (resultData == null) return emptyList()
        return try {
            val res = GmsDocumentScanningResult.fromActivityResultIntent(resultData) ?: return emptyList()
            res.pages?.map { it.imageUri }.orEmpty()
        } catch (e: Throwable) {
            emptyList()
        }
    }
}
