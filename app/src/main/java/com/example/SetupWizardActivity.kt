package com.example

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.bluetooth.BluetoothAdapter
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.text.InputType
import android.util.Base64
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import com.andrerinas.openheadunit.connection.carplaynative.CarPlayIdentityFile
import com.andrerinas.openheadunit.connection.carplaynative.CarPlayIdentityImport
import com.andrerinas.openheadunit.connection.carplaynative.CarPlayIdentityStore

/**
 * Guided 1 -> 2 -> 3 First-Time Setup checklist.
 * Auto-hides forever once Steps 1-2 are complete and user taps "Finish & Start".
 * Can be re-run any time from Settings.
 */
class SetupWizardActivity : Activity() {

    companion object {
        private const val REQ_ALL_PERMS = 201
        private const val REQ_IMPORT_KEY = 202
    }

    private lateinit var cpTransportProbe: CarPlayTransport

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        CockpitPrefs.init(this)
        setContentView(R.layout.activity_setup_wizard)
        cpTransportProbe = CarPlayTransport(this) { _, _ -> }

        findViewById<Button>(R.id.btn_grant_permissions).setOnClickListener {
            requestMissingPermissions()
        }

        findViewById<Button>(R.id.btn_pair_phone).setOnClickListener {
            onPairPhoneTapped()
        }

        findViewById<Button>(R.id.btn_set_hotspot).setOnClickListener {
            showHotspotDialog()
        }

        findViewById<Button>(R.id.btn_import_key).setOnClickListener {
            openCarPlayIdentityPicker()
        }

        findViewById<Button>(R.id.btn_skip_key).setOnClickListener {
            CockpitPrefs.setCarPlayKeySkipped(true)
            Toast.makeText(this, "Skipped — you can add it later in Settings.", Toast.LENGTH_SHORT).show()
            refreshChecklist()
        }

