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
package org.linphone.notifications

import android.content.Context
import android.content.SharedPreferences
import android.content.pm.PackageInfo
import android.os.Build
import android.os.Bundle
import android.util.Base64
import androidx.core.content.pm.PackageInfoCompat
import com.google.android.gms.cloudmessaging.Rpc
import com.google.firebase.FirebaseApp
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.UUID
import org.linphone.core.tools.Log

/**
 * Fetches an FCM registration token directly via Google Play Services local IPC
 * ([Rpc.send]) without contacting firebaseinstallations.googleapis.com from the
 * app's own UID. This allows apps that are not routed through a VPN/proxy to
 * obtain valid FCM tokens as long as Google Play Services has connectivity.
 */
object GmsFcmTokenHelper {
    private const val TAG = "[GMS FCM Token]"

    private const val PREFS_NAME = "linphone_gms_fcm"
    private const val KEY_FID = "fid"
    private const val KEY_CACHED_TOKEN = "cached_token"
    private const val KEY_CACHED_SENDER = "cached_sender"
    private const val KEY_CACHED_APP_VER = "cached_app_ver"

    private const val GMS_PACKAGE = "com.google.android.gms"
    private const val DEFAULT_FIREBASE_APP_NAME = "[DEFAULT]"
    private const val SCOPE_ALL = "*"
    private const val CLIENT_VERSION = "fcm-25.0.0"

    private const val EXTRA_SCOPE = "scope"
    private const val EXTRA_SENDER = "sender"
    private const val EXTRA_SUBTYPE = "subtype"
    private const val EXTRA_REGISTRATION_ID = "registration_id"
    private const val EXTRA_ERROR = "error"
    private const val CMD_RST = "RST"

    private const val PARAM_GMP_APP_ID = "gmp_app_id"
    private const val PARAM_GMS_VER = "gmsv"
    private const val PARAM_OS_VER = "osv"
    private const val PARAM_APP_VER_CODE = "app_ver"
    private const val PARAM_APP_VER_NAME = "app_ver_name"
    private const val PARAM_FIREBASE_APP_NAME_HASH = "firebase-app-name-hash"
    private const val PARAM_INSTANCE_ID = "appid"
    private const val PARAM_CLIENT_VER = "cliv"

    private const val FID_4BIT_PREFIX = 0x70
    private const val REMOVE_PREFIX_MASK = 0x0F
    private const val FID_LENGTH = 22

    fun resolveSenderId(context: Context): String {
        val fromFirebase = try {
            FirebaseApp.getInstance().options.gcmSenderId
        } catch (_: Throwable) {
            null
        }
        if (!fromFirebase.isNullOrEmpty()) {
            return fromFirebase
        }
        return readStringResource(context, "gcm_defaultSenderId").orEmpty()
    }

    fun getCachedToken(context: Context, senderId: String): String? {
        if (senderId.isEmpty()) return null
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val cachedSender = prefs.getString(KEY_CACHED_SENDER, null)
        val cachedToken = prefs.getString(KEY_CACHED_TOKEN, null)
        return if (cachedSender == senderId && !cachedToken.isNullOrEmpty()) {
            cachedToken
        } else {
            null
        }
    }

    fun fetchToken(
        context: Context,
        onResult: (token: String?, error: String?) -> Unit
    ) {
        val appContext = context.applicationContext
        val senderId = resolveSenderId(appContext)
        if (senderId.isEmpty()) {
            Log.e("$TAG Missing gcm_defaultSenderId, cannot request FCM token via GMS IPC")
            onResult(null, "Missing gcm_defaultSenderId")
            return
        }

        val gmpAppId = resolveGmpAppId(appContext)
        val firebaseAppName = resolveFirebaseAppName()
        requestTokenInternal(
            appContext = appContext,
            senderId = senderId,
            gmpAppId = gmpAppId,
            firebaseAppName = firebaseAppName,
            isRetry = false,
            onResult = onResult
        )
    }

