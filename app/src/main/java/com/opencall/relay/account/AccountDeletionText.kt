package com.opencall.relay.account

/** What account deletion does and says. Pure; unit-tested. */
object AccountDeletionText {
    /** A server account exists only if this phone holds an online account file; without one nothing is sent. */
    fun needsServerCall(hasOnlineAccountFile: Boolean): Boolean = hasOnlineAccountFile

    fun confirmMessage(hasOnlineAccount: Boolean, username: String?): String {
        val local = "This erases everything OpenCall has stored on this phone: your device identity, chats, attachments, " +
            "location history, incident log, messages waiting to be carried, group key, online account file and settings. " +
            "OpenCall then closes. Your phone's own contacts and call log are not touched."
        val server = if (!needsServerCall(hasOnlineAccount)) "\n\nNothing is sent to a server."
        else "\n\nIt also asks OpenCall's server to delete your online account" + (username?.let { " (@$it)" } ?: "") + "."
        return "$local$server\n\nThis cannot be undone."
    }
}