        findViewById<Button>(R.id.btn_finish_setup).setOnClickListener {
            CockpitPrefs.setSetupCompleted(true)
            if (CockpitPrefs.bootAutoStart) {
                ProjectionDaemonService.start(this)
            }
            startActivity(Intent(this, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_NEW_TASK)
            })
            finish()
        }
    }

    override fun onResume() {
        super.onResume()
        refreshChecklist()
    }

    override fun onDestroy() {
        cpTransportProbe.close()
        super.onDestroy()
    }

    private fun requiredPermissions(): Array<String> {
        val list = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            list.add(Manifest.permission.BLUETOOTH_CONNECT)
            list.add(Manifest.permission.BLUETOOTH_SCAN)
        }
        list.add(Manifest.permission.ACCESS_FINE_LOCATION)
        list.add(Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            list.add(Manifest.permission.NEARBY_WIFI_DEVICES)
            list.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        return list.toTypedArray()
    }

    private fun missingPermissions(): Array<String> =
        requiredPermissions().filter {
            checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED
        }.toTypedArray()

    private fun requestMissingPermissions() {
        val missing = missingPermissions()
        if (missing.isEmpty()) {
            refreshChecklist()
            return
        }
        requestPermissions(missing, REQ_ALL_PERMS)
    }

    private fun onPairPhoneTapped() {
        val adapter = BluetoothAdapter.getDefaultAdapter()
        if (adapter == null) {
            Toast.makeText(this, "Bluetooth is not available on this device", Toast.LENGTH_SHORT).show()
            return
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED
        ) {
            requestMissingPermissions()
            return
        }
        if (!adapter.isEnabled) {
            startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            return
        }
        val paired = try { adapter.bondedDevices?.toList().orEmpty() } catch (_: Throwable) { emptyList() }
        if (paired.isEmpty()) {
            startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            return
        }
        val items = paired.map { it.name?.ifBlank { it.address } ?: it.address }.toTypedArray() + "Pair a New Phone..."
        AlertDialog.Builder(this)
            .setTitle("Select or Pair Phone")
            .setItems(items) { _, idx ->
                if (idx == paired.size) {
                    startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                } else {
                    val dev = paired[idx]
                    val name = dev.name?.ifBlank { dev.address } ?: dev.address
                    CockpitPrefs.setLastPhone(name, dev.address)
                    CockpitPrefs.setPriorityPhone(name, dev.address)
                    refreshChecklist()
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showHotspotDialog() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 28, 48, 8)
        }
        val etSsid = EditText(this).apply {
            hint = "Hotspot Name (SSID)"
            setText(CockpitPrefs.hotspotSsid)
            setSingleLine(true)
        }
        val etPass = EditText(this).apply {
            hint = "Hotspot Password"
            setText(CockpitPrefs.hotspotPassword)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
            setSingleLine(true)
        }
        val tvNote = TextView(this).apply {
            text = "Match your car hotspot name and password (default: SWIFT / 00000003). Both 2.4 GHz and 5 GHz work."
            textSize = 13f
            setPadding(0, 14, 0, 6)
        }
        root.addView(etSsid)
        root.addView(etPass)
        root.addView(tvNote)

        AlertDialog.Builder(this)
            .setTitle("Car Hotspot Settings")
            .setView(root)
            .setPositiveButton("Save") { _, _ ->
                val ssid = etSsid.text.toString().trim().ifBlank { CockpitPrefs.DEFAULT_AP_SSID }
                val pass = etPass.text.toString().trim().ifBlank { CockpitPrefs.DEFAULT_AP_PASS }
                CockpitPrefs.hotspotSsid = ssid
                CockpitPrefs.hotspotPassword = pass
                CockpitPrefs.saveString("ap_ssid", ssid)
                CockpitPrefs.saveString("ap_pass", pass)
                refreshChecklist()
            }
            .setNeutralButton("Open System Hotspot") { _, _ ->
                openHotspotSystemScreen()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun openHotspotSystemScreen() {
        val candidates = listOf(
            Intent("android.settings.TETHER_SETTINGS"),
            Intent().setClassName("com.android.settings", "com.android.settings.TetherSettings"),
            Intent(Settings.ACTION_WIRELESS_SETTINGS),
            Intent(Settings.ACTION_WIFI_SETTINGS)
        )
        for (i in candidates) {
            try {
                startActivity(i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                return
            } catch (_: Throwable) {}
        }
    }

    private fun openCarPlayIdentityPicker() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
            putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
        }
        try {
            @Suppress("DEPRECATION")
            startActivityForResult(intent, REQ_IMPORT_KEY)
        } catch (_: Throwable) {
            Toast.makeText(this, "No file picker found on this head unit", Toast.LENGTH_SHORT).show()
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQ_IMPORT_KEY || resultCode != RESULT_OK || data == null) return
        val uris = mutableListOf<android.net.Uri>()
        data.clipData?.let { clip ->
            for (i in 0 until clip.itemCount) clip.getItemAt(i)?.uri?.let(uris::add)
        }
        if (uris.isEmpty()) data.data?.let(uris::add)
        if (uris.isEmpty()) return

        try {
            val files = uris.take(2).mapNotNull { uri ->
                contentResolver.openInputStream(uri)?.use { CarPlayTransport.readBoundedBytes(it) }
            }
            val result = CarPlayIdentityImport.parseFiles(files) { Base64.decode(it, Base64.DEFAULT) }
            when (result) {
                is CarPlayIdentityImport.Result.Ok -> {
                    val saved = CarPlayIdentityFile.save(this, result)
                    if (saved) {
                        CockpitPrefs.setCarPlayKeySkipped(false)
                        Toast.makeText(this, "CarPlay identity saved securely!", Toast.LENGTH_SHORT).show()
                    } else {
                        Toast.makeText(this, "Could not store key on this device.", Toast.LENGTH_LONG).show()
                    }
                }
                is CarPlayIdentityImport.Result.WrongKey ->
                    Toast.makeText(this, "The key does not match the certificate.", Toast.LENGTH_LONG).show()
                is CarPlayIdentityImport.Result.Corrupt ->
                    Toast.makeText(this, "The selected file appears damaged or incomplete.", Toast.LENGTH_LONG).show()
                is CarPlayIdentityImport.Result.WrongFormat ->
                    Toast.makeText(this, "Select one combined PEM file, or your PKCS#7 cert and PKCS#8 key.", Toast.LENGTH_LONG).show()
            }
        } catch (t: Throwable) {
            Toast.makeText(this, t.message ?: "Unable to read the selected file.", Toast.LENGTH_LONG).show()
        }
        refreshChecklist()
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        refreshChecklist()
    }

    private fun refreshChecklist() {
        // Step 1: Permissions
        val missing = missingPermissions()
        val step1Done = missing.isEmpty()
        setStepBadge(R.id.badge_step_1, R.id.tv_num_step_1, R.id.iv_check_step_1, step1Done)
        findViewById<TextView>(R.id.tv_status_step_1).text = if (step1Done) {
            "All permissions granted."
        } else {
            "${missing.size} permission(s) needed for Bluetooth, Wi-Fi, microphone, and alerts."
        }
        findViewById<Button>(R.id.btn_grant_permissions).text = if (step1Done) "Granted" else "Grant Permissions"

        // Step 2: Phone & Hotspot
        val btAdapter = BluetoothAdapter.getDefaultAdapter()
        val btOn = try { btAdapter?.isEnabled == true } catch (_: Throwable) { false }
        val phoneSelected = CockpitPrefs.lastPhoneName.isNotBlank() || CockpitPrefs.priorityPhoneName.isNotBlank()
        val hotspotSel = HotspotInterfaceSelector.findHotspotInterface(this)
        val hasHotspotConfig = CockpitPrefs.hotspotSsid.isNotBlank() && CockpitPrefs.hotspotPassword.isNotBlank()
        val step2Done = (btOn && phoneSelected && hasHotspotConfig) || (hotspotSel != null && phoneSelected)
        setStepBadge(R.id.badge_step_2, R.id.tv_num_step_2, R.id.iv_check_step_2, step2Done)
        findViewById<TextView>(R.id.tv_status_step_2).text = when {
            !btOn -> "Bluetooth is off — tap Pair Phone to turn it on."
            !phoneSelected -> "Bluetooth is on — tap Pair Phone to select your phone."
            hotspotSel != null -> "Phone: ${CockpitPrefs.lastPhoneName} · Hotspot ready (${CockpitPrefs.hotspotSsid})"
            else -> "Phone: ${CockpitPrefs.lastPhoneName} · Hotspot saved (${CockpitPrefs.hotspotSsid})"
        }

        // Step 3: CarPlay Key (hidden automatically when bundled keys are present)
        val hasBundled = CarPlayIdentityStore.hasBundledAssets(this)
        val cardStep3 = findViewById<View>(R.id.card_step_3)
        if (hasBundled) {
            cardStep3.visibility = View.GONE
        } else {
            cardStep3.visibility = View.VISIBLE
            val hasKey = cpTransportProbe.hasBundledOrImportedIdentity()
            val step3Done = hasKey || CockpitPrefs.carplayKeySkipped
            setStepBadge(R.id.badge_step_3, R.id.tv_num_step_3, R.id.iv_check_step_3, step3Done)
            findViewById<TextView>(R.id.tv_status_step_3).text = when {
                hasKey -> "CarPlay identity ready — iPhone CarPlay unlocked."
                CockpitPrefs.carplayKeySkipped -> "Skipped (Android Auto ready). Add key anytime in Settings."
                else -> "Required for iPhone CarPlay — Skip if using Android Auto."
            }
            findViewById<Button>(R.id.btn_import_key).text = if (hasKey) "Replace Key" else "Import CarPlay Identity"
        }

        // Enable Finish & Start once Steps 1 & 2 are complete
        val canFinish = step1Done && step2Done
        val btnFinish = findViewById<Button>(R.id.btn_finish_setup)
        btnFinish.isEnabled = canFinish
        btnFinish.alpha = if (canFinish) 1.0f else 0.45f
        findViewById<TextView>(R.id.tv_wizard_hint).text = when {
            canFinish -> "You're all set! Tap Finish & Start."
            !step1Done -> "Tap Grant Permissions to complete Step 1."
            else -> "Select your phone in Step 2 to continue."
        }
    }

    private fun setStepBadge(badgeId: Int, numId: Int, checkId: Int, done: Boolean) {
        findViewById<View>(badgeId).setBackgroundResource(
            if (done) R.drawable.bg_step_done else R.drawable.bg_step_pending
        )
        findViewById<View>(numId).visibility = if (done) View.GONE else View.VISIBLE
        findViewById<ImageView>(checkId).visibility = if (done) View.VISIBLE else View.GONE
    }
}
