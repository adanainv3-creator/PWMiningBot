package com.noxlink.app

import android.Manifest
import android.app.DownloadManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.util.Patterns
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import com.google.android.material.textfield.TextInputEditText
import com.noxlink.app.databinding.ActivityMainBinding
import java.net.URLConnection
import java.net.URLDecoder

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private var pendingDownloadUrl: String? = null

    private val downloadReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val id = intent.getLongExtra(DownloadManager.EXTRA_DOWNLOAD_ID, -1)
            if (id != -1L) {
                binding.tvStatus.text = "Download complete \u2714"
                binding.progressBar.visibility = android.view.View.GONE
            }
        }
    }

    private val storagePermissionLauncher = registerForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            pendingDownloadUrl?.let { startDownload(it) }
        } else {
            Toast.makeText(this, getString(R.string.msg_perm_needed), Toast.LENGTH_SHORT).show()
        }
        pendingDownloadUrl = null
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        handleIncomingShare(intent)

        binding.btnDownload.setOnClickListener {
            val url = binding.etUrl.text?.toString()?.trim().orEmpty()
            onDownloadClicked(url)
        }

        registerReceiver(
            downloadReceiver,
            IntentFilter(DownloadManager.ACTION_DOWNLOAD_COMPLETE),
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU)
                Context.RECEIVER_EXPORTED else 0.let { 0 }
        )
    }

    override fun onDestroy() {
        super.onDestroy()
        runCatching { unregisterReceiver(downloadReceiver) }
    }

    private fun handleIncomingShare(intent: Intent?) {
        if (intent?.action == Intent.ACTION_SEND && intent.type == "text/plain") {
            val sharedText = intent.getStringExtra(Intent.EXTRA_TEXT)
            if (!sharedText.isNullOrBlank()) {
                binding.etUrl.setText(sharedText)
            }
        }
    }

    private fun onDownloadClicked(url: String) {
        if (url.isEmpty()) {
            Toast.makeText(this, getString(R.string.msg_empty_url), Toast.LENGTH_SHORT).show()
            return
        }
        if (!Patterns.WEB_URL.matcher(url).matches()) {
            Toast.makeText(this, getString(R.string.msg_invalid_url), Toast.LENGTH_SHORT).show()
            return
        }

        if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.P &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.WRITE_EXTERNAL_STORAGE)
            != PackageManager.PERMISSION_GRANTED
        ) {
            pendingDownloadUrl = url
            storagePermissionLauncher.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
            return
        }

        resolveThenDownload(url)
    }

    // Genel platform desteği: TikTok/Instagram/Twitter (X) gibi paylaşım
    // linkleri doğrudan indirilebilir dosya değil, HTML sayfasıdır —
    // DownloadManager'a olduğu gibi verilirse sayfanın HTML'i inmiş olur,
    // video değil. Önce LinkExtractor ile arka planda (ağ çağrısı olduğu
    // için ana thread dışında) gerçek medya URL'sini çözüp, sonucu ana
    // thread'e döndürüp indirmeyi öyle başlatıyoruz. Extractor bir şey
    // bulamazsa (tanınmayan/değişmiş format) orijinal URL ile eski davranış
    // korunur — indirme denemesi hâlâ yapılır.
    private fun resolveThenDownload(url: String) {
        binding.progressBar.visibility = android.view.View.VISIBLE
        binding.progressBar.isIndeterminate = true
        binding.tvStatus.text = getString(R.string.msg_resolving_link)

        Thread {
            val resolvedUrl = LinkExtractor.resolveMediaUrl(url)
            runOnUiThread { startDownload(resolvedUrl) }
        }.start()
    }

    private fun startDownload(url: String) {
        try {
            val fileName = guessFileName(url)
            val request = DownloadManager.Request(Uri.parse(url)).apply {
                setTitle(fileName)
                setDescription(getString(R.string.app_name))
                setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
                setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, fileName)
                setAllowedOverMetered(true)
                setAllowedOverRoaming(true)
            }

            val downloadManager = getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
            downloadManager.enqueue(request)

            binding.progressBar.visibility = android.view.View.VISIBLE
            binding.progressBar.isIndeterminate = true
            binding.tvStatus.text = getString(R.string.msg_download_started)
            Toast.makeText(this, getString(R.string.msg_download_started), Toast.LENGTH_SHORT).show()
        } catch (e: Exception) {
            binding.progressBar.visibility = android.view.View.GONE
            Toast.makeText(this, "Could not start download: ${e.message}", Toast.LENGTH_LONG).show()
        }
    }

    private fun guessFileName(url: String): String {
        return try {
            val decoded = URLDecoder.decode(url, "UTF-8")
            val lastSegment = decoded.substringAfterLast('/').substringBefore('?')
            if (lastSegment.isNotBlank() && lastSegment.contains('.')) {
                lastSegment
            } else {
                val mime = URLConnection.guessContentTypeFromName(url)
                val ext = when {
                    mime?.contains("mp4") == true -> "mp4"
                    else -> "mp4"
                }
                "video_${System.currentTimeMillis()}.$ext"
            }
        } catch (e: Exception) {
            "video_${System.currentTimeMillis()}.mp4"
        }
    }
}
