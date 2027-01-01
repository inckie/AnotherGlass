package com.damn.anotherglass.glass.ee.host.ui

import android.Manifest
import android.content.ComponentName
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.IBinder
import android.view.KeyEvent
import android.view.Menu
import android.view.MenuItem
import androidx.core.app.ActivityCompat
import androidx.fragment.app.Fragment
import androidx.fragment.app.FragmentStatePagerAdapter
import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import androidx.viewpager.widget.ViewPager
import com.damn.anotherglass.glass.ee.host.BuildConfig
import com.damn.anotherglass.glass.ee.host.R
import com.damn.anotherglass.glass.ee.host.core.HostService
import com.damn.anotherglass.glass.ee.host.core.IService
import com.damn.anotherglass.glass.ee.host.core.Settings
import com.damn.anotherglass.glass.ee.host.core.tiltawake.TiltToWakeService
import com.damn.anotherglass.glass.ee.host.debug.DebugManager
import com.damn.anotherglass.glass.ee.host.ui.MainActivityEx.addNotificationsModule
import com.damn.anotherglass.glass.ee.host.ui.MainActivityEx.addMediaModule
import com.damn.anotherglass.glass.ee.host.ui.cards.BaseFragment
import com.damn.anotherglass.glass.ee.host.ui.cards.MapCard
import com.damn.anotherglass.glass.ee.host.ui.cards.ServiceStateCard
import com.damn.anotherglass.glass.ee.host.ui.cards.SettingsCard
import com.damn.anotherglass.glass.ee.host.utility.isRunning
import com.example.glass.ui.GlassGestureDetector
import com.google.android.material.tabs.TabLayout
import org.greenrobot.eventbus.EventBus
import org.greenrobot.eventbus.Subscribe
import org.greenrobot.eventbus.ThreadMode

// TODO:
//  - add Bluetooth connection support (and WiFi for xe)?
//  - add zoom levels to map card
//  - add controls cards: slider, Gyro lists
//  - migrate to ViewPagers2 (with current ViewPagers2 version will need a few hacks
//      for current fragment gesture routing and some other issues)

class MainActivity : BaseActivity() {

    private val connection = GlassServiceConnection()
    private val fragments: MutableList<BaseFragment> = ArrayList()
    private lateinit var viewPager: ViewPager
    private var hasVoiceCommandPermission = false

    // todo: observe service actual state
    private val serviceState = MutableLiveData<IService.ServiceState?>()

    private val timeLine = object : ITimeline {
        override fun addFragment(fragment: BaseFragment, index: Int, scrollTo: Boolean) {
            val minIndex = if (fragment !is SettingsCard) {
                val settingsIndex = fragments.indexOfFirst { it is SettingsCard }
                if (settingsIndex != -1) settingsIndex + 1 else 0
            } else 0
            val targetIndex = index.coerceIn(minIndex, fragments.size)
            val current = viewPager.currentItem
            fragments.add(targetIndex, fragment)
            viewPager.adapter?.notifyDataSetChanged()
            if (scrollTo) {
                viewPager.setCurrentItem(targetIndex, false)
            } else if (targetIndex <= current) {
                viewPager.setCurrentItem(current + 1, false)
            }
        }

        override fun removeFragment(tag: String) {
            val removeIndex = fragments.indexOfFirst { it.tag == tag }
            if (removeIndex != -1) {
                val current = viewPager.currentItem
                fragments.removeAt(removeIndex)
                viewPager.adapter?.notifyDataSetChanged()
                if (removeIndex < current) {
                    viewPager.setCurrentItem((current - 1).coerceAtLeast(0), false)
                } else if (current >= fragments.size && fragments.isNotEmpty()) {
                    viewPager.setCurrentItem(fragments.size - 1, false)
                }
            }
        }

        override fun <T : BaseFragment> removeByType(cls: Class<T>) {
            val removeIndex = fragments.indexOfFirst { it.javaClass == cls }
            if (removeIndex != -1) {
                val current = viewPager.currentItem
                fragments.removeAt(removeIndex)
                viewPager.adapter?.notifyDataSetChanged()
                if (removeIndex < current) {
                    viewPager.setCurrentItem((current - 1).coerceAtLeast(0), false)
                } else if (current >= fragments.size && fragments.isNotEmpty()) {
                    viewPager.setCurrentItem(fragments.size - 1, false)
                }
            }
        }

        override fun <T : BaseFragment> indexOfFirst(java: Class<T>): Int =
            fragments.indexOfFirst { it.javaClass == java }

        override fun setCurrent(index: Int, smoothScroll: Boolean) =
            viewPager.setCurrentItem(index, smoothScroll)
    }

