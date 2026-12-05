package com.splitmate.app.data.cloud

import android.content.Context
import androidx.credentials.ClearCredentialStateRequest
import androidx.credentials.CredentialManager
import androidx.credentials.CustomCredential
import androidx.credentials.GetCredentialRequest
import androidx.credentials.exceptions.GetCredentialCancellationException
import androidx.credentials.exceptions.NoCredentialException
import com.google.android.gms.tasks.Task
import com.google.android.libraries.identity.googleid.GetGoogleIdOption
import com.google.android.libraries.identity.googleid.GoogleIdTokenCredential
import com.google.firebase.FirebaseApp
import com.google.firebase.FirebaseNetworkException
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.auth.FirebaseUser
import com.google.firebase.auth.GoogleAuthProvider
import com.splitmate.app.R
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import java.io.IOException
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Firebase + Android Credential Manager implementation of [AuthGateway].
 * This is the only file that imports Firebase Auth or Credential Manager classes.
 */
class FirebaseAuthGateway(
    private val appContext: Context
) : AuthGateway {

    private val auth: FirebaseAuth by lazy {
        if (FirebaseApp.getApps(appContext).isEmpty()) {
            FirebaseApp.initializeApp(appContext)
        }
        FirebaseAuth.getInstance()
    }

    private val _session = MutableStateFlow<AccountSession?>(null)
    override val session: StateFlow<AccountSession?> = _session.asStateFlow()

    init {
        _session.value = auth.currentUser?.toAccountSession()
        auth.addAuthStateListener { firebaseAuth ->
            _session.value = firebaseAuth.currentUser?.toAccountSession()
        }
    }

    override suspend fun signInWithGoogle(activityContext: Context): SignInResult {
        return try {
            val googleIdOption = GetGoogleIdOption.Builder()
                .setServerClientId(appContext.getString(R.string.default_web_client_id))
                .setFilterByAuthorizedAccounts(false)
                .setAutoSelectEnabled(false)
                .build()
            val request = GetCredentialRequest.Builder()
                .addCredentialOption(googleIdOption)
                .build()
            val response = CredentialManager.create(activityContext).getCredential(
                context = activityContext,
                request = request
            )
            val credential = response.credential
            if (credential !is CustomCredential ||
                credential.type != GoogleIdTokenCredential.TYPE_GOOGLE_ID_TOKEN_CREDENTIAL
            ) {
                return SignInResult.Failed("UnexpectedCredentialType")
            }
            val googleToken = GoogleIdTokenCredential.createFrom(credential.data)
            val firebaseCredential = GoogleAuthProvider.getCredential(googleToken.idToken, null)
            val authResult = auth.signInWithCredential(firebaseCredential).awaitResult()
            val user = authResult.user ?: auth.currentUser
                ?: return SignInResult.Failed("MissingFirebaseUser")
            val accountSession = user.toAccountSession()
            _session.value = accountSession
            SignInResult.Success(accountSession)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (t: Throwable) {
            mapSignInFailure(t)
        }
    }

    override suspend fun signOut() {
        auth.signOut()
        _session.value = null
        runCatching {
            CredentialManager.create(appContext).clearCredentialState(ClearCredentialStateRequest())
        }
    }
}

private fun FirebaseUser.toAccountSession(): AccountSession = AccountSession(
    uid = uid,
    displayName = displayName.orEmpty(),
    email = email.orEmpty()
)

private suspend fun <T> Task<T>.awaitResult(): T = suspendCancellableCoroutine { cont ->
    addOnSuccessListener { result ->
        if (cont.isActive) cont.resume(result)
    }
    addOnFailureListener { error ->
        if (cont.isActive) cont.resumeWithException(error)
    }
    addOnCanceledListener {
        cont.cancel()
    }
}

private fun hasIoCause(t: Throwable): Boolean {
    var current: Throwable? = t
    var depth = 0
    while (current != null && depth < 8) {
        if (current is IOException) return true
        current = current.cause
        depth++
    }
    return false
}

fun mapSignInFailure(t: Throwable): SignInResult = when {
    t is GetCredentialCancellationException -> SignInResult.Cancelled
    t is NoCredentialException -> SignInResult.NoGoogleAccount
    t is FirebaseNetworkException || hasIoCause(t) -> SignInResult.Network
    else -> SignInResult.Failed(t.javaClass.simpleName)
}
