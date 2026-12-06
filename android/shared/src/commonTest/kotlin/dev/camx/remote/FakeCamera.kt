package dev.camx.remote

import dev.camx.remote.client.CamxTransport
import dev.camx.remote.client.Reply
import dev.camx.remote.protocol.Axis
import dev.camx.remote.protocol.DeviceState
import kotlinx.coroutines.delay
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.double
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long

/** Minimal in-memory camera that applies the firmware's epoch/seq and arm rules. */
class FakeCamera(
    var epoch: Long = 1000,
    var seq: Long = 0,
    var armed: Boolean = false,
    var referenced: Boolean = true,
    var stopped: Boolean = false,
    var moving: Boolean = false,
) : CamxTransport {
    /** "GET" for state reads, the raw JSON body for commands. */
    val log = mutableListOf<String>()
    /** Replies to hand out instead of simulating, one per command. */
    val scripted = ArrayDeque<Reply>()
    var latencyMs = 0L
    private var jog = 0.0 to 0.0

    val ops: List<String> get() = log.map { if (it == "GET") "GET" else body(it)["op"]!!.jsonPrimitive.content }
    fun commands(op: String? = null): List<JsonObject> = log.filter { it != "GET" }.map(::body).filter {
        op == null || it["op"]!!.jsonPrimitive.content == op
    }

    override suspend fun readState(): Reply {
        log += "GET"
        delay(latencyMs)
        return reply(200, "ok")
    }

    override suspend fun command(body: String): Reply {
        log += body
        delay(latencyMs)
        scripted.removeFirstOrNull()?.let { return it }
        val json = body(body)
        val op = json["op"]!!.jsonPrimitive.content
        if (op == "stop") {
            stopped = true
            rotate()
            return reply(200, "ok")
        }
        val e = json["epoch"]!!.jsonPrimitive.long
        val s = json["seq"]!!.jsonPrimitive.long
        if (e != epoch || s <= seq) return reply(409, "stale")
        seq = s
        return when (op) {
            "arm" -> if (!referenced || stopped) reply(409, "not_referenced") else ok { armed = true }
            "disarm" -> ok { armed = false; referenced = false; rotate() }
            "heartbeat" -> ok {}
            "jog" -> if (!armed) reply(409, "not_armed") else ok {
                jog = json["pan"]!!.jsonPrimitive.double to json["tilt"]!!.jsonPrimitive.double
            }
            else -> ok {}
        }
    }

    /** The 500 ms jog lease ran out: the camera brakes and forgets the jog vector. */
    fun expireJogLease() {
        jog = 0.0 to 0.0
        moving = true
    }

    private fun rotate() {
        epoch++
        seq = 0
    }

    private inline fun ok(change: () -> Unit): Reply {
        change()
        return reply(200, "ok")
    }

    fun state(result: String = "ok") = DeviceState(
        result = result, epoch = epoch, seq = seq, armed = armed, referenced = referenced,
        stopped = stopped, moving = moving, jogging = jog != (0.0 to 0.0),
        axes = listOf(Axis(0.0, minimum = -170.0, maximum = 170.0), Axis(0.0, minimum = -30.0, maximum = 50.0)),
    )

    private fun reply(status: Int, result: String) = Reply.State(status, state(result))

    private fun body(text: String) = Json.parseToJsonElement(text).jsonObject
}
