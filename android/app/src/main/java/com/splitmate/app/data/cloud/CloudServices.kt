package com.splitmate.app.data.cloud

import android.content.Context

/**
 * Step 5: one Firebase sign-in gateway and one Firestore gateway for the whole app process, so the
 * screen and the background check share the same connection instead of each opening their own.
 */
object CloudServices {
    @Volatile
    private var authGateway: AuthGateway? = null

    @Volatile
    private var ledgerGateway: CloudLedgerGateway? = null

    fun auth(context: Context): AuthGateway =
        authGateway ?: synchronized(this) {
            authGateway ?: FirebaseAuthGateway(context.applicationContext).also { authGateway = it }
        }

    /** The Firestore gateway if the app has already created it; never creates one. */
    fun ledgerIfCreated(): CloudLedgerGateway? = ledgerGateway

    fun ledger(context: Context): CloudLedgerGateway =
        ledgerGateway ?: synchronized(this) {
            ledgerGateway ?: FirestoreLedgerGateway(context.applicationContext).also { ledgerGateway = it }
        }
}
