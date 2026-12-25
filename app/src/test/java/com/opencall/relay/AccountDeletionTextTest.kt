package com.opencall.relay

import com.opencall.relay.account.AccountDeletionText
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AccountDeletionTextTest {
    @Test fun noServerAccountMeansNoCall() {
        assertFalse(AccountDeletionText.needsServerCall(false))
        val text = AccountDeletionText.confirmMessage(false, null)
        assertTrue(text.contains("Nothing is sent to a server"))
        listOf("chats", "attachments", "location history", "incident log", "group key", "online account").forEach {
            assertTrue(it, text.contains(it))
        }
    }

    @Test fun serverAccountIsNamed() {
        assertTrue(AccountDeletionText.needsServerCall(true))
        assertTrue(AccountDeletionText.confirmMessage(true, "asha").contains("(@asha)"))
    }
}
