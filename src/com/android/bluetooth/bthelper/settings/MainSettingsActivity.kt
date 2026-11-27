/*
 * SPDX-FileCopyrightText: TheParasiteProject
 * SPDX-FileCopyrightText: 2026 The ExpressiveOS Project
 * SPDX-License-Identifier: GPL-3.0-or-later
 * License-Filename: LICENSE
 */
package com.android.bluetooth.bthelper.settings

import android.os.Bundle
import com.android.settingslib.collapsingtoolbar.CollapsingToolbarBaseActivity
import com.android.settingslib.collapsingtoolbar.R
import com.android.settingslib.widget.ExpressiveDesignEnabledProvider

class MainSettingsActivity : CollapsingToolbarBaseActivity(), ExpressiveDesignEnabledProvider {
    override fun isExpressiveDesignEnabled(): Boolean = true

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        if (savedInstanceState == null) {
            supportFragmentManager
                .beginTransaction()
                .setReorderingAllowed(true)
                .replace(R.id.content_frame, MainSettingsFragment())
                .commit()
        }
    }
}
