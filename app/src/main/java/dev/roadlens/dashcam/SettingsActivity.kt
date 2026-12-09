package dev.roadlens.dashcam

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.DialogInterface
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.location.LocationManager
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.text.InputType
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.widget.ArrayAdapter
import android.widget.FrameLayout
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import dev.roadlens.dashcam.databinding.ActivitySettingsBinding
import dev.roadlens.dashcam.motion.IncidentMotionDetector
import dev.roadlens.dashcam.service.CarBluetoothConnection
import dev.roadlens.dashcam.service.CarModeSignals
import dev.roadlens.dashcam.service.RecordingService
import dev.roadlens.dashcam.settings.AppSettings
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout

class SettingsActivity : AppCompatActivity() {
    private lateinit var binding: ActivitySettingsBinding
    private lateinit var settings: AppSettings
    private var recordingActive = false
    private var carModeArmed = false
    private var wifiBroadcastPicker: AlertDialog? = null
    private val carBluetoothConnectionPermission = registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        if (granted) showPairedBluetoothDevices()
        else showCarPermissionSettings(R.string.car_bluetooth_device_permission)
    }
    private val carWifiPermission = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) {
        if (!CarModeSignals.hasWifiPermission(this)) {
            showCarPermissionSettings(R.string.car_wifi_permission)
        } else {
            when (settings.carTrigger) {
                AppSettings.CarTrigger.WIFI -> showConnectedWifi()
                AppSettings.CarTrigger.WIFI_BROADCAST -> showWifiBroadcastPicker()
                else -> Unit
            }
        }
    }
    private val audioPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        settings.audioRecordingEnabled = granted
        binding.audioRecordingSwitch.isChecked = granted
        Toast.makeText(
            this,
            if (granted) R.string.audio_permission_granted else R.string.audio_permission_denied,
            Toast.LENGTH_LONG,
        ).show()
        notifyRecordingServiceOfSettingsChange()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivitySettingsBinding.inflate(layoutInflater)
        setContentView(binding.root)
        hideSystemBars()
        applySafeAreaInsets()

        settings = AppSettings(this)
        recordingActive = intent.getBooleanExtra(EXTRA_RECORDING_ACTIVE, false)
        carModeArmed = intent.getBooleanExtra(EXTRA_CAR_MODE_ARMED, false)
        binding.backButton.setOnClickListener { finish() }
        binding.aboutButton.setOnClickListener {
            startActivity(Intent(this, AboutActivity::class.java))
        }
        bindBrightness()
        bindSaverDelay()
        bindStorageLimit()
        bindManualSaveDuration()
        bindVideoQuality()
        bindCarMode()
        bindDefaultMediaLibraryTab()
        bindExposure()
        binding.videoStabilizationSwitch.isChecked = settings.videoStabilizationEnabled
        binding.videoStabilizationSwitch.setOnCheckedChangeListener { _, checked ->
            settings.videoStabilizationEnabled = checked
            if (!recordingActive) notifyRecordingServiceOfSettingsChange(includeArmedCarMode = true)
        }
        bindAudioRecording()
        bindIncidentProtection()
        bindSensorDebugMode()
        binding.motionOverlaySwitch.isChecked = settings.longitudinalMotionOverlayEnabled
        binding.motionOverlaySwitch.setOnCheckedChangeListener { _, checked ->
            settings.longitudinalMotionOverlayEnabled = checked
        }
    }

    override fun onDestroy() {
        wifiBroadcastPicker?.dismiss()
        super.onDestroy()
    }

    private fun bindCarMode() {
        binding.carTriggerTabs.check(when (settings.carTrigger) {
            AppSettings.CarTrigger.POWER -> R.id.carTriggerPower
            AppSettings.CarTrigger.BLUETOOTH_CONNECTION -> R.id.carTriggerBluetooth
            AppSettings.CarTrigger.WIFI_BROADCAST -> R.id.carTriggerWifiBroadcast
            AppSettings.CarTrigger.WIFI -> R.id.carTriggerWifi
        })
        binding.carTriggerTabs.addOnButtonCheckedListener { _, id, checked ->
            if (!checked || carModeArmed) return@addOnButtonCheckedListener
            settings.carTrigger = when (id) {
                R.id.carTriggerBluetooth -> AppSettings.CarTrigger.BLUETOOTH_CONNECTION
                R.id.carTriggerWifiBroadcast -> AppSettings.CarTrigger.WIFI_BROADCAST
                R.id.carTriggerWifi -> AppSettings.CarTrigger.WIFI
                else -> AppSettings.CarTrigger.POWER
            }
            updateCarTargetButton()
        }
        binding.carTriggerTabs.isEnabled = !carModeArmed
        binding.carTriggerHelp.visibility = if (carModeArmed) View.VISIBLE else View.GONE
        binding.carTargetButton.isEnabled = !carModeArmed
        binding.carTargetButton.setOnClickListener {
            when (settings.carTrigger) {
                AppSettings.CarTrigger.BLUETOOTH_CONNECTION -> {
                    if (CarBluetoothConnection.hasPermission(this)) showPairedBluetoothDevices()
                    else carBluetoothConnectionPermission.launch(Manifest.permission.BLUETOOTH_CONNECT)
                }
                AppSettings.CarTrigger.WIFI_BROADCAST -> {
                    if (CarModeSignals.hasWifiPermission(this)) showWifiBroadcastPicker()
                    else requestCarWifiPermission()
                }
                AppSettings.CarTrigger.WIFI -> {
                    if (CarModeSignals.hasWifiPermission(this)) showConnectedWifi()
                    else requestCarWifiPermission()
                }
                AppSettings.CarTrigger.POWER -> Unit
            }
        }
        updateCarTargetButton()
    }

    private fun updateCarTargetButton() {
        val button = binding.carTargetButton
        button.visibility = if (settings.carTrigger == AppSettings.CarTrigger.POWER) View.GONE
        else View.VISIBLE
        button.text = when (settings.carTrigger) {
            AppSettings.CarTrigger.BLUETOOTH_CONNECTION ->
                settings.carBluetoothDevice?.name ?: getString(R.string.car_bluetooth_device_choose)
            AppSettings.CarTrigger.WIFI_BROADCAST ->
                settings.carWifiBroadcastSsid ?: getString(R.string.car_wifi_broadcast_choose)
            AppSettings.CarTrigger.WIFI -> settings.carWifiSsid ?: getString(R.string.car_wifi_choose)
            AppSettings.CarTrigger.POWER -> ""
        }
    }

    private fun showPairedBluetoothDevices() {
        val devices = CarBluetoothConnection.pairedDevices(this)
        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle(R.string.car_bluetooth_device_choose)
            .setNegativeButton(R.string.cancel, null)
        if (devices.isEmpty()) {
            dialog.setMessage(R.string.car_bluetooth_no_paired_devices)
                .setPositiveButton(R.string.settings) { _, _ ->
                    startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS))
                }
        } else {
            val selectedAddress = settings.carBluetoothDevice?.address
            val selectedIndex = devices.indexOfFirst { it.address == selectedAddress }
            val nameCounts = devices.groupingBy { it.name }.eachCount()
            val labels = devices.map {
                if (nameCounts.getValue(it.name) > 1) "${it.name} (${it.address})" else it.name
            }.toTypedArray()
            dialog.setSingleChoiceItems(labels, selectedIndex) { picker, index ->
                settings.carBluetoothDevice = devices[index]
                updateCarTargetButton()
                picker.dismiss()
            }
        }
        dialog.show()
    }

    @Suppress("DEPRECATION")
    private fun showWifiBroadcastPicker() {
        val builder = MaterialAlertDialogBuilder(this)
            .setTitle(R.string.car_wifi_broadcast_choose)
            .setNegativeButton(R.string.cancel, null)
            .setNeutralButton(R.string.car_wifi_broadcast_manual) { _, _ -> editWifiBroadcastName() }
        val wifi = applicationContext.getSystemService(WifiManager::class.java)
        val locationEnabled = getSystemService(LocationManager::class.java).isLocationEnabled
        if (wifi?.isWifiEnabled != true || !locationEnabled) {
            builder.setMessage(
                if (locationEnabled) R.string.car_wifi_broadcast_off else R.string.car_wifi_location_off,
            ).setPositiveButton(R.string.settings) { _, _ ->
                startActivity(Intent(if (locationEnabled) Settings.ACTION_WIFI_SETTINGS
                else Settings.ACTION_LOCATION_SOURCE_SETTINGS))
            }.show()
            return
        }

        val adapter = ArrayAdapter<String>(
            builder.context,
            androidx.appcompat.R.layout.select_dialog_singlechoice_material,
        )
        val dialog = builder.setSingleChoiceItems(adapter, -1) { picker, index ->
            val name = adapter.getItem(index) ?: return@setSingleChoiceItems
            settings.carWifiBroadcastSsid = name
            updateCarTargetButton()
            picker.dismiss()
        }.show()
        wifiBroadcastPicker = dialog

        fun showScanResults(scanning: Boolean) {
            val freshSinceMicros = (SystemClock.elapsedRealtime() - 30_000L) * 1_000L
            val results = try {
                wifi.scanResults
            } catch (error: SecurityException) {
                emptyList()
            }
            val names = results.filter { it.timestamp >= freshSinceMicros }
                .sortedByDescending { it.level }
                .mapNotNull { it.SSID?.takeIf(String::isNotBlank) }
                .distinct()
            val list = dialog.listView
            list.clearChoices()
            adapter.setNotifyOnChange(false)
            adapter.clear()
            adapter.addAll(names)
            adapter.notifyDataSetChanged()
            val selected = names.indexOf(settings.carWifiBroadcastSsid)
            if (selected >= 0) list.setItemChecked(selected, true)
            dialog.setTitle(when {
                names.isNotEmpty() -> R.string.car_wifi_broadcast_choose
                scanning -> R.string.car_wifi_broadcast_scanning
                else -> R.string.car_wifi_broadcast_no_networks
            })
        }

        val handler = Handler(Looper.getMainLooper())
        val finishLoading = Runnable { showScanResults(scanning = false) }
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (!dialog.isShowing || !intent.getBooleanExtra(WifiManager.EXTRA_RESULTS_UPDATED, false)) return
                handler.removeCallbacks(finishLoading)
                showScanResults(scanning = false)
            }
        }
        ContextCompat.registerReceiver(
            applicationContext, receiver, IntentFilter(WifiManager.SCAN_RESULTS_AVAILABLE_ACTION),
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        dialog.setOnDismissListener {
            applicationContext.unregisterReceiver(receiver)
            handler.removeCallbacks(finishLoading)
            wifiBroadcastPicker = null
        }
        val scanning = runCatching { wifi.startScan() }.getOrDefault(false)
        showScanResults(scanning)
        if (scanning) handler.postDelayed(finishLoading, 8_000L)
    }

    private fun editWifiBroadcastName() {
        val field = TextInputLayout(this).apply { hint = getString(R.string.car_wifi_broadcast_name_hint) }
        val input = TextInputEditText(field.context).apply {
            setSingleLine()
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            imeOptions = EditorInfo.IME_ACTION_DONE or EditorInfo.IME_FLAG_NO_EXTRACT_UI
            setText(settings.carWifiBroadcastSsid)
            setSelection(length())
        }
        field.addView(input)
        val spacing = resources.getDimensionPixelSize(R.dimen.screen_edge_spacing)
        val form = FrameLayout(this).apply {
            setPadding(spacing, spacing, spacing, 0)
            addView(field, FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
            ))
        }
        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle(R.string.car_trigger_wifi_broadcast)
            .setView(form)
            .setNegativeButton(R.string.cancel, null)
            .setPositiveButton(R.string.car_wifi_broadcast_save, null)
            .create()
        dialog.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE)
        input.requestFocus()
        dialog.show()
        val save = dialog.getButton(DialogInterface.BUTTON_POSITIVE)
        save.setOnClickListener {
            val name = input.text?.toString().orEmpty()
            if (name.isBlank()) {
                field.error = getString(R.string.car_wifi_broadcast_name_hint)
                return@setOnClickListener
            }
            if (name.toByteArray(Charsets.UTF_8).size > 32) {
                field.error = getString(R.string.car_wifi_broadcast_name_too_long)
                return@setOnClickListener
            }
            settings.carWifiBroadcastSsid = name
            updateCarTargetButton()
            dialog.dismiss()
        }
        input.setOnEditorActionListener { _, action, _ ->
            if (action != EditorInfo.IME_ACTION_DONE) return@setOnEditorActionListener false
            save.performClick()
            true
        }
    }

    private fun requestCarWifiPermission() {
        carWifiPermission.launch(arrayOf(
            Manifest.permission.ACCESS_FINE_LOCATION,
            Manifest.permission.ACCESS_COARSE_LOCATION,
        ))
    }

    private fun showConnectedWifi() {
        val locationEnabled = getSystemService(LocationManager::class.java).isLocationEnabled
        val ssid = if (locationEnabled) CarModeSignals.currentWifiName(this) else null
        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle(R.string.car_wifi_choose)
            .setNegativeButton(R.string.cancel, null)
        if (ssid == null) {
            dialog.setMessage(if (locationEnabled) R.string.car_wifi_no_connection else R.string.car_wifi_location_off)
                .setPositiveButton(R.string.settings) { _, _ ->
                    startActivity(Intent(if (locationEnabled) Settings.ACTION_WIFI_SETTINGS
                    else Settings.ACTION_LOCATION_SOURCE_SETTINGS))
                }
        } else {
            val selectedIndex = if (ssid == settings.carWifiSsid) 0 else -1
            dialog.setSingleChoiceItems(arrayOf(ssid), selectedIndex) { picker, _ ->
                settings.carWifiSsid = ssid
                updateCarTargetButton()
                picker.dismiss()
            }
        }
        dialog.show()
    }

    private fun showCarPermissionSettings(message: Int) {
        val dialog = MaterialAlertDialogBuilder(this)
            .setMessage(message)
            .setNegativeButton(R.string.cancel, null)
            .setPositiveButton(R.string.settings) { _, _ ->
                startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null)))
            }
        if (message == R.string.car_wifi_permission && settings.carTrigger == AppSettings.CarTrigger.WIFI_BROADCAST) {
            dialog.setNeutralButton(R.string.car_wifi_broadcast_manual) { _, _ -> editWifiBroadcastName() }
        }
        dialog.show()
    }

    private fun bindBrightness() {
        val min = AppSettings.MIN_BRIGHTNESS_PERCENT
        binding.brightnessSlider.valueFrom = min.toFloat()
        binding.brightnessSlider.valueTo = AppSettings.MAX_BRIGHTNESS_PERCENT.toFloat()
        binding.brightnessSlider.stepSize = 1f
        binding.brightnessSlider.value = settings.saverBrightnessPercent.toFloat()
        updateBrightnessLabel(settings.saverBrightnessPercent)
        binding.brightnessSlider.addOnChangeListener { _, value, fromUser ->
            val percent = value.toInt()
            updateBrightnessLabel(percent)
            if (fromUser) settings.saverBrightnessPercent = percent
        }
    }

    private fun updateBrightnessLabel(percent: Int) {
        binding.brightnessValueText.text = getString(R.string.percent_value, percent)
    }

    private fun bindSaverDelay() {
        binding.saverDelayTabs.check(
            when (settings.saverDelaySeconds) {
                15 -> R.id.saverDelay15
                60 -> R.id.saverDelay60
                else -> R.id.saverDelay30
            },
        )
        binding.saverDelayTabs.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked) return@addOnButtonCheckedListener
            settings.saverDelaySeconds = when (checkedId) {
                R.id.saverDelay15 -> 15
                R.id.saverDelay60 -> 60
                else -> 30
            }
        }
    }

    private fun bindStorageLimit() {
        binding.storageLimitSlider.valueFrom = AppSettings.MIN_STORAGE_LIMIT_GIB.toFloat()
        binding.storageLimitSlider.valueTo = AppSettings.MAX_STORAGE_LIMIT_GIB.toFloat()
        binding.storageLimitSlider.stepSize = AppSettings.STORAGE_LIMIT_STEP_GIB.toFloat()
        binding.storageLimitSlider.value = settings.storageLimitGiB.toFloat()
        updateStorageLimitLabel(settings.storageLimitGiB)
        binding.storageLimitSlider.addOnChangeListener { _, value, fromUser ->
            val gib = value.toInt()
            updateStorageLimitLabel(gib)
            if (fromUser) settings.storageLimitGiB = gib
            updateVideoQualityHelp()
        }
    }

    private fun updateStorageLimitLabel(gib: Int) {
        binding.storageLimitValueText.text = getString(R.string.gib_value, gib)
    }

    private fun bindManualSaveDuration() {
        binding.manualSaveTabs.check(
            when (settings.manualSaveMinutes) {
                1 -> R.id.manualSave1
                5 -> R.id.manualSave5
                else -> R.id.manualSave3
            },
        )
        binding.manualSaveTabs.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked) return@addOnButtonCheckedListener
            settings.manualSaveMinutes = when (checkedId) {
                R.id.manualSave1 -> 1
                R.id.manualSave5 -> 5
                else -> 3
            }
            notifyRecordingServiceOfSettingsChange()
        }
    }

    private fun bindVideoQuality() {
        binding.videoRangeTabs.check(if (settings.videoHdrEnabled) R.id.videoRangeHdr else R.id.videoRangeSdr)
        binding.videoRangeTabs.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (isChecked) {
                settings.videoHdrEnabled = checkedId == R.id.videoRangeHdr
                updateVideoQualityHelp()
                if (!recordingActive) {
                    notifyRecordingServiceOfSettingsChange(includeArmedCarMode = true)
                }
            }
        }
        binding.videoResolutionTabs.check(
            when (settings.videoResolution) {
                AppSettings.VideoResolution.UHD -> R.id.videoResolution4k
                AppSettings.VideoResolution.FHD -> R.id.videoResolution1080p
            },
        )
        binding.videoResolutionTabs.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked) return@addOnButtonCheckedListener
            settings.videoResolution = when (checkedId) {
                R.id.videoResolution4k -> AppSettings.VideoResolution.UHD
                else -> AppSettings.VideoResolution.FHD
            }
            updateVideoQualityHelp()
            notifyRecordingServiceOfSettingsChange(includeArmedCarMode = true)
        }
        binding.videoBitrateTabs.check(
            when (settings.videoBitrateMbps) {
                12 -> R.id.videoBitrate12
                16 -> R.id.videoBitrate16
                24 -> R.id.videoBitrate24
                40 -> R.id.videoBitrate40
                else -> R.id.videoBitrateAuto
            },
        )
        binding.videoBitrateTabs.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked) return@addOnButtonCheckedListener
            settings.videoBitrateMbps = when (checkedId) {
                R.id.videoBitrate12 -> 12
                R.id.videoBitrate16 -> 16
                R.id.videoBitrate24 -> 24
                R.id.videoBitrate40 -> 40
                else -> AppSettings.AUTO_BITRATE_MBPS
            }
            updateVideoQualityHelp()
            notifyRecordingServiceOfSettingsChange(includeArmedCarMode = true)
        }
        updateVideoQualityHelp()
    }

    private fun updateVideoQualityHelp() {
        val resolutionLabel = getString(
            if (settings.videoResolution == AppSettings.VideoResolution.UHD) {
                R.string.video_resolution_4k
            } else {
                R.string.video_resolution_1080p
            },
        )
        val effectiveMbps = settings.videoBitrateMbps.takeIf { it > AppSettings.AUTO_BITRATE_MBPS }
            ?: if (settings.videoResolution == AppSettings.VideoResolution.UHD) {
                AppSettings.UHD_VIDEO_RESOLUTION_BITRATE_MBPS
            } else {
                AppSettings.DEFAULT_VIDEO_RESOLUTION_BITRATE_MBPS
            }
        val bitrateLabel = if (settings.videoBitrateMbps > AppSettings.AUTO_BITRATE_MBPS) {
            getString(R.string.video_bitrate_value, settings.videoBitrateMbps)
        } else {
            getString(R.string.video_bitrate_auto)
        }
        val megabytesPerMinute = effectiveMbps * 60 / 8
        val quotaMinutes = if (megabytesPerMinute > 0) {
            (settings.storageLimitBytes / (megabytesPerMinute.toLong() * 1024L * 1024L))
                .coerceAtLeast(0L)
        } else 0L
        binding.videoQualityHelp.text = buildString {
            append(
                getString(
                    R.string.video_quality_summary,
                    resolutionLabel,
                    bitrateLabel,
                    megabytesPerMinute,
                ),
            )
            append('\n')
            append(getString(R.string.video_quality_quota, quotaMinutes))
            if (settings.videoHdrEnabled) {
                settings.lastHdrResult?.let { result ->
                    append('\n')
                    append(getString(R.string.hdr_result_last, getString(result.message)))
                }
            }
            if (recordingActive) {
                append('\n')
                append(getString(R.string.video_quality_change_after_stop))
            }
        }
    }

    private fun bindDefaultMediaLibraryTab() {
        binding.defaultMediaTabs.check(
            when (settings.defaultMediaLibraryTab) {
                AppSettings.MediaLibraryTab.ALL -> R.id.defaultMediaAll
                AppSettings.MediaLibraryTab.INCIDENT -> R.id.defaultMediaIncident
                AppSettings.MediaLibraryTab.SAVED -> R.id.defaultMediaSaved
                AppSettings.MediaLibraryTab.LOOP -> R.id.defaultMediaLoop
            },
        )
        binding.defaultMediaTabs.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked) return@addOnButtonCheckedListener
            settings.defaultMediaLibraryTab = when (checkedId) {
                R.id.defaultMediaIncident -> AppSettings.MediaLibraryTab.INCIDENT
                R.id.defaultMediaSaved -> AppSettings.MediaLibraryTab.SAVED
                R.id.defaultMediaLoop -> AppSettings.MediaLibraryTab.LOOP
                else -> AppSettings.MediaLibraryTab.ALL
            }
        }
    }

    private fun bindExposure() {
        binding.exposureTabs.check(
            when (settings.exposureMode) {
                AppSettings.ExposureMode.STANDARD -> R.id.exposureStandard
                AppSettings.ExposureMode.GLARE_REDUCTION -> R.id.exposureGlareReduction
                AppSettings.ExposureMode.STRONG_GLARE_REDUCTION ->
                    R.id.exposureStrongGlareReduction
            },
        )
        binding.exposureTabs.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked) return@addOnButtonCheckedListener
            settings.exposureMode = when (checkedId) {
                R.id.exposureStandard -> AppSettings.ExposureMode.STANDARD
                R.id.exposureStrongGlareReduction ->
                    AppSettings.ExposureMode.STRONG_GLARE_REDUCTION
                else -> AppSettings.ExposureMode.GLARE_REDUCTION
            }
            notifyRecordingServiceOfSettingsChange()
        }
    }

    private fun bindAudioRecording() {
        val permissionGranted = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.RECORD_AUDIO,
        ) == PackageManager.PERMISSION_GRANTED
        if (settings.audioRecordingEnabled && !permissionGranted) {
            settings.audioRecordingEnabled = false
        }
        binding.audioRecordingSwitch.isChecked =
            settings.audioRecordingEnabled && permissionGranted
        binding.audioRecordingSwitch.isEnabled = !recordingActive
        binding.audioRecordingHelp.setText(
            if (recordingActive) {
                R.string.audio_recording_change_after_stop
            } else {
                R.string.audio_recording_explanation
            },
        )
        binding.audioRecordingSwitch.setOnCheckedChangeListener { _, checked ->
            if (checked && ContextCompat.checkSelfPermission(
                    this,
                    Manifest.permission.RECORD_AUDIO,
                ) != PackageManager.PERMISSION_GRANTED
            ) {
                audioPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
            } else {
                settings.audioRecordingEnabled = checked
                notifyRecordingServiceOfSettingsChange()
            }
        }
    }

    private fun bindIncidentProtection() {
        val detectorAvailable = IncidentMotionDetector(
            context = this,
            onIncident = {},
        ).isAvailable
        if (!detectorAvailable) settings.automaticIncidentProtectionEnabled = false
        binding.incidentProtectionSwitch.isChecked =
            settings.automaticIncidentProtectionEnabled && detectorAvailable
        binding.incidentProtectionSwitch.isEnabled = detectorAvailable

        binding.incidentSensitivityTabs.check(
            when (settings.incidentSensitivity) {
                AppSettings.IncidentSensitivity.HIGH -> R.id.incidentSensitivityHigh
                AppSettings.IncidentSensitivity.BALANCED -> R.id.incidentSensitivityBalanced
                AppSettings.IncidentSensitivity.LOW -> R.id.incidentSensitivityLow
            },
        )
        binding.incidentSensitivityTabs.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked) return@addOnButtonCheckedListener
            settings.incidentSensitivity = when (checkedId) {
                R.id.incidentSensitivityHigh -> AppSettings.IncidentSensitivity.HIGH
                R.id.incidentSensitivityLow -> AppSettings.IncidentSensitivity.LOW
                else -> AppSettings.IncidentSensitivity.BALANCED
            }
            notifyRecordingServiceOfSettingsChange()
        }

        fun updateEnabledState(enabled: Boolean) {
            binding.incidentSensitivityTabs.isEnabled = enabled
            listOf(
                binding.incidentSensitivityHigh,
                binding.incidentSensitivityBalanced,
                binding.incidentSensitivityLow,
            ).forEach { it.isEnabled = enabled }
            binding.incidentSensitivityHelp.isEnabled = enabled
        }

        updateEnabledState(binding.incidentProtectionSwitch.isChecked)
        binding.incidentProtectionSwitch.setOnCheckedChangeListener { _, checked ->
            settings.automaticIncidentProtectionEnabled = checked
            updateEnabledState(checked)
            notifyRecordingServiceOfSettingsChange()
        }

        binding.incidentProtectionHelp.setText(
            if (detectorAvailable) R.string.incident_protection_explanation
            else R.string.incident_sensor_unavailable,
        )
    }

    private fun bindSensorDebugMode() {
        binding.sensorDebugSwitch.isChecked = settings.sensorDebugModeEnabled
        binding.sensorDebugSwitch.isEnabled = !recordingActive
        binding.sensorDebugHelp.setText(
            if (recordingActive) {
                R.string.sensor_debug_change_after_stop
            } else {
                R.string.sensor_debug_explanation
            },
        )
        binding.sensorDebugSwitch.setOnCheckedChangeListener { _, checked ->
            settings.sensorDebugModeEnabled = checked
        }
    }

    private fun notifyRecordingServiceOfSettingsChange(includeArmedCarMode: Boolean = false) {
        if (!recordingActive && !(includeArmedCarMode && carModeArmed)) return
        startService(
            Intent(this, RecordingService::class.java)
                .setAction(RecordingService.ACTION_REFRESH_SETTINGS),
        )
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) hideSystemBars()
    }

    private fun hideSystemBars() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowInsetsControllerCompat(window, binding.root).apply {
            hide(WindowInsetsCompat.Type.systemBars())
            systemBarsBehavior =
                WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
    }

    private fun applySafeAreaInsets() {
        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { view, insets ->
            val safe = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout(),
            )
            view.setPadding(safe.left, safe.top, safe.right, safe.bottom)
            insets
        }
        ViewCompat.requestApplyInsets(binding.root)
    }

    companion object {
        const val EXTRA_RECORDING_ACTIVE = "recording_active"
        const val EXTRA_CAR_MODE_ARMED = "car_mode_armed"
    }
}
