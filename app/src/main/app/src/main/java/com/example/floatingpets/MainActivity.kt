package com.example.floatingpets

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.View
import android.widget.Button
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.Toast
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.SwitchCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.segmentation.subject.SubjectSegmentation
import com.google.mlkit.vision.segmentation.subject.SubjectSegmenterOptions
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.math.min

class MainActivity : AppCompatActivity() {

    private lateinit var repo: PetRepository
    private lateinit var prefs: SharedPreferences
    private lateinit var toggle: SwitchCompat
    private lateinit var cutoutSwitch: SwitchCompat
    private lateinit var addPhoto: Button
    private lateinit var progress: ProgressBar
    private lateinit var petsContainer: LinearLayout
    private var suppressToggle = false

    private val pickImage = registerForActivityResult(
        ActivityResultContracts.PickVisualMedia()
    ) { uri -> if (uri != null) processImage(uri) }

    private val overlayPerm = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        if (Settings.canDrawOverlays(this)) {
            suppressToggle = true
            toggle.isChecked = true
            suppressToggle = false
            prefs.edit().putBoolean(KEY_ENABLED, true).apply()
            startOverlay()
        }
    }

    private val notifPerm = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) {}

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        repo = PetRepository(this)
        prefs = getSharedPreferences("prefs", MODE_PRIVATE)

        toggle = findViewById(R.id.toggle)
        cutoutSwitch = findViewById(R.id.cutoutSwitch)
        addPhoto = findViewById(R.id.addPhoto)
        progress = findViewById(R.id.progress)
        petsContainer = findViewById(R.id.petsContainer)

        if (Build.VERSION.SDK_INT >= 33) notifPerm.launch(Manifest.permission.POST_NOTIFICATIONS)

        suppressToggle = true
        toggle.isChecked = prefs.getBoolean(KEY_ENABLED, false) && Settings.canDrawOverlays(this)
        suppressToggle = false

        toggle.setOnCheckedChangeListener { _, checked ->
            if (suppressToggle) return@setOnCheckedChangeListener
            if (checked) {
                if (!Settings.canDrawOverlays(this)) {
                    suppressToggle = true
                    toggle.isChecked = false
                    suppressToggle = false
                    requestOverlayPermission()
                } else {
                    prefs.edit().putBoolean(KEY_ENABLED, true).apply()
                    startOverlay()
                }
            } else {
                prefs.edit().putBoolean(KEY_ENABLED, false).apply()
                stopOverlay()
            }
        }

        addPhoto.setOnClickListener {
            pickImage.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
        }

        if (toggle.isChecked) startOverlay()
        refreshList()
    }

    private fun requestOverlayPermission() {
        overlayPerm.launch(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
    }

    private fun startOverlay() {
        ContextCompat.startForegroundService(this, Intent(this, OverlayService::class.java))
    }

    private fun stopOverlay() {
        stopService(Intent(this, OverlayService::class.java))
    }

    private fun reloadOverlayIfRunning() {
        if (prefs.getBoolean(KEY_ENABLED, false) && Settings.canDrawOverlays(this)) {
            try {
                startService(Intent(this, OverlayService::class.java).setAction(OverlayService.ACTION_RELOAD))
            } catch (_: Exception) {}
        }
    }

    private fun processImage(uri: Uri) {
        progress.visibility = View.VISIBLE
        lifecycleScope.launch {
            val ok = withContext(Dispatchers.IO) {
                try {
                    val original = contentResolver.openInputStream(uri)!!.use { BitmapFactory.decodeStream(it) }
                    val cut = if (cutoutSwitch.isChecked) {
                        try { SegmentationHelper.removeBackground(original) } catch (_: Exception) { original }
                    } else original
                    val maxDim = 500
                    val scale = min(maxDim.toFloat() / cut.width, maxDim.toFloat() / cut.height).coerceAtMost(1f)
                    val finalBmp: Bitmap = if (scale < 1f)
                        Bitmap.createScaledBitmap(cut, (cut.width * scale).toInt(), (cut.height * scale).toInt(), true)
                    else cut
                    repo.savePet(finalBmp)
                    true
                } catch (e: Exception) {
                    e.printStackTrace(); false
                }
            }
            progress.visibility = View.GONE
            if (ok) {
                refreshList()
                reloadOverlayIfRunning()
            } else {
                Toast.makeText(this@MainActivity, "Не удалось загрузить картинку", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun refreshList() {
        petsContainer.removeAllViews()
        for (file in repo.listPets()) {
            val item = layoutInflater.inflate(R.layout.item_pet, petsContainer, false)
            item.findViewById<ImageView>(R.id.petImage).setImageBitmap(BitmapFactory.decodeFile(file.absolutePath))
            item.findViewById<ImageButton>(R.id.deleteBtn).setOnClickListener {
                repo.deletePet(file)
                refreshList()
                reloadOverlayIfRunning()
            }
            petsContainer.addView(item)
        }
    }

    companion object { const val KEY_ENABLED = "enabled" }
}

class PetRepository(context: Context) {
    private val dir = File(context.filesDir, "pets").apply { mkdirs() }
    fun listPets(): List<File> = dir.listFiles()?.sortedBy { it.name } ?: emptyList()
    fun savePet(bitmap: Bitmap): File {
        val file = File(dir, "pet_${System.currentTimeMillis()}.png")
        file.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        return file
    }
    fun deletePet(file: File) { file.delete() }
}

object SegmentationHelper {
    suspend fun removeBackground(bitmap: Bitmap): Bitmap {
        val options = SubjectSegmenterOptions.Builder().enableForegroundBitmap().build()
        val segmenter = SubjectSegmentation.getClient(options)
        try {
            val image = InputImage.fromBitmap(bitmap, 0)
            val result = segmenter.process(image).await()
            return result.foregroundBitmap ?: bitmap
        } finally {
            segmenter.close()
        }
    }
}
