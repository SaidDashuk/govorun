package ru.govorun.intercom

import android.content.ClipData
import android.content.Context
import android.content.Intent
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.sp
import androidx.core.content.FileProvider
import java.io.File

private fun exports(context:Context)=File(context.cacheDir,"diagnostic-export")
private fun removeExports(context:Context):Boolean =
    exports(context).listFiles()?.all { it.isFile && it.delete() } ?: true

internal fun journalFile(context:Context,report:String):File {
    val dir=exports(context)
    dir.mkdirs()
    check(removeExports(context))
    val file=File.createTempFile("Govorun-${BuildConfig.VERSION_NAME}-",".txt",dir)
    file.writeText(Diagnostics.deviceInfo()+"\nUTC\n"+report)
    return file
}

internal fun journalIntent(context:Context,report:String):Intent {
    val file=journalFile(context,report)
    val uri=FileProvider.getUriForFile(context,context.packageName+".diagnostics",file)
    return Intent(Intent.ACTION_SEND).apply {
        type="text/plain"
        putExtra(Intent.EXTRA_STREAM,uri)
        clipData=ClipData.newRawUri("Говорун",uri)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
}

@Composable internal fun JournalScreen(s:Session) {
    val context=LocalContext.current
    val journal=Diagnostics.journal
    var report by remember { mutableStateOf(journal.read()) }
    var confirm by remember { mutableStateOf(false) }
    Form("Журнал сбоев","Хранится на этом телефоне. Отправка только по вашему выбору.") {
        Kicker("Говорун · "+BuildConfig.VERSION_NAME)
        Caption("В файле — модель телефона, версия Android, время, этапы связи и ошибки. Голос, сообщения и имена участников не записываются.")
        Action("Поделиться журналом",report.isNotEmpty()) {
            runCatching {
                report=journal.read()
                context.startActivity(Intent.createChooser(journalIntent(context,report),"Отправить журнал"))
            }.onFailure { s.alert="Не удалось открыть отправку журнала" }
        }
        Tile("Обновить записи") { report=journal.read() }
        if(report.isNotEmpty()) TextButton(onClick={confirm=true}) { Text("Очистить журнал") }
        Kicker("Последние события · UTC")
        if(report.isBlank()) Caption("Журнал пуст")
        else Text(report.trimEnd().split(Regex("\\n(?=\\d{4}-\\d{2}-\\d{2}T)")).takeLast(30)
            .asReversed().joinToString("\n\n") { it.take(800) },fontFamily=FontFamily.Monospace,
            fontSize=12.sp,lineHeight=17.sp)
    }
    if(confirm) AlertDialog(onDismissRequest={confirm=false},title={Text("Удалить журнал с телефона?")},
        text={Text("Отправленные ранее копии сохранятся у получателей.")},
        dismissButton={TextButton(onClick={confirm=false}) { Text("Отмена") }},
        confirmButton={TextButton(onClick={
            confirm=false
            if(!journal.clear() || !runCatching { removeExports(context) }.getOrDefault(false))
                s.alert="Не удалось полностью очистить журнал"
            report=journal.read()
        }) { Text("Удалить") }})
}
