package ru.govorun.intercom

// Android 16 only uses Nearby Wi-Fi Devices when its optional LAN protection is enabled.
internal fun localNetworkPermission(api:Int):String?=when {
    api>=37->android.Manifest.permission.ACCESS_LOCAL_NETWORK
    api==36->android.Manifest.permission.NEARBY_WIFI_DEVICES
    else->null
}

internal fun mayOpenLan(api:Int,granted:Boolean)=api<37 || granted
