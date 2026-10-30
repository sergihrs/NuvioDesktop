package com.nuvio.app.core.network

/** True only when the OS reports no network link that could reach the internet; false where it cannot tell. */
internal expect fun isNetworkLinkDown(): Boolean
