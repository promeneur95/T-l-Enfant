package fr.promeneur.telenfant

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.media.AudioManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import org.json.JSONObject
import org.webrtc.AudioSource
import org.webrtc.AudioTrack
import org.webrtc.Camera2Enumerator
import org.webrtc.CameraVideoCapturer
import org.webrtc.DefaultVideoDecoderFactory
import org.webrtc.DefaultVideoEncoderFactory
import org.webrtc.EglBase
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.RtpReceiver
import org.webrtc.RtpTransceiver
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import org.webrtc.SurfaceTextureHelper
import org.webrtc.SurfaceViewRenderer
import org.webrtc.VideoCapturer
import org.webrtc.VideoSource
import org.webrtc.VideoTrack
import java.util.concurrent.Executors

/**
 * Appel vidéo bidirectionnel, caméra et micro des deux côtés.
 *
 * Volontairement JAMAIS discret : sur le téléphone de l'enfant, l'appel s'ouvre en plein écran
 * avec une sonnerie forte, affiche en grand qui appelle, et laisse l'aperçu de sa propre caméra visible.
 * Android montre en plus son indicateur (point vert) dès que la caméra ou le micro s'active.
 *
 * Transport : connexion directe chiffrée (WebRTC). La mise en relation (SDP, ICE) passe par le relais n8n
 * déjà utilisé ; le code de suivi sert de secret partagé et de canal.
 */

/** Notification « appel entrant » plein écran : ouvre l'appel même quand le téléphone dort (comme un appel normal). */
object CallNotifier {
    private const val CHANNEL = "appel"
    private const val NOTIF_ID = 91

    fun incoming(c: Context, fromName: String) {
        val nm = c.getSystemService(NotificationManager::class.java) ?: return
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL, "Appel vidéo", NotificationManager.IMPORTANCE_HIGH).apply {
                description = "Appel vidéo d'un parent"
                setBypassDnd(true)
            }
        )
        val i = Intent(c, VideoCallActivity::class.java)
            .setAction("incoming")
            .putExtra(VideoCallActivity.EXTRA_MODE, VideoCallActivity.MODE_CALLEE)
            .putExtra(VideoCallActivity.EXTRA_NAME, fromName)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        val pi = PendingIntent.getActivity(
            c, 0, i, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val n = Notification.Builder(c, CHANNEL)
            .setContentTitle("📹 Appel vidéo")
            .setContentText("$fromName veut te voir et te parler")
            .setSmallIcon(android.R.drawable.sym_action_call)
            .setCategory(Notification.CATEGORY_CALL)
            .setOngoing(true)
            .setAutoCancel(true)
            .setFullScreenIntent(pi, true)
            .build()
        try { nm.notify(NOTIF_ID, n) } catch (_: Exception) {}
        // En plus de la notification plein écran, on tente l'ouverture directe
        try { c.startActivity(i) } catch (_: Exception) {}
    }

    fun clear(c: Context) {
        try { c.getSystemService(NotificationManager::class.java)?.cancel(NOTIF_ID) } catch (_: Exception) {}
    }
}

/**
 * Signalisation d'appel sur le relais n8n : messages chiffrés sur un canal dédié,
 * chaque camp ignore ses propres messages grâce au champ « from ».
 */
class CallSignaling(private val code: String, private val myRole: String) {
    private val topic = Tracker.topic(code) + "v"
    private val io = Executors.newSingleThreadExecutor()
    private var since = "2m"
    @Volatile private var running = false

    fun send(msg: JSONObject) {
        msg.put("from", myRole)
        io.execute { try { Tracker.post(code, topic, msg) } catch (_: Exception) {} }
    }

    /** Boucle de lecture (toutes les ~1,2 s) ; [onMsg] est appelé sur le fil principal. */
    fun start(onMsg: (JSONObject) -> Unit) {
        if (running) return
        running = true
        val main = Handler(Looper.getMainLooper())
        Thread {
            while (running) {
                try {
                    val events = Tracker.pollEvents(code, topic, since)
                    for ((id, m) in events) {
                        if (id.isNotEmpty()) since = id
                        if (m.optString("from") == myRole) continue
                        main.post { if (running) onMsg(m) }
                    }
                } catch (_: Exception) {}
                try { Thread.sleep(1200) } catch (_: InterruptedException) { break }
            }
        }.start()
    }

    fun stop() { running = false }
}

class VideoCallActivity : Activity() {

