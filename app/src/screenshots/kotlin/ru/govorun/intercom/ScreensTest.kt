package ru.govorun.intercom

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Looper
import android.view.View
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.*
import java.io.File
import java.time.Duration

@Implements(className="ru.govorun.intercom.Vault",isInAndroidSdk=false)
class PreviewStorage {
    @Implementation fun __constructor__(context:Context) {}
    @Implementation fun fetch(k:String):String?=null
    @Implementation fun store(k:String,v:String) {}
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[32],qualifiers="ru-rRU-w412dp-h892dp-xxhdpi",shadows=[PreviewStorage::class],instrumentedPackages=["ru.govorun.intercom"])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@LooperMode(LooperMode.Mode.PAUSED)
class ScreensTest {
    @Test fun screens() {
        val activity=Robolectric.buildActivity(ComponentActivity::class.java).setup().get()
        val s=Session(activity.application)
        val m=s.mesh
        m.accept()
        check(m.create("Вечерняя смена","Саид Нигматулин","film"))
        val r=m.current()!!
        for ((n,name) in listOf("Иван Орлов","Анна Котова","Илья Громов","Алина Мирова","Олег Морозов","Максим Ким").withIndex()){
            val user="demo-$n"
            m.online(user)
            m.receive(user,"""{"type":"join","room":"${r.id}","text":"$name","key":"ask$n"}""")
            check(m.approve(user,if(n<3)"Оператор" else "Ассистент",listOf("g0","g0","g0","g1","g6","g7")[n]))
        }
        check(m.edit("groups",s.me,r.groups.keys.joinToString(",")))
        s.to="g:g0"
        activity.setContent { Govorun(s) }
        val root=activity.window.decorView
        val w=1236
        val h=2676
        fun capture(name:String){
            repeat(4){
                shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(80))
                root.measure(View.MeasureSpec.makeMeasureSpec(w,View.MeasureSpec.EXACTLY),View.MeasureSpec.makeMeasureSpec(h,View.MeasureSpec.EXACTLY))
                root.layout(0,0,w,h)
            }
            val bmp=Bitmap.createBitmap(w,h,Bitmap.Config.ARGB_8888)
            root.draw(Canvas(bmp))
            val file=File(System.getProperty("govorun.screens"),"$name.png")
            requireNotNull(file.parentFile).mkdirs()
            file.outputStream().use {bmp.compress(Bitmap.CompressFormat.PNG,100,it)}
            check(file.length()>30000)
            bmp.recycle()
        }
        capture("console")
        s.page="new"
        capture("projects")
        s.page=""
        s.to="u:demo-0"
        capture("people")
    }
}
