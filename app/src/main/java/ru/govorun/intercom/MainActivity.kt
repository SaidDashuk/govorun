package ru.govorun.intercom

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge

class MainActivity:ComponentActivity(){
    private val session get()=(application as GovorunApplication).projectSession
    override fun onCreate(bundle:Bundle?) {
        super.onCreate(bundle);enableEdgeToEdge()
        if(bundle==null)intent?.let(session::openIntent)
        setContent{Govorun(session)}
    }
    override fun onNewIntent(intent:Intent){super.onNewIntent(intent);setIntent(intent);session.openIntent(intent)}
    override fun onStart(){super.onStart();session.foreground(true)}
    override fun onStop(){session.foreground(false);super.onStop()}
    override fun onResume(){super.onResume();session.resumed()}
}