    companion object {
        const val EXTRA_MODE = "mode"
        const val EXTRA_NAME = "name"
        const val MODE_CALLER = "caller"
        const val MODE_CALLEE = "callee"
        private var factoryInited = false

        /** Côté enfant : déclenche l'appel entrant (plein écran + sonnerie). */
        fun ring(c: Context) {
            val name = Store.contacts(c).firstOrNull { it.sos }?.name ?: "Un parent"
            Wake.hold(c, 60_000L)
            CallNotifier.incoming(c.applicationContext, name)
        }
    }

    private val main = Handler(Looper.getMainLooper())
    private lateinit var mode: String
    private lateinit var code: String
    private lateinit var signaling: CallSignaling

    private var eglBase: EglBase? = null
    private var factory: PeerConnectionFactory? = null
    private var pc: PeerConnection? = null
    private var capturer: VideoCapturer? = null
    private var videoSource: VideoSource? = null
    private var audioSource: AudioSource? = null
    private var localVideo: VideoTrack? = null
    private var localAudio: AudioTrack? = null
    private var surfaceHelper: SurfaceTextureHelper? = null

    private lateinit var remoteView: SurfaceViewRenderer
    private lateinit var localView: SurfaceViewRenderer
    private lateinit var status: TextView

    private var callId = ""
    private var remoteSet = false
    private var ended = false
    private var connected = false
    private val pendingIce = ArrayList<IceCandidate>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setShowWhenLocked(true)
        setTurnScreenOn(true)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        CallNotifier.clear(this)

        mode = intent.getStringExtra(EXTRA_MODE) ?: MODE_CALLER
        val fromName = intent.getStringExtra(EXTRA_NAME) ?: "Parent"
        code = if (mode == MODE_CALLER) Store.parentCode(this) else Store.trackingCode(this)
        if (code.isBlank()) { Toast.makeText(this, "Code de suivi manquant", Toast.LENGTH_LONG).show(); finish(); return }

        buildUi(if (mode == MODE_CALLEE) "📹 $fromName veut te voir" else "Appel en cours…")

        // Côté enfant : sonnerie forte jusqu'à la connexion (overt pour l'entourage)
        if (mode == MODE_CALLEE) { try { Ringer.ring(this, 45) } catch (_: Exception) {} }

        signaling = CallSignaling(code, if (mode == MODE_CALLER) "p" else "e")
        callId = if (mode == MODE_CALLER) System.currentTimeMillis().toString() else ""

        if (!setupWebRtc()) { toast("Caméra/micro indisponible"); finish(); return }
        signaling.start { onSignal(it) }

