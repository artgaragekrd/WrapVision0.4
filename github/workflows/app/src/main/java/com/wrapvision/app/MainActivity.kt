package com.wrapvision.app

import android.Manifest
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Typeface
import android.net.Uri
import android.os.Bundle
import android.view.View
import android.widget.Button
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import android.util.Size
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import androidx.core.content.ContextCompat

class MainActivity : AppCompatActivity() {

    private lateinit var homeScreen: View
    private lateinit var cameraScreen: View
    private lateinit var cameraPreview: PreviewView
    private lateinit var colorSwatch: View
    private lateinit var colorCode: TextView
    private lateinit var bodyModeButton: Button
    private lateinit var partsModeButton: Button
    private lateinit var finishButton: Button
    private lateinit var modeStatus: TextView
    private lateinit var maskOverlay: WrapVisionMaskOverlay

    private var cameraProvider: ProcessCameraProvider? = null
    private var analysisExecutor: ExecutorService? = null
    private var onnxModel: RfdetrOnnxModel? = null
    @Volatile private var selectedColor: Int = Color.rgb(40, 45, 55)
    private var selectedColorCode = "ЦВЕТ НЕ ВЫБРАН"
    @Volatile private var selectedMode = MODE_BODY
    private var selectedFinish = FINISH_GLOSS
    @Volatile private var selectedPart = "Капот"

