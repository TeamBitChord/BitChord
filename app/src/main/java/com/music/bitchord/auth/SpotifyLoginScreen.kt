/*
 * Copyright (C) 2026 BitChord Project
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
package com.music.bitchord.auth

import android.content.MutableContextWrapper
import android.view.ViewGroup
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.myspoti.host.android.MyspotiRuntime

/**
 * Hosts `:host-android`'s Web Player WebView when Spotify login is needed.
 * One shared session for playback, library, Canvas, and Soloist.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SpotifyLoginScreen(
    onSignedIn: () -> Unit = {},
    onBack: () -> Unit = {},
    modifier: Modifier = Modifier,
    onConnected: ((String) -> Unit)? = null,
) {
    val context = LocalContext.current
    MyspotiRuntime.start(context.applicationContext)
    val loginRequired by MyspotiRuntime.loginRequired.collectAsStateWithLifecycle()
    val ready by MyspotiRuntime.spotify.ready.collectAsStateWithLifecycle()

    LaunchedEffect(ready, loginRequired) {
        if (ready && !loginRequired) {
            onConnected?.invoke("")
            onSignedIn()
        }
    }

    DisposableEffect(Unit) {
        MyspotiRuntime.host.setUseful(true)
        MyspotiRuntime.host.load()
        onDispose {
            MyspotiRuntime.host.setUseful(false)
        }
    }

    Column(modifier = modifier.fillMaxSize()) {
        TopAppBar(
            title = { Text("Sign in to Spotify") },
            navigationIcon = {
                IconButton(onClick = onBack) {
                    Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = "Back")
                }
            },
        )
        AndroidView(
            factory = { ctx ->
                val webView = MyspotiRuntime.host.view
                (webView.parent as? ViewGroup)?.removeView(webView)
                (webView.context as? MutableContextWrapper)?.baseContext = ctx
                webView
            },
            onRelease = { webView ->
                (webView.parent as? ViewGroup)?.removeView(webView)
                (webView.context as? MutableContextWrapper)?.baseContext = context.applicationContext
            },
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f),
        )
    }
}

fun clearSpotifyWebSession() {
    runCatching {
        android.webkit.CookieManager.getInstance().apply {
            removeAllCookies(null)
            flush()
        }
    }
}
