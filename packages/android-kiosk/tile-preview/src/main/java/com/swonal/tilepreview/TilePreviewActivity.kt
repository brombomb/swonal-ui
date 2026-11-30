package com.swonal.tilepreview

import android.os.Bundle
import android.view.View
import android.widget.Button
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDelegate
import com.swonal.kiosk.R
import com.swonal.kiosk.databinding.ActivityKioskBinding
import com.swonal.kiosk.theme.SwonalThemeTokens
import com.swonal.kiosk.ui.WorkoutTiles
import com.swonal.kiosk.ui.bindFormDemoTile

/** Exercises the production tile layout using fixed data on a separate app identity. */
class TilePreviewActivity : AppCompatActivity() {
    private lateinit var tiles: WorkoutTiles

    override fun onCreate(savedInstanceState: Bundle?) {
        delegate.localNightMode = AppCompatDelegate.MODE_NIGHT_YES
        super.onCreate(savedInstanceState)
        window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_FULLSCREEN or
            View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
        val binding = ActivityKioskBinding.inflate(layoutInflater)
        setContentView(binding.root)

        val palette = SwonalThemeTokens.resolve("dark", "#00F0FF")
        val density = resources.displayMetrics.density
        with(binding) {
            rootContainer.setBackgroundColor(palette.bgCanvas)
            backdropView.applyPalette(palette)
            loadDialView.applyPalette(palette)
            leftCableBar.applyPalette(palette)
            rightCableBar.applyPalette(palette)
            symmetrySliderView.applyPalette(palette)
            velocityGaugeView.applyPalette(palette)
            listOf(topStatusBar, exerciseHeaderCard, formDemoCard, setControlDeck).forEach {
                it.background = palette.surfaceCardDrawable(density, 18f)
            }
            musicDock.background = palette.secondaryBarDrawable(density, 18f)
            telemetryStrip.background = palette.recessedStripDrawable(density, 18f)
            tvHardwareStatus.text = "Tile preview"
            tvRoutinePill.text = "Sample workout"
            tvExerciseTitle.text = "Biceps curl"
            tvExerciseSubtitle.text = "Set 1 of 3 · 10 reps"
            tvCompletedReps.text = "4"
            tvTargetReps.visibility = View.VISIBLE
            tvUpNextTitle.text = "Seated row"
            tvUpNextMeta.text = "3 sets · 8 reps"
            tvUpNextMeta.visibility = View.VISIBLE
            tvWeightCenterInfo.text = "20 lb"
            loadDialView.updateTelemetry(false, 20.0, 0.0, "LB")
            leftCableBar.label = "LEFT"
            rightCableBar.label = "RIGHT"
            ivFormDemo.setImageResource(R.drawable.ic_dumbbell)
            tvFormDemoName.text = tvExerciseTitle.text
            tvFormDemoName.setTextColor(palette.textPrimary)
            tvFormDemoLabel.setTextColor(palette.textMuted)
            btnCloseFormDemo.setColorFilter(palette.textMuted)
            btnRestoreFormDemo.background = palette.elevatedPillDrawable(density, 10f)
            btnRestoreFormDemo.setTextColor(palette.accentInk)
        }

        val previewPreferences = getPreferences(MODE_PRIVATE)
        fun showDemo(shown: Boolean) {
            binding.formDemoCard.visibility = if (shown) View.VISIBLE else View.GONE
            binding.btnRestoreFormDemo.visibility = if (shown) View.GONE else View.VISIBLE
        }
        showDemo(previewPreferences.getBoolean("showDemoPip", true))
        binding.bindFormDemoTile(profile = { "preview" }) { shown ->
            previewPreferences.edit().putBoolean("showDemoPip", shown).apply()
            showDemo(shown)
        }

        tiles = WorkoutTiles(binding)
        tiles.render("preview", telemetryAvailable = true, coachAvailable = true, musicAvailable = true)
        binding.btnQuickPrefs.contentDescription = getString(R.string.workout_edit_tiles)
        binding.btnQuickPrefs.setOnClickListener { tiles.showEditor() }
        binding.profilePillsContainer.addView(Button(this).apply {
            setText(R.string.workout_edit_tiles)
            isAllCaps = false
            setOnClickListener { tiles.showEditor() }
        })
    }

    override fun onDestroy() {
        tiles.dismissEditor()
        super.onDestroy()
    }
}