    private val cameraPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) openCamera() else Toast.makeText(
                this, "Необходимо разрешить доступ к камере", Toast.LENGTH_LONG
            ).show()
        }

    private val colorPicker =
        registerForActivityResult(ActivityResultContracts.GetContent()) { uri: Uri? ->
            uri?.let { readSampleColor(it) }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = Color.rgb(7, 10, 15)
        window.navigationBarColor = Color.rgb(7, 10, 15)
        setContentView(R.layout.activity_main)

        homeScreen = findViewById(R.id.homeScreen)
        cameraScreen = findViewById(R.id.cameraScreen)
        cameraPreview = findViewById(R.id.cameraPreview)
        maskOverlay = findViewById(R.id.carMaskOverlay)
        colorSwatch = findViewById(R.id.colorSwatch)
        colorCode = findViewById(R.id.colorCode)
        bodyModeButton = findViewById(R.id.bodyModeButton)
        partsModeButton = findViewById(R.id.partsModeButton)
        finishButton = findViewById(R.id.finishButton)
        modeStatus = findViewById(R.id.modeStatus)

        val startPreviewButton = findViewById<Button>(R.id.startPreviewButton)
        val chooseColorButton = findViewById<Button>(R.id.chooseColorButton)
        val projectsButton = findViewById<Button>(R.id.projectsButton)
        val backHomeButton = findViewById<Button>(R.id.backHomeButton)

        listOf(
            startPreviewButton, chooseColorButton, projectsButton,
            bodyModeButton, partsModeButton, finishButton, backHomeButton
        ).forEach(::applyNeonButtonStyle)

        listOf(startPreviewButton, chooseColorButton, projectsButton).forEach(::removeButtonIcons)

        homeScreen.visibility = View.VISIBLE
        cameraScreen.visibility = View.GONE
        updateSelectedColor()
        updateModeButtons()
        updateFinishButton()

        startPreviewButton.setOnClickListener { requestCamera() }
        chooseColorButton.setOnClickListener { colorPicker.launch("image/*") }
        projectsButton.setOnClickListener {
            Toast.makeText(this, "Раздел проектов будет добавлен следующим этапом", Toast.LENGTH_SHORT).show()
        }
        backHomeButton.setOnClickListener { returnHome() }

        bodyModeButton.setOnClickListener {
            selectedMode = MODE_BODY
            updateModeButtons()
            Toast.makeText(this, "Выбран режим: весь кузов", Toast.LENGTH_SHORT).show()
        }

        partsModeButton.setOnClickListener {
            selectedMode = MODE_PARTS
            updateModeButtons()
            showPartsPicker()
        }

        finishButton.setOnClickListener { showFinishPicker() }
    }

    private fun applyNeonButtonStyle(button: Button) {
        button.backgroundTintList = null
        button.background = ContextCompat.getDrawable(this, R.drawable.bg_button_neon)
        button.setTextColor(Color.rgb(235, 246, 255))
        button.typeface = Typeface.create("sans-serif-condensed", Typeface.BOLD)
        button.letterSpacing = 0.045f
        button.isAllCaps = false
        button.compoundDrawableTintList = ColorStateList.valueOf(Color.rgb(0, 185, 255))
        button.elevation = 5f * resources.displayMetrics.density
        button.stateListAnimator = null
    }

    private fun removeButtonIcons(button: Button) {
        button.setCompoundDrawables(null, null, null, null)
        button.setCompoundDrawablesRelative(null, null, null, null)
    }

    private fun updateSelectedColor() {
        colorSwatch.backgroundTintList = ColorStateList.valueOf(selectedColor)
        colorCode.text = selectedColorCode
        if (::maskOverlay.isInitialized) maskOverlay.invalidate()
    }

    private fun updateModeButtons() {
        val bodySelected = selectedMode == MODE_BODY
        bodyModeButton.isSelected = bodySelected
        partsModeButton.isSelected = !bodySelected
        bodyModeButton.setBackgroundResource(
            if (bodySelected) R.drawable.bg_button_selected else R.drawable.bg_button_secondary
        )
        partsModeButton.setBackgroundResource(
            if (!bodySelected) R.drawable.bg_button_selected else R.drawable.bg_button_secondary
        )
        bodyModeButton.backgroundTintList = null
        partsModeButton.backgroundTintList = null
        modeStatus.text = if (bodySelected) {
            "РЕЖИМ: ВЕСЬ КУЗОВ"
        } else {
            "РЕЖИМ: ОТДЕЛЬНЫЕ ЭЛЕМЕНТЫ • $selectedPart"
        }
    }

    private fun updateFinishButton() {
        finishButton.text = "ПОКРЫТИЕ: $selectedFinish"
    }

    private fun showPartsPicker() {
        val labels = arrayOf(
            "Капот", "Передний бампер", "Задний бампер",
            "Переднее левое крыло", "Переднее правое крыло",
            "Передняя левая дверь", "Передняя правая дверь",
            "Задняя левая дверь", "Задняя правая дверь",
            "Крыша", "Левая стойка", "Правая стойка",
            "Левое зеркало", "Правое зеркало",
            "Крышка багажника", "Задняя дверь / крышка багажника"
        )
        val selectedIndex = labels.indexOf(selectedPart).coerceAtLeast(0)
        AlertDialog.Builder(this)
            .setTitle("ВЫБЕРИТЕ ДЕТАЛЬ КУЗОВА")
            .setSingleChoiceItems(labels, selectedIndex) { dialog, which ->
                selectedPart = labels[which]
                selectedMode = MODE_PARTS
                updateModeButtons()
                dialog.dismiss()
                Toast.makeText(this, "Выбрана деталь: $selectedPart", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("ОТМЕНА", null)
            .show()
    }

    private fun showFinishPicker() {
        val finishes = arrayOf(
            "ГЛЯНЕЦ", "МАТ", "САТИН", "МЕТАЛЛИК",
            "ПЕРЛАМУТР", "ХРОМ", "КАРБОН"
        )
        val selectedIndex = finishes.indexOf(selectedFinish).coerceAtLeast(0)
        AlertDialog.Builder(this)
            .setTitle("ТИП ВИНИЛОВОЙ ПЛЁНКИ")
            .setSingleChoiceItems(finishes, selectedIndex) { dialog, which ->
                selectedFinish = finishes[which]
                updateFinishButton()
                dialog.dismiss()
                Toast.makeText(this, "Покрытие: $selectedFinish", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("ОТМЕНА", null)
            .show()
    }

    private fun requestCamera() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) ==
            PackageManager.PERMISSION_GRANTED
        ) openCamera() else cameraPermission.launch(Manifest.permission.CAMERA)
    }

    private fun openCamera() {
        homeScreen.visibility = View.GONE
        cameraScreen.visibility = View.VISIBLE
        cameraPreview.visibility = View.VISIBLE
        val future = ProcessCameraProvider.getInstance(this)
        future.addListener({
            try {
                val provider = future.get()
                cameraProvider = provider
                provider.unbindAll()

                val preview = Preview.Builder().build().also {
                    it.surfaceProvider = cameraPreview.surfaceProvider
                }
                val analysis = ImageAnalysis.Builder()
                    .setTargetResolution(Size(640, 480))
                    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                    .build()

                val executor = Executors.newSingleThreadExecutor()
                analysisExecutor = executor
                executor.execute {
                    try {
                        val model = RfdetrOnnxModel(applicationContext)
                        onnxModel = model
                        val classNames = WrapVisionClasses(applicationContext).names
                        val analyzer = WrapVisionFrameAnalyzer(
                            model = model,
                            classNames = classNames,
                            modeProvider = { selectedMode },
                            selectedPartProvider = { selectedPart },
                            onResult = { message ->
                                runOnUiThread {
                                    if (cameraScreen.visibility == View.VISIBLE) modeStatus.text = message
                                }
                            },
                            onMask = { bitmap ->
                                runOnUiThread {
                                    if (cameraScreen.visibility == View.VISIBLE) maskOverlay.setMask(bitmap)
                                    else bitmap?.recycle()
                                }
                            },
                            filmColorProvider = { selectedColor },
                            finishProvider = { selectedFinish }
                        )
                        analysis.setAnalyzer(executor, analyzer)
                        runOnUiThread {
                            try {
                                provider.bindToLifecycle(
                                    this, CameraSelector.DEFAULT_BACK_CAMERA, preview, analysis
                                )
                                Toast.makeText(
                                    this, "ONNX-модель загружена, анализ кадров запущен",
                                    Toast.LENGTH_SHORT
                                ).show()
                            } catch (bindError: Exception) {
                                Toast.makeText(
                                    this, "Ошибка подключения камеры: ${bindError.message}",
                                    Toast.LENGTH_LONG
                                ).show()
                                returnHome()
                            }
                        }
                    } catch (modelError: Exception) {
                        runOnUiThread {
                            Toast.makeText(
                                this, "Не удалось загрузить ONNX: ${modelError.message}",
                                Toast.LENGTH_LONG
                            ).show()
                            returnHome()
                        }
                    }
                }
            } catch (e: Exception) {
                Toast.makeText(this, "Не удалось запустить камеру: ${e.message}", Toast.LENGTH_LONG).show()
                returnHome()
            }
        }, ContextCompat.getMainExecutor(this))
    }

    private fun returnHome() {
        cameraProvider?.unbindAll()
        analysisExecutor?.execute {
            try { onnxModel?.close() } catch (_: Exception) { }
            onnxModel = null
        }
        analysisExecutor?.shutdown()
        analysisExecutor = null
        maskOverlay.clearMask()
        cameraPreview.visibility = View.GONE
        cameraScreen.visibility = View.GONE
        homeScreen.visibility = View.VISIBLE
        updateModeButtons()
    }

    private fun readSampleColor(uri: Uri) {
        var bitmap: Bitmap? = null
        try {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
            require(bounds.outWidth > 0 && bounds.outHeight > 0) { "Invalid image" }

            var sample = 1
            while (bounds.outWidth / sample > 1024 || bounds.outHeight / sample > 1024) sample *= 2
            val options = BitmapFactory.Options().apply { inSampleSize = sample }
            bitmap = contentResolver.openInputStream(uri)?.use {
                BitmapFactory.decodeStream(it, null, options)
            }
            val image = bitmap ?: throw IllegalArgumentException("No bitmap")

            val left = image.width / 3
            val right = image.width * 2 / 3
            val top = image.height / 3
            val bottom = image.height * 2 / 3
            var red = 0L
            var green = 0L
            var blue = 0L
            var count = 0L
            val step = maxOf(1, minOf(image.width, image.height) / 100)

            for (y in top until bottom step step) {
                for (x in left until right step step) {
                    val pixel = image.getPixel(x, y)
                    red += Color.red(pixel)
                    green += Color.green(pixel)
                    blue += Color.blue(pixel)
                    count++
                }
            }
            require(count > 0) { "Empty sample" }

            selectedColor = Color.rgb(
                (red / count).toInt(), (green / count).toInt(), (blue / count).toInt()
            )
            selectedColorCode = String.format("#%06X", 0xFFFFFF and selectedColor)
            updateSelectedColor()
            Toast.makeText(this, "Выбран цвет: $selectedColorCode", Toast.LENGTH_SHORT).show()
        } catch (e: Exception) {
            Toast.makeText(this, "Не удалось обработать изображение", Toast.LENGTH_SHORT).show()
        } finally {
            bitmap?.recycle()
        }
    }

    override fun onDestroy() {
        cameraProvider?.unbindAll()
        try { onnxModel?.close() } catch (_: Exception) { }
        analysisExecutor?.shutdown()
        super.onDestroy()
    }

    @Deprecated("Deprecated in Android")
    override fun onBackPressed() {
        if (::cameraScreen.isInitialized && cameraScreen.visibility == View.VISIBLE) returnHome()
        else super.onBackPressed()
    }

    companion object {
        private const val MODE_BODY = "body"
        private const val MODE_PARTS = "parts"
        private const val FINISH_GLOSS = "ГЛЯНЕЦ"
    }
}
