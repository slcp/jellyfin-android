package org.jellyfin.mobile.settings

import android.Manifest
import android.app.Dialog
import android.os.Bundle
import android.widget.EditText
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.core.view.isVisible
import androidx.fragment.app.DialogFragment
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import org.jellyfin.mobile.R
import org.jellyfin.mobile.app.ApiClientController
import org.jellyfin.mobile.app.WifiEndpointSelector
import org.jellyfin.mobile.data.entity.ServerEntity
import org.jellyfin.mobile.databinding.DialogLocalNetworkBinding
import org.koin.android.ext.android.inject
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit

class LocalNetworkDialog : DialogFragment() {
    private val controller: ApiClientController by inject()
    private val selector: WifiEndpointSelector by inject()
    private val httpClient: OkHttpClient by inject()
    private var binding: DialogLocalNetworkBinding? = null
    private var server: ServerEntity? = null

    private val permissions = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        detectWifi()
    }

    override fun onCreateDialog(savedInstanceState: Bundle?): Dialog {
        val content = DialogLocalNetworkBinding.inflate(layoutInflater)
        binding = content
        content.detectWifi.setOnClickListener {
            permissions.launch(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION))
        }
        content.testConnection.setOnClickListener { checkConnection(save = false) }

        return AlertDialog.Builder(requireContext())
            .setTitle(R.string.local_network_title)
            .setMessage(R.string.local_network_applies_on_resume)
            .setView(content.root)
            .setPositiveButton(R.string.local_network_save, null)
            .setNeutralButton(R.string.local_network_clear, null)
            .setNegativeButton(android.R.string.cancel, null)
            .create()
    }

    override fun onStart() {
        super.onStart()
        val alert = requireDialog() as AlertDialog
        alert.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener { checkConnection(save = true) }
        alert.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener {
            val id = server?.id ?: return@setOnClickListener
            lifecycleScope.launch {
                controller.saveLocalNetwork(id, null, null)
                dismiss()
            }
        }
        lifecycleScope.launch {
            val current = controller.loadSavedServer()
            val content = binding ?: return@launch
            server = current
            if (current == null) {
                dismiss()
                return@launch
            }
            if (content.ssid.text.isEmpty()) content.ssid.setText(current.localNetworkSsid.orEmpty())
            if (content.localUrl.text.isEmpty()) content.localUrl.setText(current.localNetworkUrl.orEmpty())
        }
    }

    override fun onDestroyView() {
        binding = null
        super.onDestroyView()
    }

    private fun detectWifi() = lifecycleScope.launch {
        val ssid = selector.detectSsid()
        val content = binding ?: return@launch
        if (ssid != null) content.ssid.setText(ssid)
        else content.ssid.error = getString(R.string.local_network_wifi_unavailable)
    }

    private fun checkConnection(save: Boolean) {
        val current = server ?: return
        val content = binding ?: return
        val name = content.ssid.text.toString()
        val url = parseUrl(content.localUrl) ?: return
        if (name.isEmpty()) {
            content.ssid.error = getString(R.string.local_network_ssid_required)
            return
        }
        val primary = current.hostname.toHttpUrlOrNull() ?: return
        if (primary.toString().trimEnd('/') == url.toString().trimEnd('/')) {
            content.localUrl.error = getString(R.string.local_network_same_url)
            return
        }
        content.testConnection.isEnabled = false
        (dialog as? AlertDialog)?.getButton(AlertDialog.BUTTON_POSITIVE)?.isEnabled = false
        val alert = dialog as? AlertDialog
        alert?.getButton(AlertDialog.BUTTON_NEUTRAL)?.isEnabled = false
        lifecycleScope.launch {
            val status = withContext(Dispatchers.IO) { testEndpoints(primary, url) }
            val currentBinding = binding ?: return@launch
            currentBinding.testConnection.isEnabled = true
            alert?.getButton(AlertDialog.BUTTON_POSITIVE)?.isEnabled = true
            alert?.getButton(AlertDialog.BUTTON_NEUTRAL)?.isEnabled = true
            currentBinding.connectionStatus.setText(status)
            currentBinding.connectionStatus.isVisible = true
            if (save && status == R.string.local_network_test_success) {
                if (url.isHttps) saveRule(current.id, name, url)
                else AlertDialog.Builder(requireContext())
                    .setMessage(R.string.local_network_cleartext)
                    .setNegativeButton(android.R.string.cancel, null)
                    .setPositiveButton(R.string.local_network_save) { _, _ -> saveRule(current.id, name, url) }
                    .show()
            }
        }
    }

    private fun parseUrl(input: EditText): HttpUrl? {
        val url = input.text.toString().trim().toHttpUrlOrNull()
        if (url != null && url.username.isEmpty() && url.password.isEmpty() && url.query == null && url.fragment == null) return url
        input.error = getString(R.string.local_network_invalid_url)
        return null
    }

    private fun testEndpoints(primary: HttpUrl, local: HttpUrl): Int {
        val client = httpClient.newBuilder()
            .followRedirects(false)
            .callTimeout(5, TimeUnit.SECONDS)
            .build()
        val localId = readServerId(client, local) ?: return R.string.local_network_local_unavailable
        val primaryId = readServerId(client, primary) ?: return R.string.local_network_primary_unavailable
        return if (primaryId == localId) R.string.local_network_test_success else R.string.local_network_mismatch
    }

    private fun readServerId(client: OkHttpClient, url: HttpUrl): String? {
        val path = url.encodedPath.trimEnd('/') + "/System/Info/Public"
        val request = Request.Builder().url(url.newBuilder().encodedPath(path).build()).build()
        return try {
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return null
                val body = response.peekBody(16 * 1024).string()
                JSONObject(body).optString("Id").takeIf(String::isNotBlank)
            }
        } catch (_: IOException) {
            null
        } catch (_: org.json.JSONException) {
            null
        }
    }

    private fun saveRule(id: Long, ssid: String, url: HttpUrl) = lifecycleScope.launch {
        controller.saveLocalNetwork(id, ssid, url.toString().trimEnd('/'))
        dismiss()
    }
}
