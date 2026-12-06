package app.vibe.player.ui

import android.app.Activity
import android.text.method.PasswordTransformationMethod
import android.view.inputmethod.EditorInfo
import androidx.appcompat.app.AlertDialog
import androidx.core.content.ContextCompat
import app.vibe.player.R
import app.vibe.player.Server
import app.vibe.player.databinding.DialogServerBinding

object ServerDialog {
    fun show(activity: Activity, preset: Server? = null, onDone: (Server) -> Unit) {
        val binding = DialogServerBinding.inflate(activity.layoutInflater)
        binding.host.setText(preset?.host.orEmpty())
        binding.share.setText(preset?.share.orEmpty())
        binding.user.setText(preset?.user.orEmpty())
        binding.pass.setText(preset?.pass.orEmpty())
        binding.domain.setText(preset?.domain.orEmpty())
        binding.showPass.setOnCheckedChangeListener { _, shown ->
            binding.pass.transformationMethod = if (shown) null else PasswordTransformationMethod.getInstance()
            binding.pass.setSelection(binding.pass.text.length)
        }
        val dialog = AlertDialog.Builder(activity, R.style.Theme_Vibe_Dialog)
            .setTitle("SMB server")
            .setView(binding.root)
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Connect", null)
            .create()
        binding.domain.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_DONE) {
                dialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
                true
            } else false
        }
        dialog.setOnShowListener {
            val amber = ContextCompat.getColor(activity, R.color.amber)
            val mute = ContextCompat.getColor(activity, R.color.mute)
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setTextColor(amber)
            dialog.getButton(AlertDialog.BUTTON_NEGATIVE).setTextColor(mute)
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val host = binding.host.text.toString().trim()
                if (host.isBlank()) {
                    binding.host.error = "Need an address"
                    binding.host.requestFocus()
                    return@setOnClickListener
                }
                dialog.dismiss()
                onDone(
                    Server(
                        id = preset?.id.orEmpty(),
                        host = host,
                        share = binding.share.text.toString().trim(),
                        user = binding.user.text.toString().trim(),
                        pass = binding.pass.text.toString(),
                        domain = binding.domain.text.toString().trim(),
                    )
                )
            }
            if (preset?.host.isNullOrBlank()) binding.host.requestFocus() else binding.share.requestFocus()
        }
        dialog.show()
        dialog.window?.setLayout((activity.resources.displayMetrics.density * 460).toInt(), android.view.ViewGroup.LayoutParams.WRAP_CONTENT)
    }
}
