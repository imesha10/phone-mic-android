package com.phonemic.handy.ui

import androidx.annotation.StringRes
import com.phonemic.handy.R
import com.phonemic.handy.net.Refusal

@get:StringRes
val Refusal.titleRes: Int
    get() = when (this) {
        Refusal.UPDATE_HANDY -> R.string.refusal_update_handy
        Refusal.UPDATE_PHONE -> R.string.refusal_update_phone
        Refusal.WRONG_PC -> R.string.refusal_wrong_pc
        Refusal.NOT_PAIRED, Refusal.NOT_PAIRING -> R.string.refusal_not_paired
    }

@get:StringRes
val Refusal.detailRes: Int
    get() = when (this) {
        Refusal.UPDATE_HANDY -> R.string.refusal_update_handy_detail
        Refusal.UPDATE_PHONE -> R.string.refusal_update_phone_detail
        Refusal.WRONG_PC -> R.string.refusal_wrong_pc_detail
        Refusal.NOT_PAIRED, Refusal.NOT_PAIRING -> R.string.refusal_not_paired_detail
    }
