package com.damn.anotherglass.glass.ee.host.core

import android.content.Context
import android.content.Intent
import android.os.Binder
import android.os.IBinder
import android.util.Log
import android.widget.Toast
import androidx.lifecycle.LifecycleService
import com.damn.anotherglass.shared.device.DeviceAPI
import com.damn.anotherglass.shared.gps.GPSServiceAPI
import com.damn.anotherglass.shared.gps.Location
import com.damn.anotherglass.shared.media.MediaAPI
import com.damn.anotherglass.shared.media.MediaStateData
import com.damn.anotherglass.shared.notifications.NotificationData
import com.damn.anotherglass.shared.notifications.NotificationsAPI
import com.damn.anotherglass.shared.rpc.IRPCClient
import com.damn.anotherglass.shared.rpc.RPCMessage
import com.damn.anotherglass.shared.rpc.RPCMessageListener
import com.damn.glass.shared.rpc.WiFiClient
import com.damn.glass.shared.gps.MockGPS
import com.damn.glass.shared.media.IRPCSender
import com.damn.glass.shared.media.MediaController
import com.damn.glass.shared.notifications.NotificationController
import org.greenrobot.eventbus.EventBus


interface IService {

    enum class ServiceState {
        INITIALIZING,
        WAITING,
        CONNECTED,
        DISCONNECTED
    }

    val state: ServiceState // todo: global LiveData?
}

class HostService : LifecycleService(), IService {

    // todo: move to proper place (maybe global in Application class?)
    private lateinit var sounds: SoundController
    private lateinit var notificationNotifier: NotificationNotifier
    private lateinit var gps: MockGPS

    private val batteryStatus: BatteryStatus by lazy { BatteryStatus(this) }

    private var client: IRPCClient? = null
    private var currentIp: String? = null

    inner class LocalBinder : Binder() {
        fun getService(): IService = this@HostService
    }

    private val _binder = LocalBinder()

    override var state: IService.ServiceState = IService.ServiceState.INITIALIZING
        private set(value) {
            field = value
            EventBus.getDefault().post(value)
        }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        val requestedIp = intent?.getStringExtra(EXTRA_IP)
        if (null == client) {
            currentIp = requestedIp
            client = WiFiClient(requestedIp)
            start()
        } else if (requestedIp != null && requestedIp != currentIp) {
            client?.stop()
            currentIp = requestedIp
            client = WiFiClient(requestedIp)
            start()
        }
        return START_STICKY
    }

    override fun onCreate() {
        super.onCreate()
        gps = MockGPS(this)
        sounds = SoundController(this)
        notificationNotifier = NotificationNotifier(this, sounds)
        batteryStatus.observe(this) {
            client?.send(RPCMessage(DeviceAPI.SERVICE_NAME, it))
        }
        MediaController.instance.setService { client?.send(it) }
    }

    override fun onDestroy() {
        super.onDestroy()
        Log.i(TAG, "HostService stopped")
        MediaController.instance.clearService()
        gps.remove()
        client?.stop()
        sounds.release()
    }

    private fun start() {
        Log.i(TAG, "HostService started")

        val listener: RPCMessageListener = object : RPCMessageListener {
            override fun onWaiting() {
                Log.d(TAG, "Waiting")
                state = IService.ServiceState.WAITING
            }

            override fun onConnectionStarted(device: String) {
                Log.d(TAG, "Connected to $device")
                state = IService.ServiceState.CONNECTED
                NotificationController.instance.onServiceConnected()
                MediaController.instance.onServiceConnected()

                batteryStatus.value?.let {
                    client?.send(RPCMessage(DeviceAPI.SERVICE_NAME, it))
                }
            }

            override fun onDataReceived(data: RPCMessage) {
                when (data.service) {
                    GPSServiceAPI.ID -> {
                        Log.d(TAG, "GPS data received")
                        if (data.type.equals(Location::class.java.name))
                            gps.publish(data.payload as Location)
                    }

                    NotificationsAPI.ID -> {
                        val notificationData = data.payload as NotificationData
                        Log.d(TAG, "Notification data received: pkg=${notificationData.packageName}, id=${notificationData.id}, action=${notificationData.action}, isOngoing=${notificationData.isOngoing}, mode=${notificationData.deliveryMode}, title='${notificationData.title}', text='${notificationData.text}'")
                        val isNew = NotificationController.instance.onNotificationUpdate(notificationData)
                        Log.d(TAG, "onNotificationUpdate returned isNew=$isNew")
                        notificationNotifier.notify(notificationData)
                    }

                    MediaAPI.ID -> {
                        Log.d(TAG, "Media data received")
                        val mediaState = data.payload as? MediaStateData ?: return
                        MediaController.instance.onMediaStateUpdate(mediaState)
                    }

                    else -> Log.e(TAG, "Unknown service: ${data.service}")
                }
            }

            override fun onConnectionLost(error: String?) {
                Log.e(TAG, "onConnectionLost: $error")
                state = IService.ServiceState.DISCONNECTED
                sounds.playSound(SoundController.SoundEffect.ConnectionLost)
            }

            override fun onShutdown() {
                Log.d(TAG, "onShutdown")
                stopSelf()
            }
        }
        try {
            gps.start()
        } catch (e: SecurityException) {
            Log.e(TAG, "GPS mocking is not enabled: $e")
            Toast.makeText(
                this,
                "GPS provider not available, please enable location mocking using ADB or developer settings",
                Toast.LENGTH_LONG
            ).show()
        }
        client?.start(this, listener)
    }

    override fun onBind(intent: Intent): IBinder {
        super.onBind(intent)
        return _binder
    }

    companion object {
        private const val TAG = "HostService"

        private const val EXTRA_IP = "ip"

        fun startService(context: Context, ip: String? = null) {
            Intent(context, HostService::class.java).apply {
                ip?.let { putExtra(EXTRA_IP, ip) }
            }.also {
                context.startService(it)
            }
        }
    }
}
