package dev.horizonvoice.app

import android.app.Activity
import android.content.Context
import androidx.credentials.ClearCredentialStateRequest
import androidx.credentials.CredentialManager
import androidx.credentials.CustomCredential
import androidx.credentials.GetCredentialRequest
import com.google.android.gms.tasks.Tasks
import com.google.android.libraries.identity.googleid.GetSignInWithGoogleOption
import com.google.android.libraries.identity.googleid.GoogleIdTokenCredential
import com.google.firebase.FirebaseApp
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.auth.GoogleAuthProvider
import kotlinx.coroutines.tasks.await
import java.util.concurrent.TimeUnit

/**
 * "Continue with Google" through Firebase Authentication. Only the sign-in lives here:
 * the voice code never touches it. The server checks the token the phone sends at login.
 */
object GoogleAccount {
    /** True when this build was made with the Firebase config file; otherwise the Google button is hidden. */
    fun available(ctx: Context): Boolean = try {
        FirebaseApp.getApps(ctx).isNotEmpty()
    } catch (_: Throwable) {
        false
    }

    /** The signed-in Google account's email (or name), or null. */
    fun current(ctx: Context): String? = try {
        if (!available(ctx)) null else FirebaseAuth.getInstance().currentUser?.let { it.email ?: it.displayName ?: it.uid }
    } catch (_: Throwable) {
        null
    }

    /** Opens Google's account chooser. Returns null on success, or a short reason on failure. */
    suspend fun signIn(activity: Activity): String? {
        return try {
            val id = activity.resources.getIdentifier("default_web_client_id", "string", activity.packageName)
            if (id == 0) return "not_configured"
            val option = GetSignInWithGoogleOption.Builder(activity.getString(id)).build()
            val request = GetCredentialRequest.Builder().addCredentialOption(option).build()
            val result = CredentialManager.create(activity).getCredential(activity, request)
            val cred = result.credential
            if (cred is CustomCredential && cred.type == GoogleIdTokenCredential.TYPE_GOOGLE_ID_TOKEN_CREDENTIAL) {
                val google = GoogleIdTokenCredential.createFrom(cred.data)
                FirebaseAuth.getInstance().signInWithCredential(GoogleAuthProvider.getCredential(google.idToken, null)).await()
                null
            } else {
                "unexpected"
            }
        } catch (e: androidx.credentials.exceptions.GetCredentialCancellationException) {
            "cancelled"
        } catch (e: Throwable) {
            "failed"
        }
    }

    suspend fun signOut(ctx: Context) {
        try {
            FirebaseAuth.getInstance().signOut()
            CredentialManager.create(ctx).clearCredentialState(ClearCredentialStateRequest())
        } catch (_: Throwable) {
        }
    }

    /** A fresh ID token for the login (they last an hour), or null when not signed in. Blocks; call off the main thread. */
    fun freshToken(ctx: Context): String? = try {
        if (!available(ctx)) {
            null
        } else {
            val user = FirebaseAuth.getInstance().currentUser
            if (user == null) null else Tasks.await(user.getIdToken(true), 10, TimeUnit.SECONDS).token
        }
    } catch (_: Throwable) {
        null
    }
}
