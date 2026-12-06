/*
 * Copyright (c) 2010-2026 Belledonne Communications SARL.
 *
 * This file is part of linphone-android
 * (see https://www.linphone.org).
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program. If not, see <http://www.gnu.org/licenses/>.
 */
package org.linphone.utils

import androidx.annotation.WorkerThread
import org.linphone.core.Call

/**
 * Extracts dynamic incoming-call purpose text for bots / webhooks from:
 * 1) SIP headers: X-Call-Purpose, X-Call-Reason, X-Reason, Subject
 * 2) Caller DisplayName separated by " | ", "｜", "|", or " :: "
 *    (e.g. "运维机器人 | 服务器 CPU 96%")
 */
object CallPurposeUtils {
    private val PURPOSE_HEADER_NAMES = listOf(
        "X-Call-Purpose",
        "X-Call-Reason",
        "X-Reason",
        "Subject"
    )

    private val DISPLAY_NAME_SEPARATORS = listOf(
        " | ",
        "｜",
        "|",
        " :: "
    )

    @WorkerThread
    fun extractPurpose(call: Call): String? {
        val remoteParams = call.remoteParams
        for (headerName in PURPOSE_HEADER_NAMES) {
            val fromParams = try {
                remoteParams?.getCustomHeader(headerName)?.trim()
            } catch (_: Throwable) {
                null
            }
            if (!fromParams.isNullOrEmpty()) {
                return fromParams
            }

            val fromToHeader = try {
                call.getToHeader(headerName)?.trim()
            } catch (_: Throwable) {
                null
            }
            if (!fromToHeader.isNullOrEmpty()) {
                return fromToHeader
            }
        }

        val rawDisplayName = call.remoteAddress.displayName
            ?: call.callLog.remoteAddress.displayName
        return splitDisplayName(rawDisplayName)?.second
    }

    @WorkerThread
    fun extractCleanDisplayName(call: Call, fallbackDisplayName: String): String {
        val rawDisplayName = call.remoteAddress.displayName
            ?: call.callLog.remoteAddress.displayName
        val split = splitDisplayName(rawDisplayName)
        return if (split != null && split.first.isNotEmpty()) {
            split.first
        } else {
            fallbackDisplayName
        }
    }

    private fun splitDisplayName(rawDisplayName: String?): Pair<String, String>? {
        val text = rawDisplayName?.trim()
        if (text.isNullOrEmpty()) return null

        for (separator in DISPLAY_NAME_SEPARATORS) {
            val index = text.indexOf(separator)
            if (index > 0) {
                val caller = text.substring(0, index).trim()
                val purpose = text.substring(index + separator.length).trim()
                if (purpose.isNotEmpty()) {
                    return Pair(caller, purpose)
                }
            }
        }
        return null
    }
}
