/*
 * SPDX-FileCopyrightText: TheParasiteProject
 * SPDX-License-Identifier: GPL-3.0-or-later
 * License-Filename: LICENSE
 */
package com.android.bluetooth.bthelper.adapter.slices

import android.content.Context
import android.content.res.TypedArray
import android.net.Uri
import android.util.Log
import android.view.ContextThemeWrapper
import androidx.slice.Slice
import androidx.slice.SliceProvider
import androidx.slice.builders.ListBuilder
import com.android.bluetooth.bthelper.adapter.Constants
import com.android.bluetooth.bthelper.adapter.R
import com.android.settingslib.widget.theme.R as themeR

class BtHelperSliceProvider : SliceProvider() {

    private var mContext: Context? = null

    override fun onCreateSliceProvider(): Boolean {
        try {
            mContext = context
        } catch (e: NullPointerException) {
            Log.e(TAG, "Error in onCreateSliceProvider", e)
        }
        return true
    }

    override fun onBindSlice(sliceUri: Uri): Slice? {
        if (mContext == null) {
            return null
        }
        val authority: String? = sliceUri.authority
        if (authority != Constants.AUTHORITY_SLICE) {
            return null
        }
        val path: String? = sliceUri.path
        when (path) {
            Constants.SLICE_BTHELPER -> return createBtHelperSlice(sliceUri)
        }
        return null
    }

    private fun createBtHelperSlice(sliceUri: Uri): Slice? {
        val context = mContext ?: return null
        val themedContext =
            ContextThemeWrapper(context, themeR.style.Theme_SubSettingsBase_Expressive)

        val MORE_SETTINGS_TITLE: String = themedContext.getString(R.string.more_settings_title)
        val MORE_SETTINGS_SUBTITLE: String =
            themedContext.getString(R.string.more_settings_subtitle)

        val listBuilder: ListBuilder = ListBuilder(themedContext, sliceUri, INFINITY)

        listBuilder.addRow(
            SliceCreator(
                    R.drawable.ic_chevron_right,
                    MORE_SETTINGS_TITLE,
                    MORE_SETTINGS_SUBTITLE,
                    false,
                    Constants.ACTION_PENDING_INTENT,
                    Constants.EXTRA_NONE,
                    themedContext,
                    Constants.SLICE_MAIN,
                )
                .getSettingRow(sliceUri)
        )

        listBuilder.setAccentColor(getColorAccentDefaultColor(themedContext))
        return listBuilder.build()
    }

    companion object {
        const val TAG: String = "BtHelperSliceProvider"

        /** Constant representing infinity. */
        private const val INFINITY: Long = -1

        private fun getColorAccentDefaultColor(themedContext: Context): Int {
            val fallbackColor =
                themedContext.getColor(themeR.color.settingslib_materialColorPrimary)
            return getColorAttrDefaultColor(
                themedContext,
                android.R.attr.colorAccent,
                fallbackColor,
            )
        }

        private fun getColorAttrDefaultColor(context: Context, attr: Int, defValue: Int): Int {
            val ta: TypedArray = context.obtainStyledAttributes(intArrayOf(attr))
            return try {
                ta.getColor(0, defValue)
            } finally {
                ta.recycle()
            }
        }
    }
}
