package com.newendian.retichat.service

/**
 * A request unanswered on home's rfed.link links home again, once (James,
 * 2026-11-30: "Yes, fix them"). That day the home node stopped answering
 * requests on the links devices already held, while a link opened afresh was
 * answered at once, and a device that kept its link went unanswered until it
 * was restarted.
 *
 * So when a request on the link held to home, while home is the node in use
 * (RfedBackup.nodeInUse), gets no answer within its own timeout (a fast
 * route's 5 s, ConnectionStateManager.appLinkRequest; DESIGN_PRINCIPLES §1),
 * that link is closed and home is linked again, once, on that event, with no
 * timer of its own. The request is not sent again: its caller has its failure
 * as before, and the next event or the user's next action uses the new link,
 * which says its hello as every new link does. The link opened so is marked:
 * a request unanswered on it is handled as before this rule, with no second
 * relink, until a request on it other than its hello is answered.
 *
 * Not the backup's link while the backup serves, nor home's then, nor a
 * channel's node's. Not while a hello said at home (RfedHello.say) waits for
 * its answer: closing the link under it would end that hello unanswered,
 * which RfedBackup takes for home down (RFed.md §7.3); its own answer, or its
 * link's own end, decides as before. Not over a slow route: no deadline of
 * ours there, so no request is unanswered, and a request's own failure
 * already tears its link down (ConnectionStateManager.slowRouteSend). The web
 * client has the same (app.js `_homeRequestUnanswered`).
 *
 * A link is named by its generation: how many times the node's link had
 * ended, down or closed, when a request went on it
 * (ConnectionStateManager.appLinkEndCount). A link ends before the next one
 * opens, so a request whose generation is no longer the node's went on a link
 * that is gone. The decision alone, with no Android in it: RfedLink acts on it.
 */
internal class HomeRelink {

    /** What a request unanswered on a node's link comes to ([unanswered]). */
    enum class Decision {
        /** Home's link: closed, and home linked again, once. */
        RELINK,

        /** Another node's link (a channel's node, the backup's): handled as before. */
        NOT_HOME,

        /** Home's link while the backup serves: handled as before. */
        BACKUP_SERVES,

        /** Another request unanswered on the same link closed it already: once is enough. */
        RELINKING,

        /** The link it went on has ended since, or is not up: nothing to close. */
        GONE,

        /** The link a relink opened, nothing answered on it yet: handled as before, no second relink. */
        MARKED,

        /** A hello said at home waits for its answer: that answer decides (§7.3), and the link is not closed under it. */
        HELLO_WAITS,
    }

    /** A node's link of one generation. */
    private data class Link(val node: String, val generation: Long)

    /** The link the last relink closed. */
    private var closed: Link? = null

    /** The link the last relink opened, until a request on it is answered. */
    private var marked: Link? = null

    /**
     * A request on [node]'s link of generation [sentOn] got no answer within
     * its own timeout. [home]: the home node; [homeInUse]: home is the node in
     * use; [current]: the node's link generation now; [up]: that link is up
     * (ACTIVE); [helloWaits]: a hello said at the node waits for its answer.
     * [Decision.RELINK] is given once per link: the caller closes the link and
     * tells [relinked].
     */
    @Synchronized
    fun unanswered(
        node: String,
        home: String,
        homeInUse: Boolean,
        sentOn: Long,
        current: Long,
        up: Boolean,
        helloWaits: Boolean,
    ): Decision {
        val link = Link(node, sentOn)
        return when {
            node != home -> Decision.NOT_HOME
            !homeInUse -> Decision.BACKUP_SERVES
            link == closed -> Decision.RELINKING
            sentOn != current || !up -> Decision.GONE
            link == marked -> Decision.MARKED
            helloWaits -> Decision.HELLO_WAITS
            else -> {
                closed = link
                Decision.RELINK
            }
        }
    }

    /** The relink closed [node]'s link; [generation]: the node's link generation now, that of the link it opens, which is marked. */
    @Synchronized
    fun relinked(node: String, generation: Long) {
        marked = Link(node, generation)
    }

    /**
     * A request other than the hello was answered on [node]'s link of
     * [generation]. True when that ends the mark a relink gave the link: a
     * request unanswered there links home again.
     */
    @Synchronized
    fun answered(node: String, generation: Long): Boolean {
        if (marked != Link(node, generation)) return false
        marked = null
        return true
    }

    /** The stack stopped: the next one's links start unmarked (their generations may repeat this one's). */
    @Synchronized
    fun reset() {
        closed = null
        marked = null
    }
}
