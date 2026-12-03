package com.example.momento.ui.components

import android.content.Context
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import com.example.momento.R
import java.io.File
import java.net.URI
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

@Composable
fun MomentoAvatar(
    imageUrl: String?,
    contentDescription: String?,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val placeholder = painterResource(R.drawable.ic_avatar_placeholder)
    val safeModel = remember(imageUrl, context) { safeAvatarModel(imageUrl, context) }

    AsyncImage(
        model = safeModel,
        contentDescription = contentDescription,
        modifier = modifier
            .size(32.dp)
            .clip(CircleShape)
            .background(MaterialTheme.colorScheme.surfaceContainer),
        placeholder = placeholder,
        error = placeholder,
        fallback = placeholder,
        contentScale = ContentScale.Crop,
    )
}

private fun safeAvatarModel(rawUrl: String?, context: Context): String? {
    val trimmed = rawUrl?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    val httpUrl = trimmed.toHttpUrlOrNull()
    if (httpUrl != null) {
        if (!httpUrl.isHttps) return null
        val host = httpUrl.host.lowercase()
        val trusted = host == "res.cloudinary.com" ||
            host == "googleusercontent.com" ||
            host.endsWith(".googleusercontent.com")
        return if (trusted) trimmed else null
    }
    if (trimmed.startsWith("file:", ignoreCase = true)) {
        return runCatching {
            val uri = URI(trimmed)
            if (!uri.scheme.equals("file", ignoreCase = true)) return null
            val file = File(uri).canonicalFile
            val draftsDir = File(context.cacheDir, "avatar_drafts").canonicalFile
            if (file.parentFile == draftsDir && file.isFile) trimmed else null
        }.getOrNull()
    }
    return null
}
