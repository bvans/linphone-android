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
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.Signature
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.X509EncodedKeySpec
import org.linphone.core.tools.Log

/**
 * Fetches an FCM registration token directly via Google Play Services local IPC
 * ([Rpc.send]) using the RSA-2048 Instance ID protocol (11-char appid + pub2 + sig,
 * cliv="1") without contacting firebaseinstallations.googleapis.com from the app's
 * own UID. This allows Linphone to obtain valid FCM tokens without routing Linphone
 * itself through a proxy, as long as GMS has connectivity.
 */
object GmsFcmTokenHelper {
    private const val TAG = "[GMS FCM Token]"

    private const val PREFS_NAME = "linphone_gms_fcm"
    private const val KEY_PUB = "iid_pub"
    private const val KEY_PRIV = "iid_priv"
    private const val KEY_CACHED_TOKEN = "cached_token"
    private const val KEY_CACHED_SENDER = "cached_sender"
    private const val KEY_CACHED_APP_VER = "cached_app_ver"

    private const val GMS_PACKAGE = "com.google.android.gms"
    private const val SCOPE_ALL = "*"
    private const val LEGACY_IID_CLIV = "1"
    private const val RSA_KEY_BITS = 2048
    private const val BASE64_FLAGS = Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP

    private const val EXTRA_SCOPE = "scope"
    private const val EXTRA_SENDER = "sender"
    private const val EXTRA_SUBSCRIPTION = "subscription"
    private const val EXTRA_SUBTYPE = "subtype"
    private const val EXTRA_X_SUBSCRIPTION = "X-subscription"
    private const val EXTRA_X_SUBTYPE = "X-subtype"
    private const val EXTRA_REGISTRATION_ID = "registration_id"
    private const val EXTRA_ERROR = "error"
    private const val CMD_RST = "RST"

    private const val PARAM_GMS_VER = "gmsv"
    private const val PARAM_OS_VER = "osv"
    private const val PARAM_APP_VER_CODE = "app_ver"
    private const val PARAM_APP_VER_NAME = "app_ver_name"
    private const val PARAM_INSTANCE_ID = "appid"
    private const val PARAM_PUBLIC_KEY = "pub2"
    private const val PARAM_SIGNATURE = "sig"
    private const val PARAM_CLIENT_VER = "cliv"

    private const val IID_4BIT_PREFIX = 0x70
    private const val REMOVE_PREFIX_MASK = 0x0F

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

        requestTokenInternal(
            appContext = appContext,
            senderId = senderId,
            isRetry = false,
            onResult = onResult
        )
    }

    private fun requestTokenInternal(
        appContext: Context,
        senderId: String,
        isRetry: Boolean,
        onResult: (token: String?, error: String?) -> Unit
    ) {
        val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val keyPair = try {
            getOrCreateKeyPair(prefs)
        } catch (t: Throwable) {
            Log.e("$TAG Failed to load/generate RSA keypair: $t")
            onResult(null, t.message ?: t.javaClass.simpleName)
            return
        }

        val pub2 = Base64.encodeToString(keyPair.public.encoded, BASE64_FLAGS)
        val appId = computeInstanceId(keyPair)
        val sig = signPayload(keyPair, appContext.packageName, pub2)
        if (appId.isNullOrEmpty() || sig.isNullOrEmpty()) {
            Log.e("$TAG Failed to derive IID appId or RSA signature")
            onResult(null, "Failed to derive IID credentials")
            return
        }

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
            putString(EXTRA_SUBSCRIPTION, senderId)
            putString(EXTRA_SUBTYPE, senderId)
            putString(EXTRA_X_SUBSCRIPTION, senderId)
            putString(EXTRA_X_SUBTYPE, senderId)
            putString(PARAM_GMS_VER, gmsVerCode)
            putString(PARAM_OS_VER, Build.VERSION.SDK_INT.toString())
            putString(PARAM_APP_VER_CODE, appVerCode)
            putString(PARAM_APP_VER_NAME, appVerName)
            putString(PARAM_CLIENT_VER, LEGACY_IID_CLIV)
            putString(PARAM_INSTANCE_ID, appId)
            putString(PARAM_PUBLIC_KEY, pub2)
            putString(PARAM_SIGNATURE, sig)
        }

        Log.i(
            "$TAG Requesting FCM token via GMS IPC RSA-IID (sender=[$senderId], appId=[$appId], gmsv=[$gmsVerCode], appVer=[$appVerCode], retry=[$isRetry])"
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
                        "$TAG Obtained FCM token via GMS IPC RSA-IID (len=[${token.length}], prefix=[${token.take(12)}...])"
                    )
                    onResult(token, null)
                    return@addOnCompleteListener
                }

                val error = response?.getString(EXTRA_ERROR)
                if (error == CMD_RST && !isRetry) {
                    Log.w("$TAG GMS returned RST (INSTANCE_ID_RESET), regenerating RSA keypair and retrying once")
                    prefs.edit().remove(KEY_PUB).remove(KEY_PRIV).apply()
                    requestTokenInternal(
                        appContext = appContext,
                        senderId = senderId,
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

    private fun getOrCreateKeyPair(prefs: SharedPreferences): KeyPair {
        val pubB64 = prefs.getString(KEY_PUB, null)
        val privB64 = prefs.getString(KEY_PRIV, null)
        if (!pubB64.isNullOrEmpty() && !privB64.isNullOrEmpty()) {
            try {
                val kf = KeyFactory.getInstance("RSA")
                val pubKey = kf.generatePublic(X509EncodedKeySpec(Base64.decode(pubB64, BASE64_FLAGS)))
                val privKey = kf.generatePrivate(PKCS8EncodedKeySpec(Base64.decode(privB64, BASE64_FLAGS)))
                return KeyPair(pubKey, privKey)
            } catch (t: Throwable) {
                Log.w("$TAG Stored RSA keypair invalid, regenerating: $t")
            }
        }

        val kpg = KeyPairGenerator.getInstance("RSA")
        kpg.initialize(RSA_KEY_BITS)
        val pair = kpg.generateKeyPair()
        prefs.edit()
            .putString(KEY_PUB, Base64.encodeToString(pair.public.encoded, BASE64_FLAGS))
            .putString(KEY_PRIV, Base64.encodeToString(pair.private.encoded, BASE64_FLAGS))
            .apply()
        Log.i("$TAG Generated new local RSA-2048 IID keypair")
        return pair
    }

    private fun computeInstanceId(keyPair: KeyPair): String? {
        return try {
            val digest = MessageDigest.getInstance("SHA-1").digest(keyPair.public.encoded)
            digest[0] = (((digest[0].toInt() and REMOVE_PREFIX_MASK) + IID_4BIT_PREFIX) and 0xFF).toByte()
            Base64.encodeToString(digest, 0, 8, BASE64_FLAGS)
        } catch (t: Throwable) {
            Log.e("$TAG Failed to compute IID from public key: $t")
            null
        }
    }

    private fun signPayload(keyPair: KeyPair, packageName: String, pub2: String): String? {
        return try {
            val payload = "$packageName\n$pub2".toByteArray(Charsets.UTF_8)
            val signature = Signature.getInstance("SHA256withRSA")
            signature.initSign(keyPair.private)
            signature.update(payload)
            Base64.encodeToString(signature.sign(), BASE64_FLAGS)
        } catch (t: Throwable) {
            Log.e("$TAG Failed to sign IID payload: $t")
            null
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
}
