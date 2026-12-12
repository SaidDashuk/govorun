package ru.govorun.intercom

// NSD owns a continuous listener from begin() until a failure or its stop callback.
internal class DiscoveryAttempt {
    var running=false
        private set
    var ready=false
        private set
    var error=0
        private set
    private var retryAt=0L
    fun begin(now:Long):Boolean {
        if(running || error==7 || now<retryAt)return false
        running=true
        return true
    }
    fun started(){ready=true;error=0}
    fun stopped(){running=false;ready=false}
    fun failed(code:Int,now:Long){stopped();error=code;retryAt=now+30000}
    fun retry(){error=0;retryAt=0}
}
