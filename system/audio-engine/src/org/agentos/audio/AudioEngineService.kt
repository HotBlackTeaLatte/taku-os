// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio

import android.app.Service
import android.content.Intent
import android.content.pm.PackageManager
import android.os.*
import org.json.JSONObject
import java.util.UUID

/** Bound audio host. Messenger provides Binder caller UID and client-death tracking. */
class AudioEngineService : Service(), LiveVideoHost {
    private companion object {
        const val LIVE_LISTENING="Listening · speak to continue, or end here"
        /** How long a Live Talk foreground promotion waits for its session to open before it is released. */
        const val PROMOTION_GRACE_MS=30_000L
        /** Owner of a Live Talk session the engine opened itself on a wake word, until Taku Agent attaches. */
        const val WAKE_OWNER="engine:wake"
        /** How long a tool call waits for Taku Agent to attach before it is answered as unavailable. */
        const val UNATTACHED_TOOL_MS=3_000L
        /** Events kept for Taku Agent while a wake session is unattached (levels are never kept). */
        const val WAKE_BACKLOG=128
    }
    private val main = Handler(Looper.getMainLooper())
    private val clients = mutableMapOf<IBinder, Pair<String,IBinder.DeathRecipient>>()
    private var openingWakeCapture: StandbyVadEngine? = null
    /** One HTTP client for every Live connection: DNS cache, pool and TLS resumption survive between sessions. */
    @Volatile private var liveHttpCreated = false
    private val liveHttp by lazy { liveHttpCreated = true; LiveConnectHttp.sharedClient() }
    private val runtime = AudioRuntime(clock={SystemClock.elapsedRealtime()}) { request ->
        when (request.purpose) {
            "LIVE_TALK" -> when (request.profileId) {
                AudioProfiles.LIVE_GEMINI -> GeminiLiveDriver(this, request)
                AudioProfiles.LIVE_GROK -> GrokLiveDriver(this, request)
                AudioProfiles.LIVE_MOSS -> MossLiveDriver(this, request, openingWakeCapture, liveHttp)
                else -> throw AudioFailure("UNSUPPORTED_PROFILE", "Choose a Live Talk provider")
            }
            "SPEAK" -> KokoroDriver(this, request)
            "MEDIA_TRANSLATE" -> MediaTranslationDriver(this, request)
            "CALL_TRANSLATE" -> CallTranslationDriver(this, request)
            else -> if (request.profileId == "fal-whisper") WhisperDictationDriver(this, request) else ZipformerDriver(this, request)
        }
    }
    private val dictationResolver by lazy { DictationResolver(this) }
    private class PendingRead(val operation: EngineConfig.Control,var failure: AudioFailure?=null)
    private val pendingReads=mutableMapOf<IBinder,MutableSet<PendingRead>>()
    @Volatile private var speechSession: String?=null
    private var config: JSONObject? = null
    private val hostClosed = object : android.content.BroadcastReceiver() { override fun onReceive(context: android.content.Context, intent: Intent) { if(intent.action=="org.agentos.audio.STOP_PLAYBACK")runtime.revoke("canceled")else closeHostSessions() } }
    private lateinit var cli: AudioSocket
    private lateinit var configuration: EngineConfig
    private val endpoint = Messenger(Handler(Looper.getMainLooper()) { message -> receive(message); true })
    private val transitions by lazy { LiveTransitionLog.shared(this) }
    /** Live Talk phase changes for the durable transition log; quality-only updates are dropped there. */
    private fun recordLive(event: AudioEvent) {
        when(val live=event.live) {
            is LiveAudioEvent.Connection -> transitions.record("live",live.phase,"",event.sessionId,"connection")
            is LiveAudioEvent.Standby -> transitions.record("live",live.state,live.reason,event.sessionId,"standby")
            is LiveAudioEvent.Route -> transitions.record("live",live.device,live.reason,event.sessionId,"route")
            else -> if(event.type=="Closed")transitions.record("live","ended",event.reason.ifEmpty{event.completion},event.sessionId)
        }
    }
    override fun onCreate() {
        super.onCreate()
        transitions.record("engine","started")
        registerReceiver(hostClosed,android.content.IntentFilter("org.agentos.audio.HOST_CLOSED").apply{addAction("org.agentos.audio.STOP_PLAYBACK")},RECEIVER_NOT_EXPORTED)
        configuration = EngineConfig({ next -> main.post { updateConfiguration(next) } }, { main.post {
            config = null
            stopWakeListener();wakeState("configuration_unavailable")
            pendingReads.keys.forEach { cancelPendingReads(it,"CONFIG_UNAVAILABLE") }
            runtime.revoke("CONFIG_UNAVAILABLE")
        } })
        configuration.start()
        cli=AudioSocket(::receive)
        AudioCliHost.register(cli)
        restoreWake()
    }
    /**
     * Decision B: a wake armed earlier in this boot comes back with its process (killed, crashed or
     * restarted by `START_STICKY`); after a reboot it waits for the user and reminds them once.
     */
    private fun restoreWake() {
        when(EarRestore.decide(earStore.armed,earStore.boot,EarStore.bootCount(this))) {
            EarRestore.Decision.Off -> Unit
            // Kept (not cleared) so a reminder ignored now comes back after the next reboot.
            EarRestore.Decision.RearmRequired -> earStore.remindIfNeeded(this)
            EarRestore.Decision.Restore -> {
                wakeArmed=true;AlwaysOnWake.armed=true;wakePaused=false;wakeRetryAt=0
                transitions.record("wake","restored")
                // Become a started foreground service again; only a bind may have created this process.
                try { startForegroundService(AlwaysOnWake.action(this,AlwaysOnWake.RESTORE)) }
                catch(error: Exception) {
                    wakeArmed=false;AlwaysOnWake.armed=false;earStore.clear();AlwaysOnWake.state="foreground_unavailable"
                    transitions.record("wake","foreground_unavailable",error.javaClass.simpleName)
                }
            }
        }
    }
    private fun updateConfiguration(snapshot: JSONObject,updatePolicy: Boolean=true) {
        val next=if(updatePolicy)snapshot else JSONObject().apply{snapshot.keys().forEach{key->put(key,snapshot.get(key))}}
        val current=config
        if(current!=null && current.optLong("audioRevision")>next.optLong("audioRevision")) {
            for(key in listOf("audioRevision","reading","dictation","fal","live"))next.put(key,current.opt(key) ?: JSONObject.NULL)
        }
        if(!updatePolicy && current!=null) {
            for(key in listOf("systemRevision","enabled","audioEnabled","apps","textTranslationConfigured"))next.put(key,current.opt(key) ?: JSONObject.NULL)
        }
        config=next
        if(!next.optBoolean("enabled") || !next.optBoolean("audioEnabled"))runtime.revoke("POLICY_REVOKED")
        if(next.optJSONObject("fal")?.optBoolean("configured")!=true)runtime.revokeProfiles(AudioProfiles.fal,"PROVIDER_REMOVED")
        if(!geminiConfigured(next))runtime.revokeProfiles(setOf(AudioProfiles.LIVE_GEMINI),"PROVIDER_REMOVED")
        if(!mossConfigured(next))runtime.revokeProfiles(setOf(AudioProfiles.LIVE_MOSS),"PROVIDER_REMOVED")
        LiveStandbyPolicy.current=AudioLiveStandby.from(next.optJSONObject("live")?.optJSONObject("standby"))
        LiveProactivePolicy.current=LiveProactiveConfig.from(next.optJSONObject("live")?.optJSONObject("proactive"))
        if(wakeArmed && (!LiveStandbyPolicy.current.alwaysOnWake || !next.optBoolean("enabled") || !next.optBoolean("audioEnabled")))disarmWake()
        // A reboot leaves the arm record for its reminder; turning wake off ends that too.
        else if(!wakeArmed && !LiveStandbyPolicy.current.alwaysOnWake && earStore.armed) { earStore.clear();EarReminder.dismiss(this) }
        for((binder,value) in clients.toMap()) {
            val uid=value.first.substringBefore(':').toInt()
            if(!allowedConfig(uid)) {
                runtime.revokeOwner(value.first,"POLICY_REVOKED")
                cancelPendingReads(binder,"POLICY_REVOKED")
            }
        }
    }

    private fun liveProfile(snapshot: JSONObject?): String =
        snapshot?.optJSONObject("live")?.optString("profileId")?.takeIf { it in AudioProfiles.live } ?: AudioProfiles.LIVE_GROK

