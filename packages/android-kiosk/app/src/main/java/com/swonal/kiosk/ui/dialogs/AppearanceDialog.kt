package com.swonal.kiosk.ui.dialogs

import android.content.ActivityNotFoundException
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.lifecycle.lifecycleScope
import com.swonal.kiosk.model.WorkoutSkin
import com.swonal.kiosk.ui.MainActivity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class AppearanceDialog : BaseSwonalDialog() {
    private var body: LinearLayout? = null
    private var pendingExport: String? = null

    private val openFile = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@registerForActivityResult
        val resolver = requireContext().contentResolver
        viewLifecycleOwner.lifecycleScope.launch {
            try {
                val text = withContext(Dispatchers.IO) {
                    requireNotNull(resolver.openInputStream(uri)) { "Unable to open skin file." }.use(WorkoutSkin::read)
                }
                install(text)
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (e: Exception) {
                notice(e.localizedMessage ?: "Unable to import skin.")
            }
        }
    }

    private val saveFile = registerForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        val text = pendingExport
        pendingExport = null
        if (uri == null || text == null) return@registerForActivityResult
        val resolver = requireContext().contentResolver
        viewLifecycleOwner.lifecycleScope.launch {
            try {
                withContext(Dispatchers.IO) {
                    requireNotNull(resolver.openOutputStream(uri, "wt")) { "Unable to open destination." }
                        .bufferedWriter(Charsets.UTF_8).use { it.write(text) }
                }
                notice("Skin exported")
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (e: Exception) {
                notice(e.localizedMessage ?: "Unable to export skin.")
            }
        }
    }

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        pendingExport = savedInstanceState?.getString("export")
        val root = createCardRoot(20)
        root.addView(createDialogHeader("Appearance"))
        val content = LinearLayout(requireContext()).apply { orientation = LinearLayout.VERTICAL }
        body = content
        root.addView(MaxHeightScrollView(requireContext(), resources.displayMetrics.heightPixels * 2 / 3).apply { addView(content) })
        render()
        return root
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString("export", pendingExport)
    }

    override fun onDestroyView() {
        body = null
        super.onDestroyView()
    }

    private fun render() {
        val content = body ?: return
        content.removeAllViews()
        val profile = repo.uiStateFlow.value.activeUser
        if (profile == null) {
            content.addView(makeSectionLabel("Select a profile to choose a theme"))
            return
        }
        val library = app.workoutSkins
        val selected = library.selected(profile.id)
        content.addView(makeSectionLabel("Theme"))
        val group = RadioGroup(requireContext())
        for (skin in library.choices()) {
            val radio = RadioButton(requireContext()).apply {
                id = View.generateViewId()
                text = skin.name
                setTextColor(palette.textPrimary)
                minHeight = dp(48)
                setOnClickListener {
                    if (repo.uiStateFlow.value.activeUser?.id == profile.id) {
                        library.select(profile.id, skin)
                        refresh()
                    } else dismiss()
                }
            }
            group.addView(radio)
            if (skin.id == selected.id) group.check(radio.id)
        }
        content.addView(group)
        content.addView(makePillButton("Import skin file") {
            try { openFile.launch(arrayOf("*/*")) }
            catch (_: ActivityNotFoundException) { edit("Paste skin JSON", "") }
        })
        val custom = selected.id != "classic" && selected.id != "minimalist"
        val template = when (selected.id) {
            "classic" -> WorkoutSkin.starter.copy(layout = "classic", repsSide = "left")
            "minimalist" -> WorkoutSkin.starter.copy(tileOrder = listOf("record", "telemetry"),
                tileScalePercent = mapOf("reps" to 125), minimizedTiles = setOf("telemetry"))
            else -> selected
        }
        content.addView(makePillButton(if (custom) "Edit skin" else "Create skin") {
            edit("Skin template", if (custom && template.version < Int.MAX_VALUE)
                template.copy(version = template.version + 1).document() else template.document())
        })
        content.addView(makePillButton(if (custom) "Export skin" else "Export starter template") {
            pendingExport = template.document()
            try { saveFile.launch("${template.id}.swonal.json") }
            catch (_: ActivityNotFoundException) { pendingExport = null; edit("Skin template", template.document()) }
        })
        if (custom) content.addView(makePillButton("Remove skin") {
            AlertDialog.Builder(requireContext()).setTitle("Remove ${selected.name}?")
                .setMessage("Profiles using this skin will switch to Classic.")
                .setNegativeButton("Cancel", null).setPositiveButton("Remove") { _, _ ->
                    library.remove(selected)
                    refresh()
                }.show()
        })
    }

    private fun edit(title: String, text: String) {
        val input = makeInput("Skin JSON", text).apply {
            setSingleLine(false)
            maxLines = 10
            setHorizontallyScrolling(false)
            setSelectAllOnFocus(false)
        }
        val dialog = AlertDialog.Builder(requireContext()).setTitle(title).setView(input)
            .setNegativeButton("Cancel", null).setPositiveButton("Save skin", null).create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                if (install(input.text.toString())) dialog.dismiss()
            }
        }
        dialog.show()
    }

    private fun install(text: String): Boolean {
        return try {
            val skin = app.workoutSkins.install(text)
            refresh()
            notice("Saved ${skin.name} v${skin.version}")
            true
        } catch (e: IllegalArgumentException) {
            notice(e.localizedMessage?.take(160) ?: "Invalid skin file.")
            false
        }
    }

    private fun refresh() {
        (activity as? MainActivity)?.refreshWorkoutTheme()
        render()
    }

    private fun notice(message: String) {
        Toast.makeText(requireContext(), message, Toast.LENGTH_LONG).show()
    }
}
