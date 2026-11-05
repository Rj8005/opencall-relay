package com.opencall.relay.ble

import android.content.Context
import com.opencall.relay.link.SecureLinkIdentity
import com.opencall.relay.offline.OfflineIdentity
import java.nio.ByteBuffer

/**
 * Bridges the app's existing mesh identity (OfflineIdentity: Ed25519 key wrapped by the AndroidKeyStore) to
 * [SecureLinkIdentity]. Private-key handling stays inside OfflineIdentity; this only forwards its three
 * public calls (nodeId, publicKeyBytes, sign).
 */
class OfflineSecureLinkIdentity(context: Context) : SecureLinkIdentity {
    private val appContext = context.applicationContext

    override val nodeId: Long
        get() = ByteBuffer.wrap(OfflineIdentity.nodeId(appContext)).long

    override val edPub: ByteArray
        get() = OfflineIdentity.publicKeyBytes(appContext)

    override fun sign(bytes: ByteArray): ByteArray = OfflineIdentity.sign(appContext, bytes)
}