    private fun geminiConfigured(snapshot: JSONObject?): Boolean =
        snapshot?.optJSONObject("live")?.optJSONObject("gemini")?.optBoolean("configured") == true
    private fun mossConfigured(snapshot: JSONObject?): Boolean =
        snapshot?.optJSONObject("live")?.optJSONObject("moss")?.optBoolean("configured") == true

    private fun liveConfigured(snapshot: JSONObject?): Boolean = when(liveProfile(snapshot)) {
        AudioProfiles.LIVE_GEMINI -> geminiConfigured(snapshot)
        AudioProfiles.LIVE_MOSS -> mossConfigured(snapshot)
        else -> snapshot?.optJSONObject("fal")?.optBoolean("configured") == true
    }
    private fun cancelPendingReads(binder: IBinder,code: String) {
        pendingReads[binder]?.forEach { pending ->
            if(pending.failure==null)pending.failure=AudioFailure(code,"Audio configuration is no longer valid")
            pending.operation.close()
        }
    }
    fun closeHostSessions() { for((_, value) in clients) if(value.first.startsWith("0:") || value.first.startsWith("2000:")) runtime.disconnect(value.first) }
    @Volatile private var wakeArmed=false
    @Volatile private var wakePaused=false
    private var wakeListener: StandbyVadEngine?=null
    private var wakeGeneration=0L
    private var wakeRetryAt=0L
    private var wakeRetryState="capture_failed"
    private var wakeWords: List<String>?=null
    private val earStore by lazy { EarStore(this) }
    /**
     * A Live Talk session opened in this process on a wake word. Until Taku Agent attaches it is
     * owned by [WAKE_OWNER]; its events wait in [backlog] and its tool calls are answered here.
     */
    private class WakeLive(val hitAt: Long) {
        var sessionId=""
        var reply: Messenger?=null
        var binder: IBinder?=null
        var connectedAt=0L
        val backlog=ArrayDeque<AudioEvent>()
        val answered=mutableSetOf<String>()
    }
    private var wakeLive: WakeLive?=null
    private var destroying=false
    private val wakeTick=object: Runnable {
        override fun run() {
            if(!wakeArmed || destroying)return
            reconcileWake()
            if(wakeArmed)main.postDelayed(this,500)
        }
    }
    private fun stopWakeListener() {
        wakeGeneration++;wakeListener?.stop();wakeListener=null;wakeWords=null
    }
    private fun wakeState(state:String) {
        if(AlwaysOnWake.state==state)return
        AlwaysOnWake.state=state
        transitions.record("wake",state)
        if(wakeArmed && speechSession==null)showWakeNotification()
    }
    /** [forget] also drops the persisted arm (the user or the settings turned wake off), so it is not restored. */
    private fun disarmWake(forget: Boolean=true) {
        wakeArmed=false;AlwaysOnWake.armed=false;wakePaused=false
        if(forget)earStore.clear()
        main.removeCallbacks(wakeTick);stopWakeListener();AlwaysOnWake.state="off";transitions.record("wake","off")
        if(speechSession==null && !destroying)endForeground()
    }
    private fun showWakeNotification() {
        val nm=getSystemService(android.app.NotificationManager::class.java)
        nm.createNotificationChannel(android.app.NotificationChannel("audio-wake",AlwaysOnWake.label(this,"channel"),android.app.NotificationManager.IMPORTANCE_LOW))
        fun action(name:String,id:Int)=android.app.PendingIntent.getService(this,id,
            AlwaysOnWake.action(this,name),android.app.PendingIntent.FLAG_IMMUTABLE or android.app.PendingIntent.FLAG_UPDATE_CURRENT)
        val n=android.app.Notification.Builder(this,"audio-wake").setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle(AlwaysOnWake.label(this,"title")).setContentText(AlwaysOnWake.label(this,AlwaysOnWake.state))
            .setOngoing(true).setOnlyAlertOnce(true).setVisibility(android.app.Notification.VISIBILITY_PUBLIC)
            .addAction(android.app.Notification.Action.Builder(null,getString(resources.getIdentifier(if(wakePaused)"audio_home_wake_resume" else "audio_home_wake_pause","string",packageName)),action(if(wakePaused)AlwaysOnWake.RESUME else AlwaysOnWake.PAUSE,2)).build())
            .addAction(android.app.Notification.Action.Builder(null,AlwaysOnWake.label(this,"stop"),action(AlwaysOnWake.STOP,3)).build()).build()
        synchronized(foregroundLock) {
            foreground=n;foregroundTitle=AlwaysOnWake.label(this,"title");foregroundMicrophone=true;foregroundCamera=false;foregroundProjection=false
            try { startForeground(100,n,android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE) }
            catch(_:Exception) { wakeArmed=false;AlwaysOnWake.armed=false;earStore.clear();stopWakeListener();AlwaysOnWake.state="foreground_unavailable";transitions.record("wake","foreground_unavailable");stopForeground(STOP_FOREGROUND_REMOVE);stopSelf() }
        }
    }
    private fun wakeBlock(): String? {
        val settings=LiveStandbyPolicy.current
        val notifications=getSystemService(android.app.NotificationManager::class.java)
        val power=getSystemService(PowerManager::class.java)
        val battery=getSystemService(BatteryManager::class.java)
        val audio=getSystemService(android.media.AudioManager::class.java)
        return AlwaysOnWakePolicy.block(
            paused=wakePaused, visible=AlwaysOnWake.visible(this) &&
                notifications.getNotificationChannel("audio-wake")?.importance!=android.app.NotificationManager.IMPORTANCE_NONE,
            configured=config!=null, enabled=config?.optBoolean("enabled")==true &&
                config?.optBoolean("audioEnabled")==true && settings.alwaysOnWake,
            providerReady=liveConfigured(config) && liveProfile(config)==AudioProfiles.LIVE_MOSS,
            lockAllowed=settings.lockScreenWakeEnabled, locked=AlwaysOnWake.locked(this),
            batteryPercent=battery.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY), charging=battery.isCharging,
            saver=power.isPowerSaveMode, leaseBusy=runtime.resources("wake").busy, recording=RecordingCapture.claimsMicrophone(),
            call=audio.mode in listOf(android.media.AudioManager.MODE_IN_CALL,android.media.AudioManager.MODE_RINGTONE,android.media.AudioManager.MODE_IN_COMMUNICATION),
            media=audio.isMusicActive, aec=android.media.audiofx.AcousticEchoCanceler.isAvailable())
    }
    private fun reconcileWake() {
        if(!wakeArmed)return
        val block=wakeBlock()
        if(block!=null) {
            stopWakeListener()
            wakeState(block)
            return
        }
        val models=ModelResources.root(this)
        if(!ModelResources.vadReady(models)||!ModelResources.kwsReady(models)) {
            stopWakeListener();wakeState("model_unavailable");return
        }
        if(SystemClock.elapsedRealtime()<wakeRetryAt) { wakeState(wakeRetryState);return }
        val words=LiveStandbyPolicy.current.keywords
        if(wakeListener!=null && wakeWords==words)return
        stopWakeListener()
        val generation=wakeGeneration
        wakeWords=words
        wakeListener=StandbyVadEngine(this,ModelResources.vadModel(models),
            onWake={ _ -> main.post {
                if(!wakeArmed || generation!=wakeGeneration || wakeBlock()!=null) { if(generation==wakeGeneration)stopWakeListener();return@post }
                val capture=wakeListener ?: return@post
                // The running passive capture becomes the new session's opening audio; not a second recorder.
                wakeGeneration++;wakeListener=null;wakeWords=null
                upgradeWake(capture)
            } }, onPaused={ reason -> main.post {
                if(generation==wakeGeneration && wakeArmed) {
                    if(reason==null) wakeState("listening")
                    else {
                        stopWakeListener()
                        val retry=AlwaysOnWakePolicy.retryState(reason)
                        if(retry!=null) {
                            wakeRetryState=retry
                            wakeRetryAt=SystemClock.elapsedRealtime()+5_000
                            wakeState(retry)
                        } else reconcileWake()
                    }
                }
            } }, keywords=words, source="always_on", additionalYield={
            val current=LiveStandbyPolicy.current
            val battery=getSystemService(BatteryManager::class.java)
            val power=getSystemService(PowerManager::class.java)
            when {
                !wakeArmed || wakePaused || !current.alwaysOnWake || !AlwaysOnWake.visible(this) -> "WAKE_REVOKED"
                !current.lockScreenWakeEnabled && AlwaysOnWake.locked(this) -> "DEVICE_LOCKED"
                LiveStandbyPolicy.mustEnd(battery.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY),battery.isCharging,power.isPowerSaveMode) -> "BATTERY_LOW"
                RecordingCapture.claimsMicrophone() -> "RECORDING"
                else -> null
            }
        })
        wakeState("listening");wakeListener?.start()
    }
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if(intent?.action in setOf(AlwaysOnWake.START,AlwaysOnWake.STOP,AlwaysOnWake.PAUSE,AlwaysOnWake.RESUME,AlwaysOnWake.RESTORE) &&
            !AlwaysOnWake.authentic(intent)) return startMode()
        when(intent?.action) {
            AlwaysOnWake.START -> {
                if(!AlwaysOnWake.locked(this) && AlwaysOnWake.visible(this) && AlwaysOnWake.settingsForeground) {
                    wakeArmed=true;wakePaused=false;wakeRetryAt=0
                    earStore.arm(EarStore.bootCount(this))
                    if(speechSession==null)showWakeNotification()
                    AlwaysOnWake.armed=wakeArmed
                    main.removeCallbacks(wakeTick);main.post(wakeTick)
                } else if(speechSession==null)stopSelf()
            }
            // Sent by [restoreWake] to this process itself. startForegroundService obliges a
            // startForeground call even if the arm was withdrawn meanwhile (settings turned it off).
            AlwaysOnWake.RESTORE -> {
                if(speechSession==null)showWakeNotification()
                if(wakeArmed) { main.removeCallbacks(wakeTick);main.post(wakeTick) }
                else if(speechSession==null)endForeground()
            }
            AlwaysOnWake.STOP -> {
                val settings=LiveStandbyPolicy.current
                disarmWake()
                if(settings.alwaysOnWake && intent?.getBooleanExtra("preferenceSaved",false)!=true) Thread {
                    runCatching { AudioSettings.execute(this,AudioSettingsCommand.ConfigureWake(false,settings.wakeMode,settings.keywords)) }
                }.start()
            }
            AlwaysOnWake.PAUSE -> { wakePaused=true;stopWakeListener();wakeState("paused") }
            AlwaysOnWake.RESUME -> { if(wakeArmed) {wakePaused=false;reconcileWake()} }
        }
        if(intent?.action == AudioClient.ACTION_PROMOTE_LIVE) {
            promoteLiveForeground(intent.getBooleanExtra("camera", false), intent.getBooleanExtra("projection", false))
        }
        return startMode()
    }
    /** An armed Ear asks Android to recreate this service if its process dies; [restoreWake] re-arms it. */
    private fun startMode()=if(wakeArmed) START_STICKY else START_NOT_STICKY
    override fun onBind(intent: Intent): IBinder = endpoint.binder
    private fun trusted(uid: Int): Boolean = uid == 0 || uid == 2000 || uid == 1000 || packageManager.checkSignatures(uid,applicationInfo.uid) == PackageManager.SIGNATURE_MATCH
    private fun allowedConfig(uid: Int,snapshot: JSONObject?=config): Boolean {
        val c = snapshot ?: return false
        return c.optBoolean("enabled") && c.optBoolean("audioEnabled") && authorizedConsumer(uid,c)
    }
    private fun authorizedConsumer(uid: Int,snapshot: JSONObject?=config): Boolean {
        val c=snapshot ?: return false
        if (uid == 0 || uid == 1000 || uid == 2000 || uid == applicationInfo.uid) return true
        val apps = c.optJSONObject("apps") ?: return false
        return packageManager.getPackagesForUid(uid)?.any { apps.optBoolean(it) } == true
    }
    private fun receive(message: Message) = receiveWithSnapshot(message,null)
    /** [refreshMs] is how long the synchronous settings read took, when one was needed. */
    private fun receiveWithSnapshot(message: Message,refreshed: JSONObject?,refreshMs: Long?=null) {
        val reply = message.replyTo ?: return
        val requestId = message.data.getString("id","")
        try {
            val uid = message.sendingUid
            if (!trusted(uid)) throw AudioFailure("PERMISSION_DENIED","Audio caller is not authorized")
            val binder = reply.binder
            if (message.what == 2) { disconnect(binder); return }
            if (message.what != 1) throw AudioFailure("INVALID_REQUEST","Unknown audio operation")
            if(clients[binder]?.first?.substringBefore(':')?.toInt()?.let { it != uid } == true) throw AudioFailure("PERMISSION_DENIED","Caller identity changed")
            val owner = clients[binder]?.first ?: run {
                val name = "$uid:${UUID.randomUUID()}"
                val death = IBinder.DeathRecipient { main.post { disconnect(binder) } }
                binder.linkToDeath(death,0); clients[binder] = name to death; name
            }
            val raw = message.data.getString("params","{}")
            if (raw.length > 32000) throw AudioFailure("INVALID_PARAMS","Audio parameters are too long")
            val params = JSONObject(raw)
            val method = message.data.getString("method","")
            val snapshot=refreshed ?: config
            AudioParameters.validate(method,params,snapshot?.optJSONObject("fal")?.optString("model"))
            if(method=="audio.session.open") {
                val previous=runtime.findRequest(owner,params.optString("requestKey"))
                if(previous!=null) {
                    val scope=params.opt("settingsScope") as? String
                    if(runtime.dictationMetadata(owner,previous)?.settingsScope!=scope)throw AudioFailure("REQUEST_CONFLICT","Repeated request has different content")
                    if(scope!=null) {
                        respond(reply,requestId,sessionInfo(owner,previous).put("generation",previous).put("phase",runtime.status(owner,previous).phase.name))
                        return
                    }
                }
            }
            // Live Talk trusts the subscribed configuration only when it already allows this caller and the
            // provider is configured; a cached "not configured" or "disabled" is re-read so a key saved
            // milliseconds ago is never refused from a stale snapshot.
            val liveRequest=params.optString("purpose")=="LIVE_TALK" && (method=="audio.session.open" || method=="audio.capabilities" && !params.has("settingsScope"))
            val liveCacheHit=refreshed==null && liveRequest && config.let{ it!=null && allowedConfig(uid,it) && liveConfigured(it) }
            if(refreshed==null && !liveCacheHit && (method=="audio.session.open" && params.optString("purpose","DICTATION") in setOf("DICTATION","LIVE_TALK") || method=="audio.capabilities" && (params.has("settingsScope") || params.optString("purpose")=="LIVE_TALK"))) {
                refresh(message,owner)
                return
            }
            val result = when(method) {
                "audio.capabilities" -> capabilities(uid,owner,params,snapshot)
                "audio.session.open", "audio.legacy.acquire" -> {
                    if ((uid == 0 || uid == 2000) && !AudioHostActivity.visible) throw AudioFailure("HOST_REQUIRED","Open the audio window on the device first")
                    if (!allowedConfig(uid,snapshot) || !allowedConfig(uid)) throw AudioFailure("POLICY_DISABLED","Audio features are paused or the configuration service is unavailable")
                    val legacy = method == "audio.legacy.acquire"
                    if (legacy && uid != 1000) throw AudioFailure("PERMISSION_DENIED","For existing native audio entry points only")
                    val mode=getSystemService(android.media.AudioManager::class.java).mode
                    if(params.optString("purpose")!="CALL_TRANSLATE" && runtime.findRequest(owner,params.optString("requestKey"))==null && (mode==android.media.AudioManager.MODE_IN_CALL || mode==android.media.AudioManager.MODE_IN_COMMUNICATION))throw AudioFailure("RESOURCE_BUSY","A call is using audio resources")
                    val purpose=if(legacy) "LEGACY_REALTIME" else params.optString("purpose","DICTATION")
                    val language=params.optString("language","zh-CN")
                    val call=purpose=="CALL_TRANSLATE"
                    val media=purpose in listOf("MEDIA_TRANSLATE","CALL_TRANSLATE")
                    val targetLanguage=params.optString("targetLanguage","zh-CN")
                    val liveProfile = if (purpose == "LIVE_TALK") {
                        val previous = runtime.findRequest(owner, params.optString("requestKey"))
                        val profile = previous?.let { runtime.request(owner, it).profileId } ?: liveProfile(snapshot)
                        if (params.has("profileId") && params.getString("profileId") != profile)
                            throw AudioFailure(if (previous == null) "UNSUPPORTED_PROFILE" else "REQUEST_CONFLICT", "Live Talk uses the selected provider")
                        profile
                    } else null
                    val selectedProfile=liveProfile ?: params.optString("profileId",if(legacy)"native-realtime" else if(media)AudioProfiles.defaultMedia(snapshot?.optJSONObject("fal")?.optString("model"),call) else if(purpose=="SPEAK")"kokoro" else "zipformer")
                    val hybrid=selectedProfile=="local-hybrid"
                    val defaults=snapshot?.optJSONObject("reading")?.optJSONObject(if(hybrid)targetLanguage else language)
                    val outgoingProfile=params.optString("outgoingProfileId",selectedProfile)
                    val needsFal = liveProfile == AudioProfiles.LIVE_GROK || media && (selectedProfile in AudioProfiles.fal || call && outgoingProfile in AudioProfiles.fal)
                    if(needsFal && snapshot?.optJSONObject("fal")?.optBoolean("configured")!=true)throw AudioFailure("PROVIDER_NOT_CONFIGURED","Add a fal Key in Taku Audio first")
                    if(liveProfile == AudioProfiles.LIVE_GEMINI && !geminiConfigured(snapshot))throw AudioFailure("PROVIDER_NOT_CONFIGURED","Add a Gemini Live key in Taku Audio first")
                    if(liveProfile == AudioProfiles.LIVE_MOSS && !mossConfigured(snapshot))throw AudioFailure("PROVIDER_NOT_CONFIGURED","Add a MOSS API key in Taku Audio first")
                    val voice=if(purpose=="SPEAK" || media)params.optString("voiceId",if(purpose=="SPEAK" || hybrid)defaults?.optString("voiceId") ?: "" else "")else ""
                    val speed=if(purpose=="SPEAK" || hybrid)params.optDouble("speed",defaults?.optDouble("speed",1.0) ?: 1.0).toFloat()else 1f
                    if(purpose=="DICTATION" || purpose=="LIVE_TALK") {
                        if(checkSelfPermission("android.permission.RECORD_AUDIO")!=PackageManager.PERMISSION_GRANTED)throw AudioFailure("PERMISSION_DENIED","Allow the audio engine to use the microphone")
                        if(runtime.resources(owner).busy && runtime.findRequest(owner,params.optString("requestKey"))==null)throw AudioFailure("RESOURCE_BUSY","Audio resources are in use")
                    }
                    val resolved=if(purpose=="DICTATION")dictationResolver.resolve(
                        if(params.has("settingsScope"))DictationSource.Scoped else DictationSource.Explicit(language,selectedProfile),
                        snapshot ?: throw AudioFailure("CONFIG_UNAVAILABLE","Audio configuration service unavailable"))else null
                    val request=resolved?.request ?: AudioRequest(purpose,language,selectedProfile,voice,speed,targetLanguage,params.optString("targetPackage",""),params.optString("output","CAPTIONS"),params.optString("originalAudio","KEEP"),outgoingProfile,
                        params.optString("outgoingVoiceId",if(outgoingProfile=="local-hybrid")snapshot?.optJSONObject("reading")?.optJSONObject(language)?.optString("voiceId") ?: "" else ""),
                        params.optDouble("outgoingSpeed",if(outgoingProfile=="local-hybrid")snapshot?.optJSONObject("reading")?.optJSONObject(language)?.optDouble("speed",1.0) ?: 1.0 else 1.0).toFloat(),params.optBoolean("interruptible",false),params.optBoolean("muted",false),
                        params.optJSONArray("history")?.let{turns->List(turns.length()){index->turns.getJSONObject(index).let{LiveHistoryTurn(it.getString("role"),it.getString("text"))}}} ?: emptyList(),params.opt("video") as? String)
                    if(purpose=="SPEAK")VoiceCatalog.select(request.language,request.voiceId)
                    if(request.interruptible || purpose=="LIVE_TALK") {
                        if(checkSelfPermission("android.permission.RECORD_AUDIO")!=PackageManager.PERMISSION_GRANTED)throw AudioFailure("PERMISSION_DENIED","Allow the audio engine to use the microphone")
                        if(!android.media.audiofx.AcousticEchoCanceler.isAvailable())throw AudioFailure("AEC_UNAVAILABLE","This device has no echo cancellation. Use turn-taking mode")
                    }
                    // An explicit session takes the microphone from passive wake listening.
                    val id=openSession(owner,request,params.optString("requestKey"),resolved?.metadata,null) { event -> send(reply,event.json()) }
                    sessionInfo(owner,id).put("generation",id).put("phase",runtime.status(owner,id).phase.name).apply {
                        if(purpose=="LIVE_TALK")put("connectTiming",JSONObject().put("configCacheHit",refreshed==null).put("configRefreshMs",refreshMs ?: JSONObject.NULL))
                    }
                }
                "audio.session.attach" -> { attachWake(uid,owner,reply,requestId,params.getString("sessionId"));return }
                "audio.session.append" -> {
                    runtime.append(owner,params.getString("sessionId"),params.getLong("index"),params.getString("text"));JSONObject()
                }
                "audio.session.finish" -> {
                    val id = params.getString("sessionId"); runtime.finish(owner,id)
                    JSONObject()
                }
                "audio.session.close" -> { runtime.close(owner,params.getString("sessionId")); JSONObject() }
                "audio.live.mute" -> {runtime.live(owner,params.getString("sessionId"),LiveAudioCommand.Mute(params.getBoolean("muted")));JSONObject()}
                "audio.live.text" -> {runtime.live(owner,params.getString("sessionId"),LiveAudioCommand.Text(params.getString("text")));JSONObject()}
                "audio.live.result" -> {runtime.live(owner,params.getString("sessionId"),LiveAudioCommand.Result(params.getString("offerId"),params.getString("afterInput"),params.getString("text")));JSONObject()}
                "audio.live.tool" -> {runtime.live(owner,params.getString("sessionId"),LiveAudioCommand.ToolResult(params.getString("callId"),params.getString("result")));JSONObject()}
                "audio.live.video" -> {runtime.live(owner,params.getString("sessionId"),LiveAudioCommand.SetVideo(params.getString("source")));JSONObject()}
                "audio.live.keyframe" -> {runtime.live(owner,params.getString("sessionId"),LiveAudioCommand.RequestKeyframe(params.getString("reason")));JSONObject()}
                "audio.live.context" -> {runtime.live(owner,params.getString("sessionId"),LiveAudioCommand.ContextNote(params.getString("text")));JSONObject()}
                "audio.live.standby" -> {runtime.live(owner,params.getString("sessionId"),LiveAudioCommand.SetStandby(params.getString("mode"),params.optString("callId").ifBlank{null}));JSONObject()}
                "audio.live.proactive" -> {runtime.live(owner,params.getString("sessionId"),LiveAudioCommand.ProactiveSpeak(params.getString("offerId"),params.getString("context"),params.getString("hook")));JSONObject()}
                "audio.live.snapshot" -> { snapshot(reply,requestId,owner,params.getString("sessionId"));return }
                "audio.session.status" -> { val id=params.getString("sessionId");val data=runtime.status(owner,id).json().getJSONObject("data");val info=sessionInfo(owner,id);info.keys().forEach{key->data.put(key,info.get(key))}
                    // Kept apart from the latest event: a Level never hides it, and a failed connect keeps it after Closed.
                    runtime.connectTiming(owner,id)?.let{data.put("connectTiming",timingJson(it))};data }
                else -> throw AudioFailure("METHOD_NOT_FOUND","Audio method is not implemented")
            }
            respond(reply,requestId,result)
        } catch (e: Exception) {
            if(message.data.getString("method","")=="audio.session.open")releaseUnclaimedPromotion()
            respondFailure(reply,requestId,e)
        }
    }
    /**
     * Opens a session and takes the foreground and microphone accounting it needs. [wakeCapture] is
     * the Ear's running capture when this session starts from a wake word; its audio opens the turn.
     */
    private fun openSession(owner: String,request: AudioRequest,requestKey: String,metadata: DictationSessionMetadata?,
        wakeCapture: StandbyVadEngine?,deliver: (AudioEvent)->Unit): String {
        val purpose=request.purpose
        val call=purpose=="CALL_TRANSLATE"
        val media=purpose in listOf("MEDIA_TRANSLATE","CALL_TRANSLATE")
        stopWakeListener()
        if(purpose=="SPEAK" || media || purpose=="LIVE_TALK")showPlaybackNotification(if(purpose=="LIVE_TALK")"Taku Live Talk" else if(call)"Taku is translating this call in both directions" else if(media)"Taku is translating video audio" else if(request.interruptible)"Taku is reading and listening for interruptions"else "Taku is reading",call || request.interruptible || purpose=="LIVE_TALK")
        RecordingCapture.setBusy(this, request.usesMicrophone() || runtime.microphoneBusy())
        openingWakeCapture=wakeCapture
        val id=try {runtime.open(owner,request,{ event -> main.post {
            if(purpose=="LIVE_TALK")recordLive(event)
            if(event.type=="Closed") RecordingCapture.setBusy(this, runtime.microphoneBusy())
            deliver(event)
            if(event.type=="Closed" && speechSession==event.sessionId){speechSession=null;endForeground()}
            else if(speechSession==event.sessionId)event.live?.let(::liveNotification)
        } },requestKey,metadata)}catch(e: Exception){wakeCapture?.stop();RecordingCapture.setBusy(this, runtime.microphoneBusy());if(speechSession==null)endForeground();throw e}finally{openingWakeCapture=null}
        RecordingCapture.setBusy(this, runtime.microphoneBusy())
        if(purpose=="LIVE_TALK")transitions.record("live","opened",if(wakeCapture!=null)"wake" else "request",id)
        if((purpose=="SPEAK" || media || purpose=="LIVE_TALK") && runtime.status(owner,id).phase!=AudioPhase.Closed)speechSession=id
        return id
    }

    /**
     * The wake word was heard: open Live Talk here, with the Ear's capture as its opening audio, and
     * tell Taku Agent once so it can attach for captions and tool calls. Nothing crosses a process
     * boundary before the conversation starts, so no token can expire on the way.
     */
    private fun upgradeWake(capture: StandbyVadEngine) {
        val w=WakeLive(SystemClock.elapsedRealtime())
        WakeCue.play(this)
        val snapshot=config
        val refusal=when {
            snapshot==null || !snapshot.optBoolean("enabled") || !snapshot.optBoolean("audioEnabled") -> "POLICY_DISABLED"
            liveProfile(snapshot)!=AudioProfiles.LIVE_MOSS || !mossConfigured(snapshot) -> "PROVIDER_NOT_CONFIGURED"
            checkSelfPermission("android.permission.RECORD_AUDIO")!=PackageManager.PERMISSION_GRANTED -> "PERMISSION_DENIED"
            !android.media.audiofx.AcousticEchoCanceler.isAvailable() -> "AEC_UNAVAILABLE"
            runtime.resources(WAKE_OWNER).busy -> "RESOURCE_BUSY"
            else -> null
        }
        if(refusal!=null) { capture.stop();wakeFailed(refusal,"");reconcileWake();return }
        val id=try {
            wakeLive=w
            openSession(WAKE_OWNER,AudioRequest("LIVE_TALK",profileId=AudioProfiles.LIVE_MOSS,video="none"),"wake-"+UUID.randomUUID(),null,capture) { event -> deliverWake(w,event) }
        } catch(error: Exception) {
            if(wakeLive===w)wakeLive=null
            wakeFailed((error as? AudioFailure)?.code ?: "AUDIO_UNAVAILABLE","")
            return
        }
        w.sessionId=id
        transitions.record("ear","hit","",id)
        if(runtime.status(WAKE_OWNER,id).phase==AudioPhase.Closed)return
        announceWake(w)
    }

    private fun wakeFailed(code: String,session: String) {
        EarDiagnostics.upgradeFailed(code)
        transitions.record("ear","upgrade_failed",code,session)
    }

    /** Routes a wake session's events to Taku Agent once attached; until then keeps them and answers tool calls. */
    private fun deliverWake(w: WakeLive,event: AudioEvent) {
        val live=event.live
        if(live is LiveAudioEvent.Connection && live.phase=="connected" && w.connectedAt==0L) {
            w.connectedAt=SystemClock.elapsedRealtime()
            val ms=w.connectedAt-w.hitAt
            EarDiagnostics.upgraded(ms)
            transitions.record("ear","upgraded","${ms}ms",w.sessionId)
        }
        if(event.type=="Closed") {
            if(w.connectedAt==0L)wakeFailed(event.reason.ifEmpty{"closed"},w.sessionId)
            if(wakeLive===w)wakeLive=null
        }
        val reply=w.reply
        if(reply!=null) { send(reply,event.json());return }
        if(event.type=="Level")return
        w.backlog.addLast(event)
        while(w.backlog.size>WAKE_BACKLOG)w.backlog.removeFirst()
        if(live is LiveAudioEvent.Tool) main.postDelayed({ answerUnattached(w,live) },UNATTACHED_TOOL_MS)
    }

    /**
     * Taku Agent did not attach in time: standby requests are applied here (the engine confirms them
     * itself); anything that needs the task service is told it is unavailable, and the talk goes on.
     */
    private fun answerUnattached(w: WakeLive,tool: LiveAudioEvent.Tool) {
        if(w.reply!=null || w.sessionId.isEmpty() || !w.answered.add(tool.callId))return
        runCatching {
            val mode=if(tool.action=="standby")runCatching{JSONObject(tool.args).optString("standbyMode")}.getOrDefault("") else ""
            if(mode in setOf("hot","cold","wake"))runtime.live(WAKE_OWNER,w.sessionId,LiveAudioCommand.SetStandby(mode,tool.callId))
            else runtime.live(WAKE_OWNER,w.sessionId,LiveAudioCommand.ToolResult(tool.callId,JSONObject().put("state","failed")
                .put("message","The task service is not available right now; keep talking with the user.").put("code","TASK_SERVICE_UNAVAILABLE").toString()))
        }
    }

    /** One-way, idempotent: Taku Agent attaches by session id; failing that, the talk continues unattached. */
    private fun announceWake(w: WakeLive) {
        val id=w.sessionId
        Thread({
            var accepted=false
            for(attempt in 0 until 2) {
                accepted=runCatching {
                    val result=contentResolver.call(android.net.Uri.parse("content://org.agentos.agent.home-assistant"),
                        "assistant/live-attach",JSONObject().put("sessionId",id).toString(),null)
                    JSONObject(result?.getString("result") ?: "{}").optBoolean("ok")
                }.getOrDefault(false)
                if(accepted)break
                runCatching { Thread.sleep(1_000) }
            }
            if(!accepted)main.post { if(wakeLive===w && w.reply==null) { EarDiagnostics.attachFailed();transitions.record("ear","attach_failed","",id) } }
        },"audio-live-attach").start()
    }

    /** `audio.session.attach`: Taku Agent takes over the wake session it was told about, and receives what it missed. */
    private fun attachWake(uid: Int,owner: String,reply: Messenger,requestId: String,id: String) {
        if(packageManager.getPackagesForUid(uid)?.contains("org.agentos.agent")!=true)throw AudioFailure("PERMISSION_DENIED","Only Taku Agent attaches wake sessions")
        val w=wakeLive?.takeIf { it.sessionId==id } ?: throw AudioFailure("SESSION_NOT_FOUND","No wake session is waiting")
        if(w.binder!=null && w.binder!==reply.binder)throw AudioFailure("SESSION_CHANGED","The wake session is already attached")
        if(w.binder==null) {
            runtime.transfer(WAKE_OWNER,owner,id)
            w.reply=reply;w.binder=reply.binder
            transitions.record("ear","attached","",id)
        }
        respond(reply,requestId,sessionInfo(owner,id).put("generation",id).put("phase",runtime.status(owner,id).phase.name))
        // Calls answered here while unattached are already settled; the rest are Taku Agent's now.
        while(w.backlog.isNotEmpty()) {
            val event=w.backlog.removeFirst()
            val tool=event.live as? LiveAudioEvent.Tool
            if(tool!=null && !w.answered.add(tool.callId))continue
            send(reply,event.json())
        }
    }

    private fun refresh(message: Message,owner: String) {
        val reply=message.replyTo
        val binder=reply.binder
        val requestId=message.data.getString("id","")
        val retained=Message.obtain(message)
        val operation=EngineConfig.Control(JSONObject().put("op","read"))
        val pending=PendingRead(operation)
        pendingReads.getOrPut(binder){mutableSetOf()}.add(pending)
        val began=SystemClock.elapsedRealtime()
        Thread({
            val result=runCatching{operation.use{it.execute()}}
            val elapsed=SystemClock.elapsedRealtime()-began
            main.post {
                pendingReads[binder]?.let { reads -> reads.remove(pending);if(reads.isEmpty())pendingReads.remove(binder) }
                try {
                    if(clients[binder]?.first==owner) {
                        val invalid=pending.failure ?: if(config==null)AudioFailure("CONFIG_UNAVAILABLE","Audio configuration service unavailable")else null
                        if(invalid!=null){releaseIfOpen(retained);respondFailure(reply,requestId,invalid)}
                        else result.fold({ snapshot ->
                        updateConfiguration(snapshot,updatePolicy=false)
                        receiveWithSnapshot(retained,config,elapsed)
                    },{releaseIfOpen(retained);respondFailure(reply,requestId,it as? AudioFailure ?: AudioFailure("CONFIG_UNAVAILABLE","Audio configuration service unavailable"))})
                    } else releaseIfOpen(retained)
                }finally{retained.recycle()}
            }
        },"audio-settings-read").start()
    }
    /**
     * One PNG of the screen the caller's MOSS-Live session is sharing, for a delegated task. The reply
     * carries a read-only pipe in `file`; pixels never travel as JSON. Refused unless that session is
     * sharing an unmasked screen, the device is unlocked and assistant screenshots are allowed.
     */
    private fun snapshot(reply: Messenger,requestId: String,owner: String,id: String) {
        val request=runtime.request(owner,id)
        if(request.purpose!="LIVE_TALK" || request.profileId!=AudioProfiles.LIVE_MOSS || runtime.status(owner,id).phase!=AudioPhase.Running)
            throw AudioFailure("SESSION_CHANGED","Live Talk is not running")
        if(!MossLiveDriver.screenShared)throw AudioFailure("SCREENSHOT_UNAVAILABLE","Share the screen in Live Talk first")
        if(getSystemService(android.app.KeyguardManager::class.java).isKeyguardLocked || !getSystemService(PowerManager::class.java).isInteractive)
            throw AudioFailure("DEVICE_LOCKED","Unlock the device first")
        if(android.provider.Settings.Secure.getInt(contentResolver,"assist_screenshot_enabled",1)==0)
            throw AudioFailure("SCREENSHOT_UNAVAILABLE","Assistant screenshots are turned off")
        Thread({
            try {
                val file=LiveVideoIo.snapshot(this)
                main.post {
                    try {
                        reply.send(Message.obtain(null,1).apply { data=Bundle().apply {
                            putString("json",JSONObject().put("protocol","taku/0.1").put("type","response").put("id",requestId).put("ok",true)
                                .put("result",JSONObject().put("format","png")).toString())
                            putParcelable("file",file)
                        } })
                    } catch(_: RemoteException) { } finally { runCatching { file.close() } }
                }
            } catch(e: Exception) { main.post { respondFailure(reply,requestId,e) } }
        },"audio-live-snapshot").start()
    }
    private fun respond(reply: Messenger,id: String,result: JSONObject) {
        send(reply,JSONObject().put("protocol","taku/0.1").put("type","response").put("id",id).put("ok",true).put("result",result))
    }
    private fun respondFailure(reply: Messenger,id: String,error: Throwable) {
        send(reply,JSONObject().put("protocol","taku/0.1").put("type","response").put("id",id).put("ok",false)
            .put("error",JSONObject().put("code",(error as? AudioFailure)?.code ?: "INVALID_REQUEST").put("message",(error as? AudioFailure)?.message ?: "Audio request did not complete").put("retryable",false)))
    }
    private fun sessionInfo(owner: String,id: String): JSONObject {
        val request=runtime.request(owner,id)
        return JSONObject().put("sessionId",id).put("purpose",request.purpose).put("language",request.language)
            .put("profileId",request.profileId).put("processing",if(request.purpose=="LIVE_TALK")"CLOUD_AUDIO" else if(request.purpose=="LEGACY_REALTIME")"EXTERNAL_LEGACY" else if(request.purpose=="CALL_TRANSLATE")if(request.profileId in AudioProfiles.fal || request.outgoingProfileId in AudioProfiles.fal)"CLOUD_AUDIO" else "CLOUD_TEXT" else if(request.profileId=="local-hybrid")"CLOUD_TEXT" else if(request.purpose in listOf("MEDIA_TRANSLATE","CALL_TRANSLATE"))"CLOUD_AUDIO" else "LOCAL_ONLY")
            .put("voiceId",if(request.purpose=="SPEAK")VoiceCatalog.select(request.language,request.voiceId).id else if(request.profileId=="fal-grok")request.voiceId.ifBlank{"eve"} else if(request.profileId=="local-hybrid")VoiceCatalog.select(request.targetLanguage,request.voiceId).id else "").put("speed",request.speed).put("interruptible",request.interruptible)
            .put("outgoingProfileId",request.outgoingProfileId).put("outgoingProcessing",if(request.outgoingProfileId=="local-hybrid")"CLOUD_TEXT" else "CLOUD_AUDIO").put("outgoingVoiceId",if(request.outgoingProfileId=="fal-grok")request.outgoingVoiceId.ifBlank{"eve"}else if(request.outgoingProfileId=="local-hybrid")VoiceCatalog.select(request.language,request.outgoingVoiceId).id else "").put("outgoingSpeed",request.outgoingSpeed)
            .put("targetLanguage",request.targetLanguage).put("targetPackage",request.targetPackage).put("output",request.output).put("originalAudio",request.originalAudio)
            .putDictation(runtime.dictationMetadata(owner,id),request.profileId,request.language,runtime.drainDeadlineMonotonicMs(owner,id))
    }
    private fun releaseIfOpen(message: Message) { if(message.data.getString("method","")=="audio.session.open")releaseUnclaimedPromotion() }
    private val promotionTimeout=Runnable { releaseUnclaimedPromotion() }
    /**
     * A promotion no Live Talk session has claimed (open refused before a session existed, the bind
     * failed, or the client went away) leaves the foreground, so no listening notification or started
     * service outlives it. A running speech or Live session keeps the foreground it owns.
     */
    private fun releaseUnclaimedPromotion() {
        main.removeCallbacks(promotionTimeout)
        if(speechSession==null && synchronized(foregroundLock){foreground!=null})endForeground()
    }
    private fun promoteLiveForeground(camera: Boolean, projection: Boolean) {
        val notifications=getSystemService(android.app.NotificationManager::class.java)
        notifications.createNotificationChannel(android.app.NotificationChannel("audio-reading","Read aloud",android.app.NotificationManager.IMPORTANCE_LOW))
        synchronized(foregroundLock) {
            val active=foreground ?: foregroundNotification("Taku Live Talk",LIVE_LISTENING,true).also {
                foreground=it;foregroundTitle="Taku Live Talk";liveStandbyText=LIVE_LISTENING;liveVideoText=null
            }
            foregroundMicrophone=true
            foregroundCamera=camera
            foregroundProjection=projection
            val started=runCatching { startForeground(100,active,foregroundTypes()) }.isSuccess
            if(!started) {
                foregroundCamera=false;foregroundProjection=false
                val micStarted=runCatching { startForeground(100,active,foregroundTypes()) }.isSuccess
                if(!micStarted) {
                    foregroundMicrophone=false
                    runCatching { startForeground(100,active,foregroundTypes()) }
                }
            }
        }
        if(speechSession==null) { main.removeCallbacks(promotionTimeout); main.postDelayed(promotionTimeout,PROMOTION_GRACE_MS) }
    }
    private fun showPlaybackNotification(title: String,microphone: Boolean=false) {
        val notifications=getSystemService(android.app.NotificationManager::class.java)
        notifications.createNotificationChannel(android.app.NotificationChannel("audio-reading","Read aloud",android.app.NotificationManager.IMPORTANCE_LOW))
        val live=title=="Taku Live Talk"
        val notification=foregroundNotification(title,if(live)LIVE_LISTENING else "Tap to stop",live)
        synchronized(foregroundLock) {
            foreground=notification;foregroundTitle=title;foregroundMicrophone=microphone;foregroundCamera=false;foregroundProjection=false
            liveStandbyText=LIVE_LISTENING;liveVideoText=null
            startForeground(100,notification,foregroundTypes())
        }
    }
    private fun foregroundNotification(title: String,text: String,live: Boolean): android.app.Notification {
        val stop=android.app.PendingIntent.getBroadcast(this,1,Intent("org.agentos.audio.STOP_PLAYBACK").setPackage(packageName),android.app.PendingIntent.FLAG_IMMUTABLE or android.app.PendingIntent.FLAG_UPDATE_CURRENT)
        // Live Talk keeps running on the lock screen; its notification shows only non-private status there.
        return android.app.Notification.Builder(this,"audio-reading").setSmallIcon(android.R.drawable.ic_lock_silent_mode_off)
            .setContentTitle(title).setContentText(text).setOngoing(true).setOnlyAlertOnce(true)
            .setVisibility(if(live)android.app.Notification.VISIBILITY_PUBLIC else android.app.Notification.VISIBILITY_PRIVATE)
            .addAction(android.app.Notification.Action.Builder(null,"Stop",stop).build()).build()
    }
    /** Guards the foreground notification and its types; the video thread and the main thread both change them. */
    private val foregroundLock=Any()
    private var foreground: android.app.Notification?=null
    private var foregroundTitle=""
    private var foregroundMicrophone=false
    private var foregroundCamera=false
    private var foregroundProjection=false
    private var liveStandbyText=LIVE_LISTENING
    private var liveVideoText: String?=null
    private fun foregroundTypes()=android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK or
        (if(foregroundMicrophone)android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE else 0) or
        (if(foregroundCamera)android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA else 0) or
        (if(foregroundProjection)android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION else 0)
    /** Leaves the foreground; afterwards no late video callback can bring the notification back. */
    private fun endForeground() {
        if(wakeArmed && !destroying) { showWakeNotification();main.removeCallbacks(wakeTick);main.post(wakeTick);return }
        synchronized(foregroundLock) {
            foreground=null;foregroundCamera=false;foregroundProjection=false;liveVideoText=null
            stopForeground(STOP_FOREGROUND_REMOVE)
        }
        stopSelf()
    }
    /**
     * Adds the camera or media-projection foreground type only while that capture runs and drops it
     * as soon as it stops. Once the session's foreground has ended this never starts it again: a
     * request to add a type fails, and a request to drop one is a no-op.
     */
    override fun videoForeground(camera: Boolean,projection: Boolean) {
        synchronized(foregroundLock) {
            if(foreground==null || speechSession==null) {
                if(camera || projection)throw AudioFailure("SESSION_CHANGED","Live Talk has ended")
                return
            }
            foregroundCamera=camera;foregroundProjection=projection
            try { startForeground(100,foreground!!,foregroundTypes()) }
            catch(e: Exception) {
                foregroundCamera=false;foregroundProjection=false
                runCatching { startForeground(100,foreground!!,foregroundTypes()) }
                if(camera || projection)throw AudioFailure("PERMISSION_DENIED","Video capture is not allowed right now")
            }
        }
    }
    /** Keeps the lock-screen notification true to what Live Talk is doing, without private content. */
    private fun liveNotification(event: LiveAudioEvent) {
        synchronized(foregroundLock) {
            if(foreground==null || foregroundTitle!="Taku Live Talk")return
            when(event) {
                is LiveAudioEvent.Standby -> liveStandbyText=when {
                    event.state==LiveStandbyPolicy.HOT -> "Standing by · speak to continue"
                    event.state==LiveStandbyPolicy.COLD && event.reason=="call" -> "Paused for a call"
                    event.state==LiveStandbyPolicy.COLD && event.reason=="media" -> "Paused while media plays"
                    event.state==LiveStandbyPolicy.COLD -> "Standing by on this phone · speak to reconnect"
                    else -> LIVE_LISTENING
                }
                is LiveAudioEvent.Video -> liveVideoText=if(!event.active)null else if(event.source=="camera")"Camera on" else "Sharing your screen"
                else -> return
            }
            val notification=foregroundNotification(foregroundTitle,listOfNotNull(liveVideoText,liveStandbyText).joinToString(" · "),true)
            foreground=notification
            runCatching { getSystemService(android.app.NotificationManager::class.java).notify(100,notification) }
        }
    }
    private fun capabilities(uid: Int,owner: String,filter: JSONObject,snapshot: JSONObject?=config): JSONObject {
        val dictationView=dictationResolver.inspect(snapshot ?: JSONObject())
        val scoped=filter.has("settingsScope")
        val selectedPurpose=filter.optString("purpose",if(scoped)"DICTATION"else "")
        val scopedLanguage=dictationView.toJson().optString("resolvedLanguage","")
        val dictationBackends=mutableMapOf<String,List<DictationBackendStatus>>()
        val models = ModelResources.root(this)
        val languages = org.json.JSONArray()
        val installedLanguages=mutableSetOf<String>()
        for ((language,path) in listOf("zh-CN" to "asr-zh","en-US" to "asr")) {
            if(ModelResources.ready(models,language)){languages.put(language);installedLanguages.add(language)}
        }
        val voices=org.json.JSONArray()
        val ttsReady=ModelResources.ttsReady(models)
        for(voice in VoiceCatalog.voices)voices.put(JSONObject().put("id",voice.id).put("language",voice.language).put("label",voice.label))
        val fal=snapshot?.optJSONObject("fal")?.optBoolean("configured")==true
        val routing=checkSelfPermission("android.permission.MODIFY_AUDIO_ROUTING")==PackageManager.PERMISSION_GRANTED
        val mediaProfiles=org.json.JSONArray()
        for(profile in AudioProfiles.media) {
            val hybrid=profile=="local-hybrid"
            mediaProfiles.put(JSONObject().put("id",profile).put("processing",if(hybrid)"CLOUD_TEXT" else "CLOUD_AUDIO").put("experimental",true)
                .put("languages",org.json.JSONArray(if(hybrid)listOf("en-US","zh-CN")else listOf("en-US","zh-CN","ja-JP","ko-KR")))
                .put("purposes",org.json.JSONArray(if(profile=="fal-whisper")listOf("MEDIA_TRANSLATE")else listOf("MEDIA_TRANSLATE","CALL_TRANSLATE")))
                .put("outputs",org.json.JSONArray(if(profile=="fal-whisper")listOf("CAPTIONS")else listOf("CAPTIONS","SPEECH")))
                .put("requiresTextModel",hybrid || profile=="fal-whisper")
                .put("configured",if(hybrid)snapshot!=null else fal).put("routingGranted",routing).put("sourceTranscript",profile!="fal-kotoba")
                .put("asrResourcesReady",if(hybrid)languages.length()==2 else true).put("ttsResourcesReady",if(hybrid)ttsReady else true)
                .put("voices",org.json.JSONArray(if(hybrid)VoiceCatalog.voices.map{it.id}else if(profile=="fal-grok")AudioProfiles.grokVoices.keys.toList() else emptyList<String>())))
        }
        val resource=runtime.resources(owner)
        val permissions=JSONObject()
        for(name in listOf("RECORD_AUDIO","CAMERA","CAPTURE_AUDIO_OUTPUT","CAPTURE_VIDEO_OUTPUT","MODIFY_AUDIO_ROUTING","CALL_AUDIO_INTERCEPTION","POST_NOTIFICATIONS"))permissions.put(name,checkSelfPermission("android.permission.$name")==PackageManager.PERMISSION_GRANTED)
        val mode=getSystemService(android.media.AudioManager::class.java).mode
        val inCall=mode==android.media.AudioManager.MODE_IN_CALL || mode==android.media.AudioManager.MODE_IN_COMMUNICATION
        val common=mutableListOf<String>()
        if(snapshot==null)common.add("CONFIG_UNAVAILABLE")
        else {
            if(!snapshot.optBoolean("enabled") || !snapshot.optBoolean("audioEnabled"))common.add("POLICY_DISABLED")
            if(!authorizedConsumer(uid,snapshot))common.add("CONSUMER_NOT_AUTHORIZED")
        }
        if(resource.busy)common.add("RESOURCE_BUSY")
        if((uid==0 || uid==2000) && !AudioHostActivity.visible)common.add("HOST_REQUIRED")
        val availability=org.json.JSONArray()
        for(purpose in listOf("DICTATION","SPEAK","MEDIA_TRANSLATE","CALL_TRANSLATE","LIVE_TALK")) {
            if(selectedPurpose.isNotEmpty() && selectedPurpose!=purpose)continue
            val media=purpose in listOf("MEDIA_TRANSLATE","CALL_TRANSLATE")
            val profiles=if(purpose=="LIVE_TALK")listOf(liveProfile(snapshot)) else if(media)AudioProfiles.media else if(purpose=="DICTATION")AudioProfiles.dictation.keys else listOf("kokoro")
            for(profile in profiles) {
                if(purpose=="CALL_TRANSLATE" && profile=="fal-whisper")continue
                val supported=if(purpose=="DICTATION")AudioProfiles.dictation.getValue(profile).languages else if(media && profile!="local-hybrid")listOf("en-US","zh-CN","ja-JP","ko-KR")else listOf("en-US","zh-CN")
                val inputs=if(scoped && purpose=="DICTATION")listOf(scopedLanguage)else if(filter.has("language"))listOf(filter.getString("language"))else supported
                val outputs=if(!media)listOf("")else if(purpose=="CALL_TRANSLATE")listOf("SPEECH")else if(profile=="fal-whisper")listOf("CAPTIONS")else listOf("CAPTIONS","SPEECH")
                for(language in inputs)for(output in outputs) {
                    val reasons=common.toMutableList();val required=mutableListOf<String>()
                    val dictationStatus=if(purpose=="DICTATION") {
                        val statuses=if(scoped)dictationView.backends else dictationBackends.getOrPut(language){dictationResolver.inspect(language,snapshot ?: JSONObject())}
                        statuses.first{it.profileId==profile}
                    }else null
                    if(dictationStatus!=null)reasons.addAll(dictationStatus.unavailableReasons)
                    else if(language !in supported)reasons.add("UNSUPPORTED_LANGUAGE")
                    if(purpose=="DICTATION" || purpose=="CALL_TRANSLATE" || purpose=="LIVE_TALK")required.add("RECORD_AUDIO")
                    if(purpose=="LIVE_TALK" && !android.media.audiofx.AcousticEchoCanceler.isAvailable())reasons.add("AEC_UNAVAILABLE")
                    if(media){required.add("CAPTURE_AUDIO_OUTPUT");required.add("MODIFY_AUDIO_ROUTING")}
                    if(purpose=="CALL_TRANSLATE")required.add("CALL_AUDIO_INTERCEPTION")
                    val missing=required.filter{!permissions.optBoolean(it)}
                    if(missing.isNotEmpty())reasons.add("PERMISSION_DENIED")
                    if(inCall && purpose!="CALL_TRANSLATE")reasons.add("CALL_IN_PROGRESS")
                    if(!inCall && purpose=="CALL_TRANSLATE")reasons.add("CALL_UNAVAILABLE")
                    val needsAsr=profile=="local-hybrid"
                    val needsTts=purpose=="SPEAK" || profile=="local-hybrid" && output=="SPEECH"
                    val modelReady=if(dictationStatus!=null)"MODEL_MISSING" !in dictationStatus.unavailableReasons else (!needsAsr || language in installedLanguages) && (!needsTts || ttsReady)
                    if(dictationStatus==null && language in supported && !modelReady)reasons.add("MODEL_MISSING")
                    val textConfigured=snapshot?.optBoolean("textTranslationConfigured")==true
                    val configured=when {
                        profile in AudioProfiles.fal -> fal
                        profile==AudioProfiles.LIVE_GEMINI -> geminiConfigured(snapshot)
                        profile==AudioProfiles.LIVE_MOSS -> mossConfigured(snapshot)
                        profile=="local-hybrid" -> textConfigured
                        else -> true
                    }
                    if(dictationStatus==null && !configured && (purpose=="LIVE_TALK" || profile in AudioProfiles.fal))reasons.add("PROVIDER_NOT_CONFIGURED")
                    if(media && profile in listOf("local-hybrid","fal-whisper") && !textConfigured)reasons.add("TEXT_MODEL_NOT_CONFIGURED")
                    val row=JSONObject().put("purpose",purpose).put("profileId",profile).put("language",language).put("output",output)
                        .put("registered",true).put("configured",configured).put("modelResourcesReady",modelReady)
                        .put("available",reasons.isEmpty()).put("unavailableReasons",org.json.JSONArray(reasons)).put("missingPermissions",org.json.JSONArray(missing))
                        .put("requiredPermissions",org.json.JSONArray(required)).put("sourceChecked",false).put("requiresActiveSource",media)
                    if(dictationStatus!=null)row.put("processing",dictationStatus.processing).put("maxCaptureMs",dictationStatus.maxCaptureMs ?: JSONObject.NULL).put("drainTimeoutMs",dictationStatus.drainTimeoutMs)
                    availability.put(row)
                }
            }
        }
        val interruption=JSONObject().put("registered",true).put("experimental",true).put("echoCancelerAvailable",android.media.audiofx.AcousticEchoCanceler.isAvailable())
            .put("requiresMicrophone",true).put("readyRecognitionLanguages",languages).put("qualityVerified",false)
        return JSONObject().put("speechInterruption",interruption).put("availability",availability).put("permissions",permissions).put("consumerAuthorized",authorizedConsumer(uid,snapshot))
            .put("dictation",JSONObject().put("assistant-entry",dictationView.toJson()))
            .put("live",JSONObject().put("configured",liveConfigured(snapshot)).put("profileId",liveProfile(snapshot)).put("echoCancelerAvailable",android.media.audiofx.AcousticEchoCanceler.isAvailable()).put("qualityVerified",false)
                .put("video",JSONObject().put("providers",org.json.JSONArray().put(AudioProfiles.LIVE_MOSS))
                    .put("screen",if(checkSelfPermission(LiveVideoIo.CAPTURE_VIDEO_OUTPUT)==PackageManager.PERMISSION_GRANTED)"system" else "consent")
                    .put("cameraPermission",checkSelfPermission("android.permission.CAMERA")==PackageManager.PERMISSION_GRANTED)))
            .put("resourceState",JSONObject().put("busy",resource.busy).put("purpose",resource.purpose).put("profileId",resource.profileId).put("phase",resource.phase?.name ?: "Idle")
                .put("ownedByCaller",resource.ownedByCaller).put("previousRestoreConfirmed",resource.previousRestoreConfirmed ?: JSONObject.NULL))
            .put("availabilityScope","Local prerequisites only; source, remote authorization and connectivity are checked at open")
            .put("purposes",org.json.JSONArray().put("DICTATION").put("SPEAK").put("MEDIA_TRANSLATE").put("CALL_TRANSLATE").put("LIVE_TALK"))
            .put("ttsResourcesReady",ttsReady).put("voices",voices).put("readingDefaults",snapshot?.optJSONObject("reading") ?: JSONObject()).put("systemRevision",snapshot?.optLong("systemRevision") ?: 0).put("audioRevision",snapshot?.optLong("audioRevision") ?: 0)
            .put("languages",languages).put("profileId","zipformer").put("processing","LOCAL_ONLY")
            .put("configured",snapshot != null).put("enabled",snapshot?.optBoolean("enabled") == true && snapshot?.optBoolean("audioEnabled") == true)
            .put("resourcesReady",languages.length()>0).put("falConfigured",fal).put("mediaRoutingGranted",routing)
            .put("falRealtimeAvailable",fal && routing).put("mediaProfiles",mediaProfiles)
            .put("callRouting",JSONObject(PlatformCallCapture.capabilities(this))).put("callExperimental",true)
            .put("defaultMediaProfile","fal-${snapshot?.optJSONObject("fal")?.optString("model","kotoba") ?: "kotoba"}")
    }
    private fun send(reply: Messenger, json: JSONObject) { try {
        reply.send(Message.obtain(null,1).apply { data = Bundle().apply { putString("json",json.toString()) } })
    } catch (_: RemoteException) { main.post { disconnect(reply.binder) } } }
    private fun disconnect(binder: IBinder) {
        pendingReads.remove(binder)?.forEach{it.operation.close()}
        clients.remove(binder)?.let { (owner,death) -> runtime.disconnect(owner); binder.unlinkToDeath(death,0) }
    }
    override fun onDestroy() { transitions.record("engine","stopped",if(wakeArmed)"wake_armed" else "idle");destroying=true;disarmWake(forget=false);endForeground();unregisterReceiver(hostClosed);AudioCliHost.unregister(cli);cli.close();configuration.close(); runtime.revoke("SERVICE_STOPPED"); RecordingCapture.setBusy(this, runtime.microphoneBusy()); clients.keys.toList().forEach(::disconnect)
        if(liveHttpCreated) { liveHttp.dispatcher.executorService.shutdown(); liveHttp.connectionPool.evictAll() }
        super.onDestroy() }
}
