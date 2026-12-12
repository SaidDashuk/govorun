package ru.govorun.intercom

import android.Manifest
import android.app.ActivityManager
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.TextButton
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import androidx.core.net.toUri
import kotlinx.coroutines.delay

internal fun wifiConnected(context:Context):Boolean {
    val cm=context.getSystemService(ConnectivityManager::class.java)
    return cm.allNetworks.any {
        val caps=cm.getNetworkCapabilities(it)
        caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)==true && !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
    }
}
internal fun vpnOnDefaultRoute(context:Context):Boolean {
    val manager=context.getSystemService(ConnectivityManager::class.java)
    return manager.getNetworkCapabilities(manager.activeNetwork)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN)==true
}

internal const val vpnHelp = "В приложении VPN включите доступ к локальной сети (LAN) или добавьте Говорун в исключения раздельного туннелирования. Если эти функции недоступны, отключите VPN на время связи."

internal fun openVpnSettings(context:Context) = settings(context,Settings.ACTION_VPN_SETTINGS)

private fun settings(context:Context,action:String,app:Boolean=false) {
    val details=Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,"package:${context.packageName}".toUri())
    val requested=if(app)details else Intent(action)
    runCatching {context.startActivity(requested)}.onFailure {runCatching {context.startActivity(details)}}
}

@Composable internal fun DeviceAccess(s:Session,askLan:()->Unit,askNotices:()->Unit) {
    val context=LocalContext.current
    var revision by remember { mutableIntStateOf(0) }
    LaunchedEffect(Unit){while(true){delay(3000);revision++}}
    val launcher=rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()){revision++;s.resumed()}
    val appSettings={settings(context,Settings.ACTION_APPLICATION_DETAILS_SETTINGS,true)}
    fun granted(p:String)=context.checkSelfPermission(p)==PackageManager.PERMISSION_GRANTED
    val connected=remember(revision,s.revision){wifiConnected(context)}
    val activity=context.getSystemService(ActivityManager::class.java)
    val power=context.getSystemService(PowerManager::class.java)
    val notices=context.getSystemService(NotificationManager::class.java)
    val muted=context.getSystemService(AudioManager::class.java).isMicrophoneMute
    Form("Разрешения и связь") {
        Tile("Настройки приложения в Android","Разрешения, уведомления и ограничения батареи",click=appSettings)
        Tile("Wi-Fi",if(connected)"Подключён к локальной сети" else "Выберите Wi-Fi съёмочной группы"){
            settings(context,Settings.ACTION_WIFI_SETTINGS)
        }
        Tile("VPN",if(s.vpnActive)"Активен для Говоруна. "+vpnHelp else "Говорун использует обычный сетевой маршрут"){s.checkAfterSettings=true;openVpnSettings(context)}
        Caption("Сервер синхронизации · "+s.serverStatus())
        val local=s.permissionState()
        val lan=when{
            s.needsLanGrant->"Требуется разрешение для поиска и связи"
            s.discoveryCode==7->"Система отказала в поиске · код 7"
            Build.VERSION.SDK_INT>=37->"Разрешено"
            Build.VERSION.SDK_INT==36 && local==1->"Устройства поблизости · разрешено"
            Build.VERSION.SDK_INT==36->"Обычно доступно. При системном ограничении разрешите устройства поблизости"
            else->"На этой версии Android отдельного разрешения для локальной сети нет"
        }
        Tile("Локальная сеть",lan){if(s.needsLanGrant || s.discoveryCode==7 || (Build.VERSION.SDK_INT==36 && local==0))askLan() else s.retryLan()}
        val mic=granted(Manifest.permission.RECORD_AUDIO)
        Tile("Микрофон",when { !mic->"Разрешите для передачи голоса";muted->"Система отключила микрофон. Проверьте системный переключатель";else->"Разрешён" }){
            if(!mic)launcher.launch(Manifest.permission.RECORD_AUDIO) else if(muted)settings(context,Settings.ACTION_PRIVACY_SETTINGS) else appSettings()
        }
        val camera=granted(Manifest.permission.CAMERA)
        Tile("Камера для QR",if(camera)"Разрешена" else "По желанию · приглашение можно вставить ссылкой"){
            if(camera)appSettings() else launcher.launch(Manifest.permission.CAMERA)
        }
        Tile("Гарнитура","Подключённые наушники имеют приоритет. Без них звук идёт через громкую связь."){
            settings(context,Settings.ACTION_BLUETOOTH_SETTINGS)
        }
        val channels=listOf("voice","join_requests").mapNotNull {notices.getNotificationChannel(it)}
        val note=if(!notices.areNotificationsEnabled())"Выключены" else if(channels.any{it.importance==NotificationManager.IMPORTANCE_NONE})"Один из каналов выключен" else "Включены"
        Tile("Уведомления",note,click=askNotices)
        val service=when {AudioService.failed->"Не удалось запустить. Откройте проект и проверьте ограничения";AudioService.running->"Связь в проекте активна";else->"Включается при входе в проект"}
        Tile("Связь при блокировке",service+" · "+if(activity.isBackgroundRestricted)"фоновая работа ограничена системой" else "системного запрета фоновой работы нет",click=appSettings)
        Tile("Батарея",if(power.isIgnoringBatteryOptimizations(context.packageName))"Оптимизация для приложения отключена" else if(power.isPowerSaveMode)"Включено энергосбережение" else "Действует обычная оптимизация Android"){
            settings(context,Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
        }
        Caption("Проверьте вручную: оба телефона подключены к одной сети с разрешённым обменом между клиентами. В гостевой сети попросите администратора проверить изоляцию устройств. На Xiaomi при обрыве после блокировки проверьте автозапуск и режим батареи для Говоруна.")
        TextButton(onClick={s.retryLan();s.refreshStatuses();revision++}){Text("Повторить проверку связи")}
    }
}
