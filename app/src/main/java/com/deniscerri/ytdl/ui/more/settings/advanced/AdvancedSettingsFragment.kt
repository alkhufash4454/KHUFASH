package com.deniscerri.ytdl.ui.more.settings.advanced

import android.annotation.SuppressLint
import android.content.DialogInterface
import android.graphics.Typeface
import android.os.Bundle
import android.widget.LinearLayout
import android.widget.TextView
import androidx.navigation.fragment.findNavController
import androidx.preference.Preference
import androidx.preference.PreferenceManager
import androidx.recyclerview.widget.ItemTouchHelper
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.deniscerri.ytdl.R
import com.deniscerri.ytdl.ui.adapter.SortableTextItemAdapter
import com.deniscerri.ytdl.ui.more.settings.BaseSettingsFragment
import com.deniscerri.ytdl.ui.more.settings.SettingsRegistry
import com.deniscerri.ytdl.util.UiUtil
import com.google.android.material.dialog.MaterialAlertDialogBuilder


class AdvancedSettingsFragment : BaseSettingsFragment() {
    override val title: Int = R.string.advanced
    @SuppressLint("RestrictedApi")
    override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
        val preferenceXMLRes = R.xml.advanced_preferences
        setPreferencesFromResource(preferenceXMLRes, rootKey)
        SettingsRegistry.bindFragment(this, preferenceXMLRes)

        val prefs = PreferenceManager.getDefaultSharedPreferences(requireActivity())
        val editor = prefs.edit()


        // KHUFASH root support: optional su check, app works with or without root
        findPreference<Preference>("root_access_check")?.let { pref ->
            pref.setOnPreferenceClickListener {
                pref.summary = "Checking root..."
                Thread {
                    val result = runCatching {
                        val proc = Runtime.getRuntime().exec(arrayOf("su", "-c", "id"))
                        val out = proc.inputStream.bufferedReader().readText()
                        val code = proc.waitFor()
                        if (code == 0 && out.contains("uid=0")) "Root granted ✓" else "Root denied / not available"
                    }.getOrElse { "Root not available on this device" }
                    prefs.edit().putBoolean("root_granted", result.startsWith("Root granted")).apply()
                    activity?.runOnUiThread { pref.summary = result }
                }.start()
                true
            }
            if (prefs.getBoolean("root_granted", false)) pref.summary = "Root granted ✓"
        }

        findPreference<Preference>("reset_preferences")?.setOnPreferenceClickListener {
            UiUtil.showGenericConfirmDialog(requireContext(), getString(R.string.reset), getString(R.string.reset_preferences_in_screen)) {
                resetPreferences(editor, preferenceXMLRes)
                requireActivity().recreate()
                findNavController().currentDestination?.id?.apply {
                    findNavController().popBackStack(this,true)
                    findNavController().navigate(this)
                }
            }
            true
        }

    }
}