    private val debugManager: DebugManager by lazy { DebugManager() }

    override fun onCreate(savedInstanceState: Bundle?) {
        requestWindowFeature(FEATURE_VOICE_COMMANDS)
        super.onCreate(savedInstanceState)
        setContentView(R.layout.view_pager_layout)
        hasVoiceCommandPermission = hasRecordAudioPermission()
        if (!hasVoiceCommandPermission) {
            ActivityCompat.requestPermissions(this, PERMISSIONS, REQUEST_PERMISSION_CODE)
        }
        fragments.add(SettingsCard.newInstance()) // -1 fragment (settings)
        fragments.add(ServiceStateCard.newInstance()) // default fragment
        fragments.add(MapCard.newInstance())

        viewPager = findViewById(R.id.viewPager)
        viewPager.isSaveFromParentEnabled = false
        viewPager.setAdapter(object : FragmentStatePagerAdapter(supportFragmentManager) {
            override fun getItem(position: Int): Fragment = fragments[position]
            override fun getCount(): Int = fragments.size
            override fun getItemPosition(o: Any): Int = POSITION_NONE // TODO: hack
        })
        viewPager.addOnPageChangeListener(object : ViewPager.SimpleOnPageChangeListener() {
            override fun onPageSelected(position: Int) {
                reloadVoiceCommands()
            }
        })

        val tabLayout = findViewById<TabLayout>(R.id.page_indicator)
        tabLayout.setupWithViewPager(viewPager, true)

        addNotificationsModule(timeLine)
        addMediaModule(timeLine)

        val defaultIndex = timeLine.indexOfFirst(ServiceStateCard::class.java)
        if (defaultIndex != -1) {
            timeLine.setCurrent(defaultIndex, false)
        }

        if(Settings(this).tiltToWake)
            TiltToWakeService.startService(this)

        val launchIp = if (BuildConfig.DEBUG) {
            intent?.getStringExtra(EXTRA_IP)?.takeIf { it.isNotBlank() }
        } else null
        tryStartService(launchIp)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (BuildConfig.DEBUG) {
            intent.getStringExtra(EXTRA_IP)?.takeIf { it.isNotBlank() }?.let { ip ->
                tryStartService(ip)
            }
        }
    }

    override fun onResume() {
        super.onResume()
        // do not bind if service is not running to avoid starting it
        if(isRunning<HostService>())
            connection.bindGlassService()
        EventBus.getDefault().register(this)
    }

    override fun onPause() {
        super.onPause()
        connection.unbindGlassService()
        EventBus.getDefault().unregister(this)
    }

    fun tryStartService(ip: String? = null) {
        HostService.startService(this, ip)
        connection.bindGlassService()
        reloadVoiceCommands()
    }

    fun stopService() {
        stopService(Intent(this, HostService::class.java))
        reloadVoiceCommands()
    }

    fun invalidateVoiceCommands() {
        reloadVoiceCommands()
    }

    override fun onCreatePanelMenu(featureId: Int, menu: Menu): Boolean {
        if (featureId != FEATURE_VOICE_COMMANDS) {
            return super.onCreatePanelMenu(featureId, menu)
        }
        if (!hasVoiceCommandPermission) {
            menu.clear()
            return false
        }
        menu.clear()
        return focusedFragment()?.onCreateVoiceCommandMenu(menu) ?: false
    }

