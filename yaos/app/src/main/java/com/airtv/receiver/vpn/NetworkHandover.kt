package com.airtv.receiver.vpn

/** Tracks the single best non-VPN network, including handovers with no intervening loss. */
internal class NetworkHandover {
    enum class Action { IGNORE, INITIAL, OFFLINE, REFRESH, RESET }

    private data class Link(val id: Long, val name: String, val index: Int, val addresses: Set<String>)
    private var current: Long? = null
    private var last: Link? = null
    private var offline = false
    private var validated = false
    private var pendingValidation = Action.IGNORE

    fun available(id: Long) {
        if (id == current) return
        current = id
        validated = false
        pendingValidation = Action.IGNORE
    }

    fun validation(id: Long, validated: Boolean): Action {
        if (current != id || this.validated == validated) return Action.IGNORE
        this.validated = validated
        if (!validated) {
            pendingValidation = Action.RESET
            return Action.IGNORE
        }
        val action = pendingValidation
        pendingValidation = Action.IGNORE
        return action
    }

    fun lost(id: Long): Action {
        if (id != current) return Action.IGNORE
        current = null
        offline = true
        return Action.OFFLINE
    }

    fun ready(id: Long, name: String, index: Int, addresses: Set<String>): Action {
        if (id != current || index <= 0 || name.isBlank() || addresses.isEmpty()) return Action.IGNORE
        val link = Link(id, name, index, addresses)
        val old = last
        val action = when {
            offline -> Action.REFRESH
            old == null -> Action.INITIAL
            old == link -> Action.IGNORE
            // libbox handles a new interface itself, but can miss a new network on the same one.
            old.name == name && old.index == index -> Action.RESET
            else -> Action.REFRESH
        }
        if (!validated && action != Action.IGNORE) pendingValidation = Action.REFRESH
        last = link
        offline = false
        return action
    }
}