        if (mode == MODE_CALLER) {
            wakeChildBySms()
            createOffer()
        }
        // Délai de garde : sans connexion au bout de 45 s, on abandonne proprement
        main.postDelayed({ if (!connected && !ended) { toast("Pas de réponse"); hangUp() } }, 45_000L)
    }

    private fun buildUi(initial: String) {
        val root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        remoteView = SurfaceViewRenderer(this)
        root.addView(remoteView, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        localView = SurfaceViewRenderer(this)
        root.addView(localView, FrameLayout.LayoutParams(Ui.dp(this, 110), Ui.dp(this, 150)).apply {
            gravity = Gravity.TOP or Gravity.END
            topMargin = Ui.dp(this@VideoCallActivity, 24); marginEnd = Ui.dp(this@VideoCallActivity, 16)
        })
        status = Ui.text(this, initial, 18f, Color.WHITE, true).apply {
            gravity = Gravity.CENTER
            setBackgroundColor(0x88000000.toInt())
            setPadding(0, Ui.dp(context, 12), 0, Ui.dp(context, 12))
        }
        root.addView(status, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { gravity = Gravity.TOP })

        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(Ui.dp(context, 16), Ui.dp(context, 16), Ui.dp(context, 16), Ui.dp(context, 24))
        }
        bar.addView(Ui.button(this, "📷 Changer", Ui.GREY, 16f) { switchCamera() },
            LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { marginEnd = Ui.dp(this@VideoCallActivity, 8) })
        bar.addView(Ui.button(this, "📵 Raccrocher", Ui.RED, 16f) { hangUp() },
            LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        root.addView(bar, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { gravity = Gravity.BOTTOM })
        setContentView(root)
    }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_LONG).show()

    // ---------- WebRTC ----------
    private fun iceServers(): List<PeerConnection.IceServer> {
        val list = mutableListOf(
            PeerConnection.IceServer.builder("stun:stun.l.google.com:19302").createIceServer(),
            PeerConnection.IceServer.builder("stun:stun1.l.google.com:19302").createIceServer(),
        )
        val turn = Store.turnUrl(this)
        if (turn.isNotBlank()) {
            list += PeerConnection.IceServer.builder(turn)
                .setUsername(Store.turnUser(this)).setPassword(Store.turnPass(this)).createIceServer()
        }
        return list
    }

    private fun setupWebRtc(): Boolean {
        try {
            if (!factoryInited) {
                PeerConnectionFactory.initialize(
                    PeerConnectionFactory.InitializationOptions.builder(applicationContext).createInitializationOptions()
                )
                factoryInited = true
            }
            val egl = EglBase.create(); eglBase = egl
            remoteView.init(egl.eglBaseContext, null)
            localView.init(egl.eglBaseContext, null)
            localView.setZOrderMediaOverlay(true)
            localView.setMirror(true)

            val f = PeerConnectionFactory.builder()
                .setVideoEncoderFactory(DefaultVideoEncoderFactory(egl.eglBaseContext, true, true))
                .setVideoDecoderFactory(DefaultVideoDecoderFactory(egl.eglBaseContext))
                .createPeerConnectionFactory()
            factory = f

            val cfg = PeerConnection.RTCConfiguration(iceServers()).apply {
                sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
                continualGatheringPolicy = PeerConnection.ContinualGatheringPolicy.GATHER_CONTINUALLY
            }
            pc = f.createPeerConnection(cfg, pcObserver) ?: return false

            val cap = createCapturer() ?: return false
            capturer = cap
            val helper = SurfaceTextureHelper.create("capture", egl.eglBaseContext); surfaceHelper = helper
            val vs = f.createVideoSource(false); videoSource = vs
            cap.initialize(helper, applicationContext, vs.capturerObserver)
            cap.startCapture(1280, 720, 30)
            localVideo = f.createVideoTrack("v0", vs).apply { addSink(localView) }
            val aSrc = f.createAudioSource(MediaConstraints()); audioSource = aSrc
            localAudio = f.createAudioTrack("a0", aSrc)
            pc?.addTrack(localVideo, listOf("s0"))
            pc?.addTrack(localAudio, listOf("s0"))

            val am = getSystemService(AudioManager::class.java)
            try { am?.mode = AudioManager.MODE_IN_COMMUNICATION; am?.isSpeakerphoneOn = true } catch (_: Exception) {}
            return true
        } catch (e: Exception) {
            return false
        }
    }

    private fun createCapturer(): VideoCapturer? {
        val en = Camera2Enumerator(this)
        val names = en.deviceNames
        names.firstOrNull { en.isFrontFacing(it) }?.let { return en.createCapturer(it, null) }
        names.firstOrNull()?.let { return en.createCapturer(it, null) }
        return null
    }

    private fun switchCamera() {
        (capturer as? CameraVideoCapturer)?.switchCamera(null)
    }

    private val pcObserver = object : PeerConnection.Observer {
        override fun onIceCandidate(c: IceCandidate) {
            signaling.send(JSONObject().put("t", "ice").put("call", callId)
                .put("mid", c.sdpMid).put("idx", c.sdpMLineIndex).put("cand", c.sdp))
        }
        override fun onAddTrack(receiver: RtpReceiver?, streams: Array<out MediaStream>?) {
            (receiver?.track() as? VideoTrack)?.let { t -> main.post { t.addSink(remoteView) } }
        }
        override fun onTrack(transceiver: RtpTransceiver?) {
            (transceiver?.receiver?.track() as? VideoTrack)?.let { t -> main.post { t.addSink(remoteView) } }
        }
        override fun onIceConnectionChange(s: PeerConnection.IceConnectionState?) {
            main.post {
                when (s) {
                    PeerConnection.IceConnectionState.CONNECTED,
                    PeerConnection.IceConnectionState.COMPLETED -> onConnected()
                    PeerConnection.IceConnectionState.FAILED,
                    PeerConnection.IceConnectionState.CLOSED -> if (connected) hangUp()
                    PeerConnection.IceConnectionState.DISCONNECTED -> status.text = "Reconnexion…"
                    else -> {}
                }
            }
        }
        override fun onIceCandidatesRemoved(c: Array<out IceCandidate>?) {}
        override fun onSignalingChange(s: PeerConnection.SignalingState?) {}
        override fun onIceGatheringChange(s: PeerConnection.IceGatheringState?) {}
        override fun onIceConnectionReceivingChange(b: Boolean) {}
        override fun onAddStream(s: MediaStream?) {}
        override fun onRemoveStream(s: MediaStream?) {}
        override fun onDataChannel(d: org.webrtc.DataChannel?) {}
        override fun onRenegotiationNeeded() {}
    }

    private fun onConnected() {
        if (connected) return
        connected = true
        try { Ringer.stop() } catch (_: Exception) {}
        status.text = "📹 En communication"
        main.postDelayed({ if (connected) status.visibility = android.view.View.GONE }, 3000)
    }

    // ---------- Échange SDP ----------
    private open inner class Sdp : SdpObserver {
        override fun onCreateSuccess(d: SessionDescription?) {}
        override fun onSetSuccess() {}
        override fun onCreateFailure(e: String?) {}
        override fun onSetFailure(e: String?) {}
    }

    private fun createOffer() {
        pc?.createOffer(object : Sdp() {
            override fun onCreateSuccess(d: SessionDescription?) {
                d ?: return
                pc?.setLocalDescription(Sdp(), d)
                signaling.send(JSONObject().put("t", "offer").put("call", callId).put("sdp", d.description))
            }
        }, MediaConstraints())
    }

    private fun createAnswer() {
        pc?.createAnswer(object : Sdp() {
            override fun onCreateSuccess(d: SessionDescription?) {
                d ?: return
                pc?.setLocalDescription(Sdp(), d)
                signaling.send(JSONObject().put("t", "answer").put("call", callId).put("sdp", d.description))
            }
        }, MediaConstraints())
    }

    private fun onSignal(m: JSONObject) {
        if (ended) return
        when (m.optString("t")) {
            "offer" -> if (mode == MODE_CALLEE && !remoteSet) {
                callId = m.optString("call")
                remoteSet = true
                pc?.setRemoteDescription(object : Sdp() {
                    override fun onSetSuccess() { main.post { drainIce(); createAnswer() } }
                }, SessionDescription(SessionDescription.Type.OFFER, m.optString("sdp")))
            }
            "answer" -> if (mode == MODE_CALLER && !remoteSet) {
                remoteSet = true
                pc?.setRemoteDescription(object : Sdp() {
                    override fun onSetSuccess() { main.post { drainIce() } }
                }, SessionDescription(SessionDescription.Type.ANSWER, m.optString("sdp")))
            }
            "ice" -> {
                val ice = IceCandidate(m.optString("mid"), m.optInt("idx"), m.optString("cand"))
                if (remoteSet) pc?.addIceCandidate(ice) else pendingIce.add(ice)
            }
            "end" -> { toast("Appel terminé"); hangUp() }
        }
    }

    private fun drainIce() {
        pendingIce.forEach { try { pc?.addIceCandidate(it) } catch (_: Exception) {} }
        pendingIce.clear()
    }

    // ---------- Fin ----------
    private fun wakeChildBySms() {
        val number = ParentStore.get(this, "child_number")
        if (number.isBlank()) { toast("Numéro du téléphone de l'enfant manquant (voir Piloter → Mémo)"); return }
        if (checkSelfPermission(android.Manifest.permission.SEND_SMS) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            toast("Autorisation SMS nécessaire pour appeler"); return
        }
        try {
            @Suppress("DEPRECATION")
            val sm = if (android.os.Build.VERSION.SDK_INT >= 31) getSystemService(android.telephony.SmsManager::class.java)
            else android.telephony.SmsManager.getDefault()
            sm.sendTextMessage(number, null, "#appel", null, null)
        } catch (_: Exception) {}
    }

    private fun hangUp() {
        if (!ended) { try { signaling.send(JSONObject().put("t", "end").put("call", callId)) } catch (_: Exception) {} }
        finish()
    }

    override fun onDestroy() {
        ended = true
        try { signaling.stop() } catch (_: Exception) {}
        try { Ringer.stop() } catch (_: Exception) {}
        CallNotifier.clear(this)
        try { capturer?.stopCapture() } catch (_: Exception) {}
        try { capturer?.dispose() } catch (_: Exception) {}
        try { surfaceHelper?.dispose() } catch (_: Exception) {}
        try { pc?.close(); pc?.dispose() } catch (_: Exception) {}
        try { videoSource?.dispose(); audioSource?.dispose() } catch (_: Exception) {}
        try { remoteView.release(); localView.release() } catch (_: Exception) {}
        try { factory?.dispose() } catch (_: Exception) {}
        try { eglBase?.release() } catch (_: Exception) {}
        try {
            val am = getSystemService(AudioManager::class.java)
            am?.mode = AudioManager.MODE_NORMAL; am?.isSpeakerphoneOn = false
        } catch (_: Exception) {}
        super.onDestroy()
    }

    override fun onBackPressed() { hangUp() }
}