    override fun onContextItemSelected(item: MenuItem): Boolean {
        val handled = focusedFragment()?.onVoiceCommand(item.itemId) == true
        if (handled) {
            reloadVoiceCommands()
            return true
        }
        return super.onContextItemSelected(item)
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        if (requestCode == REQUEST_PERMISSION_CODE) {
            hasVoiceCommandPermission = grantResults.isNotEmpty() && grantResults.all {
                it == PackageManager.PERMISSION_GRANTED
            }
            reloadVoiceCommands()
        }
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
    }

    override fun onGesture(gesture: GlassGestureDetector.Gesture): Boolean =
        when (gesture) {
            GlassGestureDetector.Gesture.TAP -> {
                fragments[viewPager.currentItem].onSingleTapUp()
                true
            }
            GlassGestureDetector.Gesture.TAP_AND_HOLD -> {
                fragments[viewPager.currentItem].onTapAndHold()
                true
            }
            GlassGestureDetector.Gesture.TWO_FINGER_TAP -> {
                fragments[viewPager.currentItem].onTwoFingerTap()
                true
            }
            else -> super.onGesture(gesture)
        }

    fun getServiceState(): LiveData<IService.ServiceState?> = serviceState

    override fun onKeyUp(keyCode: Int, event: KeyEvent): Boolean {
        if (BuildConfig.DEBUG) {
            when(keyCode) {
                KeyEvent.KEYCODE_N -> {
                    if (event.isShiftPressed)
                        debugManager.removeNotification()
                    else
                        debugManager.postNotification()
                    return true
                }
            }
        }
        return super.onKeyUp(keyCode, event)
    }

    @Subscribe(threadMode = ThreadMode.MAIN)
    fun onServiceState(state: IService.ServiceState) {
        serviceState.postValue(state)
        reloadVoiceCommands()
    }

    private fun focusedFragment(): BaseFragment? {
        val fragment = fragments.getOrNull(viewPager.currentItem)
        return if (fragment != null && fragment.isAdded && fragment.context != null) fragment else null
    }

    private fun hasRecordAudioPermission(): Boolean =
        ActivityCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
                PackageManager.PERMISSION_GRANTED

    private fun reloadVoiceCommands() {
        invalidateOptionsMenu()
        sendBroadcast(Intent(ACTION_RELOAD_VOICE_COMMANDS))
    }

    private inner class GlassServiceConnection : ServiceConnection {
        var service: IService? = null
            private set
        private var bound = false

        fun bindGlassService() {
            try {
                if (bound) unbindService(connection)
            } catch (e: Exception) {
                e.printStackTrace()
            }
            bound = bindService(Intent(this@MainActivity, HostService::class.java), connection, 0)
        }

        fun unbindGlassService() {
            if (!bound) return
            bound = false
            service = null
            serviceState.postValue(null)
            reloadVoiceCommands()
            unbindService(connection)
        }

        override fun onServiceConnected(name: ComponentName, service: IBinder) {
            val s = (service as HostService.LocalBinder).getService()
            this.service = s
            serviceState.postValue(s.state)
            reloadVoiceCommands()
        }

        override fun onServiceDisconnected(name: ComponentName) {
            serviceState.postValue(null)
            reloadVoiceCommands()
            service = null
            unbindGlassService()
        }
    }

    companion object {
        private const val TAG = "MainActivity"
        const val EXTRA_IP = "ip"
        private const val FEATURE_VOICE_COMMANDS = 14
        private const val ACTION_RELOAD_VOICE_COMMANDS = "reload-voice-commands"
        private const val REQUEST_PERMISSION_CODE = 200
        private val PERMISSIONS = arrayOf(Manifest.permission.RECORD_AUDIO)
    }
}
