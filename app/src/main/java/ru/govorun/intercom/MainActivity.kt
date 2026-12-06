package ru.govorun.intercom

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.viewModels
import androidx.activity.enableEdgeToEdge

class MainActivity:ComponentActivity(){
    private val session:Session by viewModels()
    override fun onCreate(bundle:Bundle?) {
        super.onCreate(bundle);enableEdgeToEdge()
        if(bundle==null)intent?.dataString?.let(session::link)
        setContent{Govorun(session)}
    }
    override fun onNewIntent(intent:Intent){super.onNewIntent(intent);setIntent(intent);intent.dataString?.let(session::link)}
    override fun onStop(){session.stop();super.onStop()}
    override fun onDestroy(){
        if(isFinishing)session.disableAudio()
        super.onDestroy()
    }
}
