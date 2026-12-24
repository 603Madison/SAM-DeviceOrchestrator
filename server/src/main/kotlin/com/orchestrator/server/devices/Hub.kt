package com.orchestrator.server.devices

import kotlinx.coroutines.channels.Channel
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The devices connected right now, and a way to nudge each. The hub carries no messages: a nudged
 * line reads what's waiting for its device from the database, in order, so nothing is lost, doubled
 * or overtaken however things race, and a slow device holds nothing in memory.
 */
class Hub {
    /** One open line. */
    class Connection(val userId: String, val deviceId: String) {
        /** Something to look at: messages, the list of devices, or whether it may still be here. */
        val nudges = Channel<Unit>(Channel.CONFLATED)
        val devicesChanged = AtomicBoolean(true)
    }

    private val connections = ConcurrentHashMap<String, Connection>()

    /** [deviceId] connected; an earlier line of the same device is closed (it reconnected). */
    fun connect(userId: String, deviceId: String): Connection {
        val connection = Connection(userId, deviceId)
        connections.put(deviceId, connection)?.nudges?.close()
        return connection
    }

    /** That line ended. False if the device has a newer one, so it's still here. */
    fun disconnect(connection: Connection): Boolean {
        connection.nudges.close()
        return connections.remove(connection.deviceId, connection)
    }

    fun online(deviceId: String): Boolean = connections.containsKey(deviceId)

    /** Something was stored for [deviceId]; whether it's connected to get it. */
    fun nudge(deviceId: String): Boolean = connections[deviceId]?.nudges?.trySend(Unit)?.isSuccess == true

    /** [userId]'s devices changed (one came, went, was renamed), or their sign-ins did. */
    fun nudgeAll(userId: String) {
        connections.values.forEach {
            if (it.userId == userId) {
                it.devicesChanged.set(true)
                it.nudges.trySend(Unit)
            }
        }
    }
}
