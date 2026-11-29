package dev.steamshelf.ui.settings

import android.annotation.SuppressLint
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import dev.steamshelf.R
import dev.steamshelf.data.steam.SteamApi
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json

private const val STORE_LOGIN_URL = "https://store.steampowered.com/login/?redir=pointssummary%2Fajaxgetasyncconfig"

/**
 * Signs in on Steam's own store page and reads the short-lived `webapi_token` Steam Family needs. The
 * password goes straight to Steam; the app only reads the token page once you're signed in, and the
 * WebView keeps Steam's session cookie so the next refresh usually needs no sign-in at all.
 */
@OptIn(ExperimentalMaterial3Api::class)
@SuppressLint("SetJavaScriptEnabled")
@Composable
fun SteamFamilyLoginDialog(onToken: (String) -> Unit, onDismiss: () -> Unit) {
    val latestOnToken by rememberUpdatedState(onToken)
    var progress by remember { mutableIntStateOf(0) }
    var delivered by remember { mutableIntStateOf(0) }

    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.fillMaxSize()) {
            Column(Modifier.fillMaxSize()) {
                TopAppBar(
                    title = { Text(stringResource(R.string.family_sign_in_title)) },
                    navigationIcon = {
                        IconButton(onClick = onDismiss) { Icon(Icons.Default.Close, contentDescription = stringResource(R.string.close)) }
                    },
                )
                Text(
                    stringResource(R.string.family_sign_in_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                )
                if (progress in 1..99) {
                    LinearProgressIndicator(progress = { progress / 100f }, modifier = Modifier.fillMaxWidth())
                }
                AndroidView(
                    modifier = Modifier.fillMaxSize(),
                    factory = { context ->
                        WebView(context).apply {
                            settings.javaScriptEnabled = true
                            settings.domStorageEnabled = true
                            CookieManager.getInstance().setAcceptCookie(true)
                            webChromeClient = object : WebChromeClient() {
                                override fun onProgressChanged(view: WebView, newProgress: Int) {
                                    progress = newProgress
                                }
                            }
                            webViewClient = object : WebViewClient() {
                                private var sentToLogin = false

                                override fun onPageFinished(view: WebView, url: String?) {
                                    if (delivered > 0 || url == null) return
                                    when {
                                        url.startsWith(SteamApi.STORE_TOKEN_URL) -> view.evaluateJavascript(
                                            "document.body ? document.body.innerText : ''",
                                        ) { raw ->
                                            val text = runCatching { Json.decodeFromString(String.serializer(), raw) }.getOrNull()
                                            val token = text?.let(SteamApi::parseStoreToken)
                                            when {
                                                token != null -> if (delivered++ == 0) latestOnToken(token)
                                                !sentToLogin -> {
                                                    sentToLogin = true
                                                    view.loadUrl(STORE_LOGIN_URL)
                                                }
                                            }
                                        }
                                        // Signed in but Steam sent us somewhere else: ask for the token again.
                                        sentToLogin && url.startsWith("https://store.steampowered.com") &&
                                            "/login" !in url && hasStoreSession() -> view.loadUrl(SteamApi.STORE_TOKEN_URL)
                                    }
                                }
                            }
                            loadUrl(SteamApi.STORE_TOKEN_URL)
                        }
                    },
                    onRelease = { webView ->
                        webView.stopLoading()
                        webView.destroy()
                    },
                )
            }
        }
    }
}

private fun hasStoreSession(): Boolean =
    CookieManager.getInstance().getCookie("https://store.steampowered.com")?.contains("steamLoginSecure=") == true
