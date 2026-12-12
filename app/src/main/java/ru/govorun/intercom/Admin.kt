package ru.govorun.intercom

import android.content.*
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import androidx.activity.compose.*
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.*
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.*
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.*
import androidx.compose.ui.text.font.*
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.*
import androidx.core.content.ContextCompat
import com.google.zxing.*
import com.journeyapps.barcodescanner.*
import ru.govorun.core.*
@Composable internal fun Toggle(title:String,desc:String="",checked:Boolean,onChange:(Boolean)->Unit){
    Row(Modifier.fillMaxWidth().clip(shape).background(card).clickable{onChange(!checked)}.padding(13.dp),verticalAlignment=Alignment.CenterVertically){
        Column(Modifier.weight(1f)){Text(title,fontWeight=FontWeight.SemiBold);if(desc!="")Caption(desc)}
        Switch(checked,onChange)
    }
}
@Composable internal fun Admin(s:Session,r:Room,revision:Int){
    val m=s.mesh
    var who by remember(r.id){mutableStateOf("")}
    var groupId by remember{mutableStateOf("")}
    var newName by remember{mutableStateOf("")}
    var newRole by remember{mutableStateOf("")}
    var remove by remember{mutableStateOf("")}
    val seat=r.member(who)
    val request=m.pending().firstOrNull{it.key==who}
    val edit:(String,String,String)->Unit={op,id,value->
        if(!m.edit(op,id,value))s.alert="Нельзя выполнить действие. Проверьте права, активные назначения и число администраторов."
    }
    if(!r.isAdmin(s.me)){LaunchedEffect(Unit){s.navigate("")};return}
    if(s.page=="matrix"&&seat!=null){
        Form("Кому может писать",seat.role.ifBlank{"Без роли"}+" · "+seat.name+"\nЕдиные права на голос, текст и файлы. Отправка в чужую группу не открывает её историю."){
            Kicker("Группы")
            r.groups.forEach{(id,name)->
                val t="g:$id"
                Toggle(name,if(r.belongs(who,id))"Состоит в группе" else "Только отправка",r.can(who,t)){
                    edit(if(it)"allow" else "deny",who,t)
                }
            }
            Kicker("Роли и люди")
            r.members().filter{it.id!=who}.forEach{p->
                val t="u:"+p.id
                Toggle(p.role.ifBlank{"Без роли"},p.name,r.can(who,t)){edit(if(it)"allow" else "deny",who,t)}
            }
        }
    }else if(s.page=="member"&&(seat!=null||request!=null)){
        var role by remember(who){mutableStateOf(seat?.role.orEmpty())}
        var selected by remember(who){mutableStateOf(seat?.memberships.orEmpty())}
        Form(if(request!=null)"Заявка на вступление" else "Участник",seat?.name?:request!!.name){
            Caption("Ключ устройства · "+who.takeLast(12))
            Field("Должность",role,60){role=it}
            r.roles.toList().chunked(2).forEach{line->
                Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.spacedBy(8.dp)){
                    line.forEach{v->FilterChip(selected=role==v,onClick={role=v},label={Text(v,maxLines=2)},modifier=Modifier.weight(1f))}
                }
            }
            if(r.groups.isNotEmpty())Kicker("Группы")
            for((id,label)in r.groups)Toggle(label,checked=id in selected){selected=if(it)selected+id else selected-id}
            if(request!=null){
                Action("Одобрить вступление"){
                    if(m.approve(who,role.trim(),selected.joinToString(",")))s.navigate("admin")else s.alert="Проверьте назначение роли и групп"
                }
                TextButton(onClick={m.reject(who);s.navigate("admin")}){Text("Отклонить заявку")}
            }else if(seat!=null){
                Action("Сохранить назначение"){
                    if(role.trim()!=seat.role)edit("role",who,role.trim())
                    if(selected!=seat.memberships)edit("groups",who,selected.joinToString(","))
                    s.navigate("admin")
                }
                Tile("Кому может писать","Голос, сообщения и файлы"){s.navigate("matrix")}
                Toggle("Приоритет режиссёра","При обращении ко всем приглушает остальные голоса",r.priority(who)){edit("priority",who,if(it)"1" else "0")}
                Toggle("Администратор","Управление проектом и правами",seat.admin){edit("admin",who,if(it)"1" else "0")}
                if(who!=s.me)TextButton(onClick={remove="person"}){Text("Исключить из проекта",color=MaterialTheme.colorScheme.error)}
            }
        }
    }else {
        Form("Управление проектом",r.title){
            Tile("Пригласить участника","QR-код и ссылка"){s.navigate("invite")}
            Tile("Диагностика устройств","Журналы телефонов этого проекта"){s.navigate("deviceLogs")}
            val pending=m.pending()
            Tile("Журнал заявок", if (pending.isEmpty()) "История вступлений" else "Ожидают решения · " + pending.size) {
                s.navigate("requests")
            }
            if(pending.isNotEmpty())Kicker("Назначить роль и группы")
            pending.forEach{p->Tile(p.name,"Запрос · "+p.key.takeLast(12)){who=p.key;s.navigate("member")}}
            Kicker("Роли и полномочия")
            for(p in r.members())Tile(p.role.ifBlank{"Без роли"}+if(p.admin)" · Админ" else "",p.name){who=p.id;s.navigate("member")}
            Kicker("Группы")
            for((id,label)in r.groups)Tile(label,"Участников · "+r.members().count{id in it.memberships},groupId==id){groupId=id;newName=label}
            Field(if(groupId=="")"Новая группа" else "Название группы",newName,60){newName=it}
            Action(if(groupId=="")"Создать группу" else "Переименовать",newName.isNotBlank()){
                if(groupId=="")m.newGroup(newName.trim())else edit("group",groupId,newName)
                groupId="";newName=""
            }
            if(groupId!="")Row{
                TextButton(onClick={groupId="";newName=""}){Text("Отмена")}
                TextButton(onClick={remove="group"}){Text("Удалить группу")}
            }
            Kicker("Список должностей")
            Field("Новая роль",newRole,60){newRole=it}
            Action("Добавить роль",newRole.isNotBlank()){edit("newRole","",newRole.trim());newRole=""}
            r.roles.toList().forEach{v->
                Row(verticalAlignment=Alignment.CenterVertically){
                    Text(v,Modifier.weight(1f))
                    if(r.members().none{it.role==v})TextButton(onClick={edit("delRole","",v)}){Text("Удалить")}
                }
            }
        }
    }
    if(remove!="")AlertDialog(onDismissRequest={remove=""},title={Text(if(remove=="group")"Удалить группу?" else "Исключить участника?")},text={Text("На устройствах участников могут остаться уже полученные копии.")},
        confirmButton={TextButton(onClick={
            if(remove=="person")edit("remove",who,"")else{edit("delGroup",groupId,"");groupId="";newName=""}
            remove="";s.navigate("admin")
        }){Text("Подтвердить")}},dismissButton={TextButton(onClick={remove=""}){Text("Отмена")}})
}
