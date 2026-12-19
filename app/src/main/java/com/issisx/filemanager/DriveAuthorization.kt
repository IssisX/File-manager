package com.issisx.filemanager

import android.widget.Toast
import com.issisx.filemanager.RecoveryActivity.TaskLane

internal fun RecoveryActivity.driveAuthRequest() = com.google.android.gms.auth.api.identity.AuthorizationRequest.builder()
    .setRequestedScopes(listOf(com.google.android.gms.common.api.Scope(DriveOffload.SCOPE)))
    .build()

internal fun RecoveryActivity.describeAuthFailure(error: Exception): String {
    val api = error as? com.google.android.gms.common.api.ApiException
    return when (api?.statusCode) {
        com.google.android.gms.common.api.CommonStatusCodes.DEVELOPER_ERROR ->
            "Google Drive sign-in needs app OAuth registration in Google Cloud Console."
        com.google.android.gms.common.api.CommonStatusCodes.NETWORK_ERROR ->
            "Could not connect to Google Drive. Check your internet connection."
        com.google.android.gms.common.api.CommonStatusCodes.SIGN_IN_REQUIRED ->
            "Sign in to a Google account on this device first."
        com.google.android.gms.common.api.CommonStatusCodes.CANCELED ->
            "Google Drive sign-in cancelled."
        com.google.android.gms.common.api.CommonStatusCodes.SERVICE_DISABLED,
        com.google.android.gms.common.api.CommonStatusCodes.SERVICE_VERSION_UPDATE_REQUIRED ->
            "Google Play Services needs to be enabled or updated."
        else -> "Could not connect to Google Drive. Try again."
    }
}

internal fun RecoveryActivity.handleDriveError(e: Exception) {
    val plain = e.message ?: "Could not complete Google Drive request."
    setStatus(plain)
    val de = e as? DriveOffload.DriveException
    val api = e as? com.google.android.gms.common.api.ApiException
    val sha1 = StorageToolkit.apkSigningSha1(this)
    if (de != null && (de.isApiNotEnabled || de.kind == DriveOffload.ErrorKind.PERMISSION_DENIED)) {
        val headline = if (de.isApiNotEnabled) "Google Drive API needs to be enabled" else "Google Drive declined access"
        val tech = buildString {
            if (de.technicalDetail.isNotBlank()) append(de.technicalDetail).append('\n')
            append("Package: ").append(packageName)
            if (sha1 != null) append("\nSigning SHA-1: ").append(sha1)
        }
        DriveFlowUi.showDriveSetupErrorDialog(
            activity = this,
            headline = headline,
            plainMessage = plain,
            technicalDetails = tech,
            activationUrl = de.activationUrl ?: "https://console.cloud.google.com/apis/library/drive.googleapis.com"
        )
    } else if (api?.statusCode == com.google.android.gms.common.api.CommonStatusCodes.DEVELOPER_ERROR) {
        val tech = buildString {
            append("Google Play Services status: DEVELOPER_ERROR (${api.statusCode})\n")
            append("Package: ").append(packageName)
            if (sha1 != null) append("\nSigning SHA-1: ").append(sha1)
        }
        DriveFlowUi.showDriveSetupErrorDialog(
            activity = this,
            headline = "App OAuth client not registered",
            plainMessage = "This build's package name and signing certificate need to be registered on an Android OAuth Client in Google Cloud Console.",
            technicalDetails = tech
        )
    } else {
        val tech = de?.technicalDetail?.takeIf { it.isNotBlank() }
            ?: api?.let { "Google Play Services status code: ${it.statusCode}" }
        UiKit.showPlainDialog(
            context = this,
            title = "Google Drive",
            summary = plain,
            details = tech,
            positiveLabel = "OK"
        )
    }
}

internal fun RecoveryActivity.refreshDriveTokenSync(): String? {
    return try {
        val result = com.google.android.gms.tasks.Tasks.await(
            com.google.android.gms.auth.api.identity.Identity.getAuthorizationClient(this).authorize(driveAuthRequest()),
            20,
            java.util.concurrent.TimeUnit.SECONDS
        )
        if (result.hasResolution()) null
        else result.accessToken?.takeIf { it.isNotBlank() && (result.grantedScopes.isEmpty() || DriveOffload.SCOPE in result.grantedScopes) }
    } catch (_: Exception) {
        null
    }
}

internal fun RecoveryActivity.driveAuthorize(next: (String) -> Unit) {
    if (!allowed()) return
    if (laneBusy(TaskLane.MUTATION)) {
        setStatus("Wait for the current file operation to finish first")
        Toast.makeText(this, "Please wait for the current file operation to finish", Toast.LENGTH_SHORT).show()
        return
    }
    if (driveContinuation != null) {
        setStatus("Connecting to Google Drive…")
        return
    }
    driveAuthOverrideForTest?.let { override ->
        driveContinuation = next
        setStatus("Connecting to Google Drive…")
        override { token -> acceptDrive(token) }
        return
    }
    driveContinuation = next
    setStatus("Connecting to Google Drive…")
    try {
        com.google.android.gms.auth.api.identity.Identity.getAuthorizationClient(this)
            .authorize(driveAuthRequest())
            .addOnSuccessListener(this) { result ->
                if (result.hasResolution()) {
                    val sender = result.pendingIntent?.intentSender
                    if (sender == null) {
                        driveContinuation = null
                        setStatus("Could not open Google sign-in")
                    } else {
                        try {
                            startIntentSenderForResult(sender, 971, null, 0, 0, 0)
                        } catch (e: Exception) {
                            driveContinuation = null
                            setStatus("Could not open Google sign-in: ${e.message ?: e.javaClass.simpleName}")
                        }
                    }
                } else {
                    acceptDrive(result.accessToken, result.grantedScopes)
                }
            }
            .addOnFailureListener(this) { e ->
                driveContinuation = null
                setStatus(describeAuthFailure(e))
                if (e is com.google.android.gms.common.api.ApiException &&
                    e.statusCode == com.google.android.gms.common.api.CommonStatusCodes.DEVELOPER_ERROR
                ) {
                    handleDriveError(e)
                }
            }
    } catch (e: Exception) {
        driveContinuation = null
        setStatus("Google Drive sign-in unavailable: ${e.message ?: e.javaClass.simpleName}")
    }
}

internal fun RecoveryActivity.acceptDrive(token: String?, grantedScopes: List<String> = emptyList()) {
    val next = driveContinuation
    driveContinuation = null
    if (token.isNullOrBlank() || next == null) {
        setStatus("Google Drive sign-in cancelled")
        return
    }
    if (grantedScopes.isNotEmpty() && DriveOffload.SCOPE !in grantedScopes) {
        setStatus("Google Drive file access was not granted")
        return
    }
    next(token)
}
