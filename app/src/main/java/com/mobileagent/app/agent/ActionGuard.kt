package com.mobileagent.app.agent

/**
 * Decides whether a tap or a keyboard submit inside another app looks like a commit action
 * (send, pay, delete...), which needs the user's approval in "Ask for risky actions" mode.
 */
object ActionGuard {

    private val commitWords = listOf(
        "send", "post", "publish", "share", "reply", "tweet", "retweet", "repost", "comment",
        "pay", "buy", "purchase", "order", "checkout", "check out", "place order", "add to cart", "donate", "tip",
        "subscribe", "unsubscribe", "upgrade", "book", "reserve", "rent",
        "transfer", "withdraw", "deposit", "top up", "send money", "request money",
        "confirm", "submit", "accept", "agree", "allow", "approve", "sign", "authorize", "authorise",
        "delete", "remove", "erase", "clear all", "empty trash", "reset", "wipe", "uninstall", "install",
        "block", "report", "unfollow", "leave", "end call", "call", "dial",
        "log out", "logout", "sign out", "deactivate", "cancel subscription", "cancel order",
    )

    private val patterns: List<Regex> = commitWords.map { w ->
        Regex("(^|[^\\p{L}])" + Regex.escape(w).replace(" ", "\\s+") + "($|[^\\p{L}])", RegexOption.IGNORE_CASE)
    }

    /** True when the element's label contains a commit word ("Send", "Pay now", "Delete chat"...). */
    fun isCommit(label: String?): Boolean {
        val l = label?.trim().orEmpty()
        if (l.isEmpty()) return false
        return patterns.any { it.containsMatchIn(l) }
    }

    /** Search boxes submit harmlessly; other fields (chat inputs, comment boxes, forms) may send. */
    fun isSearchField(label: String?): Boolean {
        val l = label?.lowercase().orEmpty()
        return l.contains("search") || l.contains("find") || l.contains("url") || l.contains("address bar")
    }
}
