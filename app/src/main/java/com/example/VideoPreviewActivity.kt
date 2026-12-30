package com.example

import android.net.Uri
import android.os.Bundle
import android.widget.MediaController
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import com.example.databinding.DialogVideoPreviewBinding

class VideoPreviewActivity : AppCompatActivity() {

    private lateinit var binding: DialogVideoPreviewBinding

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        binding = DialogVideoPreviewBinding.inflate(layoutInflater)
        setContentView(binding.root)

        val videoUrl = intent.getStringExtra(EXTRA_VIDEO_URL).orEmpty()
        applyWindowInsets()

        binding.toolbarVideo.title = "Cloud Video Preview"
        binding.toolbarVideo.subtitle = videoUrl
        binding.toolbarVideo.setNavigationOnClickListener { finish() }

        val mc = MediaController(this)
        mc.setAnchorView(binding.videoView)
        binding.videoView.setMediaController(mc)
        binding.videoView.setVideoURI(Uri.parse(videoUrl))
        binding.videoView.setOnPreparedListener { mp ->
            mp.start()
        }
        binding.videoView.setOnErrorListener { _, what, extra ->
            binding.tvVideoError.text = "Playback Error (what=$what, extra=$extra). Ensure stream URL is accessible."
            binding.tvVideoError.visibility = android.view.View.VISIBLE
            false
        }
    }

    private fun applyWindowInsets() {
        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { _, insets ->
            val sysBars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            binding.appBarLayout.updatePadding(top = sysBars.top)
            insets
        }
    }

    companion object {
        const val EXTRA_VIDEO_URL = "extra_video_url"
    }
}
