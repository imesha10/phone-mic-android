package com.phonemic.handy.ui

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import androidx.core.view.isVisible
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import com.phonemic.handy.R
import com.phonemic.handy.databinding.BottomSheetPairingBinding
import com.phonemic.handy.net.Refusal
import com.phonemic.handy.pairing.Pairing
import com.phonemic.handy.pairing.PairingFailure
import com.phonemic.handy.pairing.PairingState
import kotlinx.coroutines.launch

/**
 * Shows [Pairing] and lets the user compare the codes. Goes away by itself when there is nothing
 * left to do; `MainActivity` takes over once the phone is paired.
 */
class PairingBottomSheet : BottomSheetDialogFragment() {
    private var _binding: BottomSheetPairingBinding? = null
    private val binding get() = _binding!!

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        isCancelable = false // A stray tap outside the sheet mustn't end the pairing.
    }

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        _binding = BottomSheetPairingBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onStart() {
        super.onStart()
        dialog?.window?.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        (dialog as? BottomSheetDialog)?.behavior?.apply {
            state = BottomSheetBehavior.STATE_EXPANDED
            skipCollapsed = true
        }
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        binding.btnPairingCancel.setOnClickListener { Pairing.close() }
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                Pairing.state.collect(::render)
            }
        }
    }

    private fun render(state: PairingState) {
        binding.progressPairing.isVisible = state is PairingState.Searching
        binding.tvPairingCode.isVisible = state is PairingState.Comparing
        when (state) {
            is PairingState.Searching -> when {
                state.refusal == Refusal.NOT_PAIRING -> show(
                    title = getString(R.string.pairing_found_title),
                    message = getString(R.string.pairing_found),
                    hint = getString(R.string.pairing_found_hint),
                    action = null
                )
                state.refusal != null -> show(
                    title = getString(state.refusal.titleRes),
                    message = getString(state.refusal.detailRes),
                    hint = getString(R.string.pairing_searching),
                    action = null
                )
                state.noAnswer -> show(
                    title = getString(R.string.no_answer),
                    message = getString(R.string.no_answer_detail),
                    hint = getString(R.string.pairing_searching_hint),
                    action = null
                )
                else -> show(
                    title = getString(R.string.pairing_title),
                    message = getString(R.string.pairing_searching),
                    hint = getString(R.string.pairing_searching_hint),
                    action = null
                )
            }
            is PairingState.Comparing -> {
                binding.tvPairingCode.text = getString(R.string.pairing_code, state.code.take(3), state.code.drop(3))
                // One digit at a time, instead of one large number.
                binding.tvPairingCode.contentDescription = state.code.toList().joinToString(" ")
                if (state.confirmed) {
                    show(
                        title = getString(R.string.pairing_confirmed_title),
                        message = getString(R.string.pairing_confirmed, state.pcName),
                        hint = null,
                        action = null
                    )
                } else {
                    show(
                        title = getString(R.string.pairing_compare_title, state.pcName),
                        message = null,
                        hint = getString(R.string.pairing_compare_hint),
                        action = R.string.action_codes_match to Pairing::confirm
                    )
                }
            }
            is PairingState.Failed -> show(
                title = getString(R.string.pairing_failed_title),
                message = getString(state.reason.messageRes),
                hint = null,
                action = R.string.action_try_again to { Pairing.start(requireContext()) },
                cancelLabel = R.string.action_close
            )
            is PairingState.Paired, PairingState.Idle -> dismiss()
        }
    }

    private fun show(
        title: String,
        message: String?,
        hint: String?,
        action: Pair<Int, () -> Unit>?,
        cancelLabel: Int = R.string.action_cancel
    ) {
        binding.tvPairingTitle.text = title
        binding.tvPairingMessage.text = message
        binding.tvPairingMessage.isVisible = message != null
        binding.tvPairingHint.text = hint
        binding.tvPairingHint.isVisible = hint != null
        binding.btnPairingAction.isVisible = action != null
        action?.let { (label, onClick) ->
            binding.btnPairingAction.setText(label)
            binding.btnPairingAction.setOnClickListener { onClick() }
        }
        binding.btnPairingCancel.setText(cancelLabel)
    }

    private val PairingFailure.messageRes: Int
        get() = when (this) {
            PairingFailure.TIMED_OUT -> R.string.pairing_failed_timed_out
            PairingFailure.CANCELLED_ON_PC -> R.string.pairing_failed_cancelled
            PairingFailure.CONNECTION_LOST -> R.string.pairing_failed_connection_lost
            PairingFailure.NOT_GENUINE -> R.string.pairing_failed_not_genuine
            PairingFailure.NOT_SAVED -> R.string.pairing_failed_not_saved
            PairingFailure.NO_KEY -> R.string.pairing_failed_no_key
        }

    override fun onDestroyView() {
        _binding = null
        super.onDestroyView()
    }

    companion object {
        const val TAG = "PairingBottomSheet"
    }
}
