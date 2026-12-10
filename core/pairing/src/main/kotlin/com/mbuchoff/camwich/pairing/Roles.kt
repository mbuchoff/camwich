package com.mbuchoff.camwich.pairing

data class Roles(val role: Role, val swaps: Long)

fun resolveRole(local: Role, swaps: Long, host: Boolean, peerRole: Role, peerSwaps: Long): Roles {
    require(swaps >= 0 && peerSwaps >= 0)
    val role = if (peerRole == local && (peerSwaps > swaps || peerSwaps == swaps && !host)) local.other() else local
    return Roles(role, maxOf(swaps, peerSwaps))
}
