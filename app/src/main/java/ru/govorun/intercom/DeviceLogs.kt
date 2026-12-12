package ru.govorun.intercom

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import org.json.JSONObject
import ru.govorun.core.Room
import ru.govorun.core.diagnosticTitle

@Composable internal fun DeviceLogs(s:Session,room:Room) {
    if(!room.isAdmin(s.me)){LaunchedEffect(Unit){s.navigate("")};return}
    var device by remember(room.id){mutableStateOf("")}
    var refresh by remember{mutableIntStateOf(0)}
    var result by remember(room.id,device){mutableStateOf<JSONObject?>(null)}
    var failed by remember(room.id,device){mutableStateOf(false)}
    LaunchedEffect(room.id,device,refresh) {
        while(true) {
            val response=suspendCancellableCoroutine<JSONObject?>{continuation->
                s.loadReports(room.id,device){if(continuation.isActive)continuation.resume(it)}
            }
            failed=response==null
            if(response!=null)result=response
            delay(15000)
        }
    }
    val rows=result?.optJSONArray(if(device.isEmpty())"devices" else "events")
    LazyColumn(Modifier.fillMaxSize().padding(horizontal=18.dp),verticalArrangement=Arrangement.spacedBy(9.dp),
        contentPadding=PaddingValues(vertical=14.dp)){
        item{
            Heading(if(device.isEmpty())"Диагностика устройств" else room.member(device)?.name ?: "Устройство")
            Row {
                if(device.isNotEmpty())TextButton(onClick={device=""}){Text("Все устройства")}
                TextButton(onClick={refresh++}){Text("Обновить")}
            }
            if(failed)Caption("Не удалось загрузить журнал. Проверьте доступ к серверу и права администратора.")
            else if(result==null)Caption("Загружаем журнал…")
            else if(rows==null || rows.length()==0)Caption("Событий пока нет. Включите отправку диагностики в настройках телефона.")
        }
        items(rows?.length() ?:0){index->
            val row=rows!!.getJSONObject(index)
            if(device.isEmpty()){
                val id=row.getString("device")
                Tile(room.member(id)?.name ?: "Устройство", row.optString("model")+" · "+row.optString("system")+" · "+row.optString("version")+"\n"+reportTime(row.optLong("last")*1000)){device=id}
            } else {
                Column{
                    Text(diagnosticTitle(row.optString("code"),row.optInt("value"),row.optInt("count"),row.optString("error")))
                    row.optString("trace").takeIf{it.isNotEmpty()}?.let{Caption(it.replace("|","\n"))}
                    Caption(reportTime(row.optLong("at"))+"   "+row.optString("code"))
                }
                HorizontalDivider()
            }
        }
    }
}
