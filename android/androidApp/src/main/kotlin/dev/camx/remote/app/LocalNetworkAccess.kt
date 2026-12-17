package dev.camx.remote.app

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build

/**
 * Runtime permission (NEARBY_DEVICES group) that Android 17 requires before an app targeting API 37
 * may open TCP connections to, or receive UDP broadcasts from, the local network. Without it every
 * camera request times out and discovery hears nothing. Spelled out because the SDK constant is API 37+.
 */
internal const val ACCESS_LOCAL_NETWORK_PERMISSION = "android.permission.ACCESS_LOCAL_NETWORK"

internal const val LOCAL_NETWORK_PERMISSION_MIN_SDK = 37

internal const val MSG_LOCAL_NETWORK_BLOCKED =
    "Allow Nearby devices access in Settings so CAMX Remote can find and control cameras on this Wi-Fi."

internal fun isLocalNetworkPermissionRequired(sdkInt: Int): Boolean = sdkInt >= LOCAL_NETWORK_PERMISSION_MIN_SDK

internal fun Context.hasLocalNetworkAccess(sdkInt: Int = Build.VERSION.SDK_INT): Boolean =
    !isLocalNetworkPermissionRequired(sdkInt) ||
        checkSelfPermission(ACCESS_LOCAL_NETWORK_PERMISSION) == PackageManager.PERMISSION_GRANTED
