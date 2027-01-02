/*
 * Copyright (C) 2026 BitChord Project
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
package com.music.bitchord.auth

import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.myspoti.host.android.LoginLoad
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
    val loginLoad by MyspotiRuntime.host.loginLoad.collectAsStateWithLifecycle()
    val ready by MyspotiRuntime.spotify.ready.collectAsStateWithLifecycle()
    val container = remember(context) {
        FrameLayout(context).apply {
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
        }
    }

    LaunchedEffect(ready, loginRequired) {
        if (ready && !loginRequired) {
            onConnected?.invoke("")
            onSignedIn()
        }
    }

    DisposableEffect(container) {
        MyspotiRuntime.host.setUseful(true)
        MyspotiRuntime.host.attach(container, visible = true)
        if (!ready || loginRequired) {
            MyspotiRuntime.host.openLogin()
        }
        onDispose {
            MyspotiRuntime.host.detach(container)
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
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f),
        ) {
            AndroidView(
                factory = { container },
                modifier = Modifier.fillMaxSize(),
            )
            when (loginLoad) {
                LoginLoad.LOADING -> {
                    CircularProgressIndicator(modifier = Modifier.align(Alignment.Center))
                }
                LoginLoad.FAILED -> {
                    Column(
                        modifier = Modifier
                            .align(Alignment.Center)
                            .padding(24.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        Text(
                            text = "Could not load Spotify sign-in",
                            style = MaterialTheme.typography.titleMedium,
                        )
                        Spacer(Modifier.height(12.dp))
                        Button(onClick = { MyspotiRuntime.host.retryLogin() }) {
                            Text("Retry")
                        }
                    }
                }
                LoginLoad.NONE, LoginLoad.SHOWN -> Unit
            }
        }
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
