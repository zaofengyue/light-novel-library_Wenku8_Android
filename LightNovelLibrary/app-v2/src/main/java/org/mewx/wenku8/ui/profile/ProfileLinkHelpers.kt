package org.mewx.wenku8.ui.profile

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.widget.Toast
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import org.mewx.wenku8.BuildConfig
import org.mewx.wenku8.R

@Composable
internal fun distributionChannelLabel(
    isPlayStoreChannel: Boolean = BuildConfig.DISTRIBUTION_CHANNEL == "playstore",
): String = stringResource(
    if (isPlayStoreChannel) {
        R.string.distribution_channel_playstore
    } else {
        R.string.distribution_channel_direct
    },
)

internal fun openSafeBrowserUrl(context: Context, rawUrl: String) {
    val trimmed = rawUrl.trim()
    if (!trimmed.startsWith("https://", ignoreCase = true) &&
        !trimmed.startsWith("http://", ignoreCase = true)
    ) {
        return
    }
    runCatching {
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(trimmed)).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(intent)
    }
}

internal const val GITHUB_ISSUES_URL =
    "https://github.com/MewX/light-novel-library_Wenku8_Android/issues"
internal const val PRIVACY_POLICY_URL = "https://wenku8.app/privacy/"
internal const val FEEDBACK_EMAIL_ADDRESS = "wenku8@mewx.org"

internal fun formatDeviceModel(): String = formatDeviceModel(
    manufacturer = Build.MANUFACTURER.orEmpty(),
    model = Build.MODEL.orEmpty(),
    device = Build.DEVICE.orEmpty(),
)

internal fun formatDeviceModel(
    manufacturer: String,
    model: String,
    device: String = "",
): String {
    val cleanManufacturer = manufacturer.trim()
    val cleanModel = model.trim()
    val cleanDevice = device.trim().takeUnless {
        it.isEmpty() ||
            it.equals("unknown", ignoreCase = true) ||
            it.equals("generic", ignoreCase = true)
    }
    return when {
        cleanManufacturer.isEmpty() -> cleanModel.ifEmpty { cleanDevice ?: "Unknown" }
        cleanModel.isEmpty() || cleanModel.equals(cleanManufacturer, ignoreCase = true) -> {
            if (cleanDevice != null && !cleanDevice.equals(cleanManufacturer, ignoreCase = true)) {
                "$cleanManufacturer ($cleanDevice)"
            } else {
                cleanManufacturer
            }
        }
        cleanModel.startsWith(cleanManufacturer, ignoreCase = true) -> cleanModel
        else -> "$cleanManufacturer $cleanModel"
    }
}

internal fun buildFeedbackEmailIntent(
    address: String = FEEDBACK_EMAIL_ADDRESS,
    subject: String,
    body: String,
): Intent {
    val cleanAddress = address.trim()
    val sanitizedSubject = subject
        .replace("\r\n", " ")
        .replace('\r', ' ')
        .replace('\n', ' ')
        .trim()
    val normalizedBodyLf = body
        .replace("\r\n", "\n")
        .replace('\r', '\n')
    val mailtoBodyCrlf = normalizedBodyLf.replace("\n", "\r\n")
    val mailtoUri = Uri.parse(
        "mailto:$cleanAddress?subject=${Uri.encode(sanitizedSubject)}&body=${Uri.encode(mailtoBodyCrlf)}",
    )
    return Intent(Intent.ACTION_SENDTO, mailtoUri).apply {
        putExtra(Intent.EXTRA_SUBJECT, sanitizedSubject)
        putExtra(Intent.EXTRA_TEXT, normalizedBodyLf)
        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }
}

internal fun openFeedbackEmail(
    context: Context,
    subject: String,
    body: String,
    address: String = FEEDBACK_EMAIL_ADDRESS,
): Boolean {
    val intent = buildFeedbackEmailIntent(
        address = address,
        subject = subject,
        body = body,
    )
    val launched = runCatching {
        context.startActivity(intent)
        true
    }.getOrDefault(false)
    if (!launched) {
        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        clipboard?.setPrimaryClip(ClipData.newPlainText("email", address))
        Toast.makeText(
            context,
            context.getString(R.string.profile_feedback_email_fallback_toast, address),
            Toast.LENGTH_SHORT,
        ).show()
    }
    return launched
}
