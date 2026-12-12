package com.matthewho101.vaultstream

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.View
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricPrompt
import androidx.core.content.ContextCompat
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.LinearLayoutManager
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.textfield.TextInputEditText
import com.matthewho101.vaultstream.databinding.ActivityMainBinding
import kotlinx.coroutines.launch

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var prefs: PrefsStore
    private lateinit var adapter: FileAdapter

    private var currentPath: String = ""
    private var parentPath: String = ""
    private var allItems: List<VaultItem> = emptyList()
    private var isUnlocked: Boolean = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        prefs = PrefsStore(this)
        adapter = FileAdapter(
            scope = lifecycleScope,
            onClick = { item -> handleItemClick(item) },
            onLongClick = { item -> handleItemLongClick(item) },
        )

        applyViewMode(prefs.getViewMode())

        val savedUrl = prefs.getServerUrl()
        if (savedUrl.isNotEmpty()) {
            binding.serverUrlInput.setText(savedUrl)
        }

        binding.unlockBtn.setOnClickListener { submitUnlock() }
        binding.biometricUnlockBtn.setOnClickListener { promptBiometricUnlock() }
        binding.forgetPassphraseBtn.setOnClickListener {
            prefs.clearSavedPassphrase()
            updateBiometricButtons()
            Toast.makeText(this, "Saved passphrase cleared", Toast.LENGTH_SHORT).show()
        }
        binding.refreshStatusBtn.setOnClickListener { refreshStatus() }
        binding.topLockBtn.setOnClickListener { lockVault() }
        binding.serverSettingsBtn.setOnClickListener { showServerUrlDialog() }
        binding.upFolderBtn.setOnClickListener { loadFiles(parentPath) }
        binding.viewModeBtn.setOnClickListener { showViewModeDialog() }
        binding.swipeRefresh.setOnRefreshListener { loadFiles(currentPath) }
        binding.searchInput.doAfterTextChanged { applyFilter() }

        onBackPressedDispatcher.addCallback(
            this,
            object : OnBackPressedCallback(true) {
                override fun handleOnBackPressed() {
                    if (isUnlocked && currentPath.isNotEmpty()) {
                        loadFiles(parentPath)
                    } else {
                        isEnabled = false
                        onBackPressedDispatcher.onBackPressed()
                    }
                }
            },
        )

        updateBiometricButtons()
        if (savedUrl.isEmpty()) {
            binding.serverUrlInput.requestFocus()
        } else {
            refreshStatus()
        }
    }

    private fun currentServerUrl(): String {
        val fromInput = binding.serverUrlInput.text?.toString().orEmpty()
        val raw = fromInput.ifBlank { prefs.getServerUrl() }
        return ApiClient.normalizeBaseUrl(raw)
    }

    private fun showLockedError(msg: String?) {
        if (msg.isNullOrBlank()) {
            binding.errorText.visibility = View.GONE
            binding.errorText.text = ""
        } else {
            binding.errorText.visibility = View.VISIBLE
            binding.errorText.text = msg
        }
    }

    private fun showBrowserError(msg: String?) {
        if (msg.isNullOrBlank()) {
            binding.browserErrorText.visibility = View.GONE
            binding.browserErrorText.text = ""
        } else {
            binding.browserErrorText.visibility = View.VISIBLE
            binding.browserErrorText.text = msg
        }
    }

    private fun updateBiometricButtons() {
        val canAuth = BiometricManager.from(this).canAuthenticate(
            BiometricManager.Authenticators.BIOMETRIC_STRONG or
                BiometricManager.Authenticators.DEVICE_CREDENTIAL,
        ) == BiometricManager.BIOMETRIC_SUCCESS
        val hasSaved = prefs.hasSavedPassphrase()
        binding.biometricUnlockBtn.visibility = if (canAuth && hasSaved) View.VISIBLE else View.GONE
        binding.forgetPassphraseBtn.visibility = if (hasSaved) View.VISIBLE else View.GONE
    }

    private fun applyStatus(status: VaultStatus) {
        isUnlocked = status.unlocked
        val timeoutLabel = if (status.idleTimeoutMinutes > 0) {
            "auto-lock ${status.idleTimeoutMinutes}m"
        } else {
            "no auto-lock"
        }
        val modeLabel = if (status.readOnly) "read-only" else "read-write"
        binding.metaText.text = "gocryptfs · $modeLabel · $timeoutLabel"

        if (status.unlocked) {
            binding.statusBadge.text = getString(R.string.status_unlocked)
            binding.statusBadge.setTextColor(getColor(R.color.vs_success))
            binding.topLockBtn.visibility = View.VISIBLE
            binding.lockedView.visibility = View.GONE
            binding.unlockedView.visibility = View.VISIBLE
            showLockedError(null)
            loadFiles(currentPath)
        } else {
            binding.statusBadge.text = getString(R.string.status_locked)
            binding.statusBadge.setTextColor(getColor(R.color.vs_danger))
            binding.topLockBtn.visibility = View.GONE
            binding.unlockedView.visibility = View.GONE
            binding.lockedView.visibility = View.VISIBLE
            allItems = emptyList()
            adapter.submitList(emptyList())
            ThumbnailLoader.clear()
            currentPath = ""
            parentPath = ""
            if (!status.cipherConfigured) {
                showLockedError("Server vault cipher directory is not initialized yet.")
            }
        }
        updateBiometricButtons()
    }

    private fun refreshStatus() {
        val url = currentServerUrl()
        if (url.isEmpty()) {
            showLockedError("Enter your VaultStream server URL first.")
            return
        }
        prefs.setServerUrl(url)
        binding.serverUrlInput.setText(url)
        showLockedError(null)

        lifecycleScope.launch {
            try {
                val status = ApiClient.getStatus(url)
                applyStatus(status)
            } catch (exc: Exception) {
                showLockedError("Cannot reach server: ${exc.message}")
            }
        }
    }

    private fun submitUnlock() {
        val password = binding.passwordInput.text?.toString().orEmpty()
        performUnlock(password, saveIfChecked = true)
    }

    private fun performUnlock(password: String, saveIfChecked: Boolean) {
        val url = currentServerUrl()
        if (url.isEmpty()) {
            showLockedError("Please enter the VaultStream server URL.")
            return
        }
        if (password.isEmpty()) {
            showLockedError("Please enter the vault passphrase.")
            return
        }

        prefs.setServerUrl(url)
        binding.serverUrlInput.setText(url)
        showLockedError(null)
        binding.unlockBtn.isEnabled = false
        binding.unlockBtn.text = "Unlocking..."

        lifecycleScope.launch {
            try {
                val status = ApiClient.unlock(url, password)
                if (saveIfChecked && binding.rememberCheckBox.isChecked) {
                    prefs.savePassphrase(password)
                }
                binding.passwordInput.setText("")
                applyStatus(status)
            } catch (exc: Exception) {
                showLockedError(exc.message ?: "Unlock failed")
            } finally {
                binding.unlockBtn.isEnabled = true
                binding.unlockBtn.text = getString(R.string.unlock_vault)
                updateBiometricButtons()
            }
        }
    }

    private fun promptBiometricUnlock() {
        val executor = ContextCompat.getMainExecutor(this)
        val prompt = BiometricPrompt(
            this,
            executor,
            object : BiometricPrompt.AuthenticationCallback() {
                override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                    val saved = prefs.loadPassphrase()
                    if (saved.isNullOrEmpty()) {
                        showLockedError("Saved passphrase could not be decrypted. Enter it manually.")
                        updateBiometricButtons()
                        return
                    }
                    performUnlock(saved, saveIfChecked = false)
                }

                override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
                    if (errorCode != BiometricPrompt.ERROR_USER_CANCELED &&
                        errorCode != BiometricPrompt.ERROR_NEGATIVE_BUTTON
                    ) {
                        showLockedError(errString.toString())
                    }
                }
            },
        )

        val promptInfo = BiometricPrompt.PromptInfo.Builder()
            .setTitle("Unlock VaultStream")
            .setSubtitle("Authenticate to unlock with saved passphrase")
            .setAllowedAuthenticators(
                BiometricManager.Authenticators.BIOMETRIC_STRONG or
                    BiometricManager.Authenticators.DEVICE_CREDENTIAL,
            )
            .build()

        prompt.authenticate(promptInfo)
    }

    private fun lockVault() {
        val url = currentServerUrl()
        if (url.isEmpty()) return
        binding.topLockBtn.isEnabled = false
        binding.topLockBtn.text = "Locking..."

        lifecycleScope.launch {
            try {
                val status = ApiClient.lock(url)
                applyStatus(status)
            } catch (exc: Exception) {
                showBrowserError(exc.message ?: "Lock failed")
            } finally {
                binding.topLockBtn.isEnabled = true
                binding.topLockBtn.text = getString(R.string.lock_vault)
            }
        }
    }

    private fun loadFiles(relPath: String) {
        val url = currentServerUrl()
        if (url.isEmpty()) return
        adapter.baseUrl = url
        showBrowserError(null)
        binding.swipeRefresh.isRefreshing = true

        lifecycleScope.launch {
            try {
                val listing = ApiClient.listFiles(url, relPath)
                currentPath = listing.path
                parentPath = listing.parent
                allItems = listing.items
                binding.pathText.text = if (currentPath.isEmpty()) "/Vault" else "/Vault/$currentPath"
                binding.upFolderBtn.isEnabled = currentPath.isNotEmpty()
                applyFilter()
            } catch (exc: ApiException) {
                if (exc.statusCode == 423) {
                    refreshStatus()
                } else {
                    showBrowserError(exc.message ?: "Failed to load files")
                }
            } catch (exc: Exception) {
                showBrowserError(exc.message ?: "Network error")
            } finally {
                binding.swipeRefresh.isRefreshing = false
            }
        }
    }

    private fun applyFilter() {
        val q = binding.searchInput.text?.toString()?.trim()?.lowercase().orEmpty()
        val filtered = if (q.isEmpty()) {
            allItems
        } else {
            allItems.filter { it.name.lowercase().contains(q) }
        }
        adapter.submitList(filtered)
        binding.emptyText.visibility = if (filtered.isEmpty()) View.VISIBLE else View.GONE
    }

    private fun handleItemClick(item: VaultItem) {
        if (item.isDir) {
            loadFiles(item.path)
            return
        }
        lifecycleScope.launch {
            val baseUrl = currentServerUrl()
            val (streamUrl, streamToken) = resolveStreamTarget(item.path)
            when (item.category) {
                "video", "audio" -> {
                    val subtitleUrl = if (item.hasSubtitle) {
                        ApiClient.buildSubtitleUrl(baseUrl, item.path)
                    } else {
                        null
                    }
                    val intent = Intent(this@MainActivity, PlayerActivity::class.java).apply {
                        putExtra(PlayerActivity.EXTRA_TITLE, item.name)
                        putExtra(PlayerActivity.EXTRA_STREAM_URL, streamUrl)
                        putExtra(PlayerActivity.EXTRA_SUBTITLE_URL, subtitleUrl)
                        putExtra(PlayerActivity.EXTRA_MIME_TYPE, item.mimeType)
                        putExtra(PlayerActivity.EXTRA_BASE_URL, baseUrl)
                        putExtra(PlayerActivity.EXTRA_REL_PATH, item.path)
                        putExtra(PlayerActivity.EXTRA_STREAM_TOKEN, streamToken)
                        putExtra(PlayerActivity.EXTRA_IS_VIDEO, item.category == "video")
                    }
                    startActivity(intent)
                }

                "image" -> {
                    val intent = Intent(this@MainActivity, ImageViewerActivity::class.java).apply {
                        putExtra(ImageViewerActivity.EXTRA_TITLE, item.name)
                        putExtra(ImageViewerActivity.EXTRA_IMAGE_URL, streamUrl)
                        putExtra(ImageViewerActivity.EXTRA_MIME_TYPE, item.mimeType)
                    }
                    startActivity(intent)
                }

                else -> openExternal(streamUrl, item.mimeType)
            }
        }
    }

    private fun handleItemLongClick(item: VaultItem) {
        if (item.isDir) return
        val actions = arrayOf("Play in External Player (VLC / MX Player)", "Copy Stream URL")
        MaterialAlertDialogBuilder(this)
            .setTitle(item.name)
            .setItems(actions) { _, which ->
                lifecycleScope.launch {
                    val streamUrl = resolveStreamUrl(item.path)
                    if (which == 0) {
                        openExternal(streamUrl, item.mimeType)
                    } else {
                        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                        clipboard.setPrimaryClip(ClipData.newPlainText("VaultStream URL", streamUrl))
                        Toast.makeText(this@MainActivity, "Stream URL copied", Toast.LENGTH_SHORT).show()
                    }
                }
            }
            .show()
    }

    private suspend fun resolveStreamTarget(relPath: String): Pair<String, String?> {
        val baseUrl = currentServerUrl()
        return try {
            val res = ApiClient.createStreamToken(baseUrl, relPath)
            ApiClient.buildStreamUrl(baseUrl, relPath, res.token) to res.token
        } catch (_: Exception) {
            ApiClient.buildStreamUrl(baseUrl, relPath, null) to null
        }
    }

    private suspend fun resolveStreamUrl(relPath: String): String {
        return resolveStreamTarget(relPath).first
    }

    private fun openExternal(streamUrl: String, mimeType: String) {
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(Uri.parse(streamUrl), mimeType.ifBlank { "*/*" })
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        try {
            startActivity(Intent.createChooser(intent, "Open with"))
        } catch (_: Exception) {
            Toast.makeText(this, "No compatible player app found", Toast.LENGTH_SHORT).show()
        }
    }

    private fun showServerUrlDialog() {
        val input = TextInputEditText(this).apply {
            setText(currentServerUrl())
            hint = getString(R.string.server_url_hint)
            setSingleLine()
        }
        val padding = (20 * resources.displayMetrics.density).toInt()
        input.setPadding(padding, padding / 2, padding, padding / 2)

        MaterialAlertDialogBuilder(this)
            .setTitle("Server URL")
            .setView(input)
            .setPositiveButton("Connect") { _, _ ->
                val normalized = ApiClient.normalizeBaseUrl(input.text?.toString().orEmpty())
                if (normalized.isNotEmpty()) {
                    prefs.setServerUrl(normalized)
                    binding.serverUrlInput.setText(normalized)
                    refreshStatus()
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun applyViewMode(mode: String) {
        val mapped = if (mode == "grid") "grid2" else mode
        val normalized = if (mapped in setOf("list", "icons", "grid2", "grid3", "grid4", "large")) mapped else "grid2"
        adapter.viewMode = normalized
        binding.viewModeBtn.text = when (normalized) {
            "list" -> "View: List"
            "icons" -> "View: Icons"
            "grid3" -> "View: 3 Col"
            "grid4" -> "View: 4 Col"
            "large" -> "View: Large"
            else -> "View: 2 Col"
        }
        binding.fileRecyclerView.layoutManager = when (normalized) {
            "grid2" -> GridLayoutManager(this, 2)
            "grid3" -> GridLayoutManager(this, 3)
            "grid4", "icons" -> GridLayoutManager(this, 4)
            else -> LinearLayoutManager(this)
        }
        binding.fileRecyclerView.adapter = adapter
        adapter.notifyDataSetChanged()
    }

    private fun showViewModeDialog() {
        val modes = arrayOf("list", "icons", "grid2", "grid3", "grid4", "large")
        val labels = arrayOf(
            "List",
            "Icons (File Explorer)",
            "Grid (2 columns)",
            "Grid (3 columns)",
            "Grid (4 columns)",
            "Large Cards",
        )
        val currentIdx = modes.indexOf(prefs.getViewMode()).coerceAtLeast(0)

        MaterialAlertDialogBuilder(this)
            .setTitle("Display Layout")
            .setSingleChoiceItems(labels, currentIdx) { dialog, which ->
                val selected = modes[which]
                prefs.setViewMode(selected)
                applyViewMode(selected)
                dialog.dismiss()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }
}