    private fun requestTokenInternal(
        appContext: Context,
        senderId: String,
        gmpAppId: String,
        firebaseAppName: String,
        isRetry: Boolean,
        onResult: (token: String?, error: String?) -> Unit
    ) {
        val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val fid = getOrCreateFid(prefs)

        val appPkgInfo = getPackageInfo(appContext, appContext.packageName)
        val appVerCode = appPkgInfo?.let {
            PackageInfoCompat.getLongVersionCode(it).toInt().toString()
        } ?: "0"
        val appVerName = appPkgInfo?.versionName ?: "0"

        val gmsPkgInfo = getPackageInfo(appContext, GMS_PACKAGE)
        val gmsVerCode = gmsPkgInfo?.let {
            PackageInfoCompat.getLongVersionCode(it).toInt().toString()
        } ?: "0"

        val extras = Bundle().apply {
            putString(EXTRA_SCOPE, SCOPE_ALL)
            putString(EXTRA_SENDER, senderId)
            putString(EXTRA_SUBTYPE, senderId)
            if (gmpAppId.isNotEmpty()) {
                putString(PARAM_GMP_APP_ID, gmpAppId)
            }
            putString(PARAM_GMS_VER, gmsVerCode)
            putString(PARAM_OS_VER, Build.VERSION.SDK_INT.toString())
            putString(PARAM_APP_VER_CODE, appVerCode)
            putString(PARAM_APP_VER_NAME, appVerName)
            putString(PARAM_FIREBASE_APP_NAME_HASH, hashFirebaseAppName(firebaseAppName))
            putString(PARAM_INSTANCE_ID, fid)
            putString(PARAM_CLIENT_VER, CLIENT_VERSION)
        }

        Log.i(
            "$TAG Requesting FCM token via GMS IPC (sender=[$senderId], gmsv=[$gmsVerCode], appVer=[$appVerCode], retry=[$isRetry])"
        )

        try {
            Rpc(appContext).send(extras).addOnCompleteListener { task ->
                if (!task.isSuccessful) {
                    val msg = task.exception?.message ?: "GMS RPC failed"
                    Log.e("$TAG GMS IPC Rpc.send() failed: ${task.exception}")
                    onResult(null, msg)
                    return@addOnCompleteListener
                }

                val response = task.result
                val token = response?.getString(EXTRA_REGISTRATION_ID)
                if (!token.isNullOrEmpty()) {
                    prefs.edit()
                        .putString(KEY_CACHED_TOKEN, token)
                        .putString(KEY_CACHED_SENDER, senderId)
                        .putString(KEY_CACHED_APP_VER, appVerCode)
                        .apply()
                    Log.i(
                        "$TAG Obtained FCM token via GMS IPC (len=[${token.length}], prefix=[${token.take(12)}...])"
                    )
                    onResult(token, null)
                    return@addOnCompleteListener
                }

                val error = response?.getString(EXTRA_ERROR)
                if (error == CMD_RST && !isRetry) {
                    Log.w("$TAG GMS returned RST (INSTANCE_ID_RESET), regenerating local FID and retrying once")
                    prefs.edit().remove(KEY_FID).apply()
                    requestTokenInternal(
                        appContext = appContext,
                        senderId = senderId,
                        gmpAppId = gmpAppId,
                        firebaseAppName = firebaseAppName,
                        isRetry = true,
                        onResult = onResult
                    )
                    return@addOnCompleteListener
                }

                Log.e("$TAG GMS IPC returned no token, error=[$error], response=[$response]")
                onResult(null, error ?: "Empty GMS response")
            }
        } catch (t: Throwable) {
            Log.e("$TAG Exception invoking GMS Rpc.send(): $t")
            onResult(null, t.message ?: t.javaClass.simpleName)
        }
    }

    private fun resolveGmpAppId(context: Context): String {
        val fromFirebase = try {
            FirebaseApp.getInstance().options.applicationId
        } catch (_: Throwable) {
            null
        }
        if (!fromFirebase.isNullOrEmpty()) {
            return fromFirebase
        }
        return readStringResource(context, "google_app_id").orEmpty()
    }

    private fun resolveFirebaseAppName(): String {
        return try {
            FirebaseApp.getInstance().name
        } catch (_: Throwable) {
            DEFAULT_FIREBASE_APP_NAME
        }
    }

    private fun readStringResource(context: Context, name: String): String? {
        val resId = context.resources.getIdentifier(name, "string", context.packageName)
        return if (resId != 0) context.getString(resId) else null
    }

    @Suppress("DEPRECATION")
    private fun getPackageInfo(context: Context, packageName: String): PackageInfo? {
        return try {
            context.packageManager.getPackageInfo(packageName, 0)
        } catch (t: Throwable) {
            Log.w("$TAG Unable to get PackageInfo for [$packageName]: $t")
            null
        }
    }

    private fun getOrCreateFid(prefs: SharedPreferences): String {
        val existing = prefs.getString(KEY_FID, null)
        if (!existing.isNullOrEmpty() && existing.length == FID_LENGTH) {
            return existing
        }
        val created = createRandomFid()
        prefs.edit().putString(KEY_FID, created).apply()
        Log.i("$TAG Generated new local FID (len=[${created.length}])")
        return created
    }

    private fun createRandomFid(): String {
        val uuid = UUID.randomUUID()
        val bytes = ByteArray(17)
        val bb = ByteBuffer.wrap(bytes)
        bb.putLong(uuid.mostSignificantBits)
        bb.putLong(uuid.leastSignificantBits)
        bytes[16] = bytes[0]
        bytes[0] = ((bytes[0].toInt() and REMOVE_PREFIX_MASK) or FID_4BIT_PREFIX).toByte()
        return Base64.encodeToString(
            bytes,
            Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP
        ).substring(0, FID_LENGTH)
    }

    private fun hashFirebaseAppName(appName: String): String {
        return try {
            val digest = MessageDigest.getInstance("SHA-1").digest(appName.toByteArray())
            Base64.encodeToString(
                digest,
                Base64.NO_PADDING or Base64.NO_WRAP or Base64.URL_SAFE
            )
        } catch (_: Throwable) {
            "[HASH-ERROR]"
        }
    }
}
