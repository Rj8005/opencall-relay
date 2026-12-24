package com.opencall.relay.offline

/**
 * A28: when and what to notify for incoming mesh chat — pure, driven by [MeshChatRepository] state so the notification always matches
 * the stored unread messages (never a count kept in a UI).
 *
 * Rules: a message notifies unless the panel of ITS thread is open right now (a visible Activity on another tab/thread does not count);
 * every message of one thread updates the SAME notification (id per thread), so a burst of 8 is one notification with count 8;
 * all thread notifications share one group with a summary; reading a thread cancels its notification (and the summary when nothing
 * is left unread). The screen being off changes nothing.
 */
object ChatNotifyRules {
    const val GROUP_KEY = "mesh_chat_group"
    const val SUMMARY_ID = 2004
    private const val THREAD_ID_BASE = 3000

    data class Post(val id: Int, val thread: Long, val title: String, val count: Int, val lines: List<String>, val alert: Boolean)
    data class Plan(val post: Post? = null, val summaryCount: Int = 0, val cancelIds: List<Int> = emptyList(), val panelOpen: Boolean = false, val unread: Int = 0)

    fun notificationId(thread: Long): Int = THREAD_ID_BASE + (thread.hashCode() and 0x7FFF)

    fun shouldNotify(openThread: Long?, msgThread: Long): Boolean = openThread != msgThread

    /** [alertedThreads]: threads whose notification is already showing, so a burst alerts (sound/heads-up) only for its first message. */
    fun onIncoming(repo: MeshChatRepository, openThread: Long?, record: MeshChatRepository.Record, alertedThreads: Set<Long>): Plan {
        val unread = repo.unread(record.thread)
        if (!shouldNotify(openThread, record.thread)) return Plan(panelOpen = true, unread = unread)
        val msgs = repo.messages(record.thread).filter { !it.outgoing && !it.read }
        val title = if (record.thread == MeshFrame.BROADCAST_ID) "Group chat" else record.fromName
        return Plan(
            post = Post(notificationId(record.thread), record.thread, title, msgs.size, msgs.takeLast(5).map { if (record.thread == MeshFrame.BROADCAST_ID) "${it.fromName}: ${it.text}" else it.text }, alert = record.thread !in alertedThreads),
            summaryCount = repo.unreadTotal(), panelOpen = false, unread = unread
        )
    }

    fun onThreadRead(repo: MeshChatRepository, thread: Long): Plan {
        val cancel = ArrayList<Int>().apply { add(notificationId(thread)); if (repo.unreadTotal() == 0) add(SUMMARY_ID) }
        return Plan(cancelIds = cancel, summaryCount = repo.unreadTotal())
    }
}
