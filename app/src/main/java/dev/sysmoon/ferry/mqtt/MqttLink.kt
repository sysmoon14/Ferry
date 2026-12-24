package dev.sysmoon.ferry.mqtt

import com.hivemq.client.mqtt.MqttClient
import com.hivemq.client.mqtt.datatypes.MqttQos
import com.hivemq.client.mqtt.mqtt3.Mqtt3AsyncClient
import com.hivemq.client.mqtt.mqtt3.exceptions.Mqtt3ConnAckException
import com.hivemq.client.mqtt.mqtt3.message.connect.connack.Mqtt3ConnAckReturnCode
import dev.sysmoon.ferry.data.MqttConfig
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.future.await
import kotlinx.coroutines.withTimeout
import java.util.concurrent.TimeUnit

/**
 * One connection to the broker. Give every connection from the same box the same [clientId]: the
 * broker then closes the old one (and says its "offline") before it lets the new one in. With a new
 * id each time, that "offline" came up to 45 seconds later, over the top of the new "online".
 */
internal class MqttLink(private val cfg: MqttConfig, clientId: String) {
    /** Completes the moment the connection is gone, with the reason. */
    val lost = CompletableDeferred<Throwable>()
    @Volatile private var done = false

    private val client: Mqtt3AsyncClient = MqttClient.builder()
        .useMqttVersion3()
        .identifier(clientId)
        .transportConfig()
        .serverHost(cfg.host)
        .serverPort(cfg.port)
        .let { if (cfg.tls) it.sslWithDefaultConfig() else it }
        // The client gives up by itself, so a slow answer can't turn up later as a second connection.
        .socketConnectTimeout(CONNECT_TIMEOUT_S, TimeUnit.SECONDS)
        .mqttConnectTimeout(CONNECT_TIMEOUT_S, TimeUnit.SECONDS)
        .applyTransportConfig()
        .addDisconnectedListener { lost.complete(it.cause) }
        // Given up on (the settings changed) while it was still connecting.
        .addConnectedListener { if (done) hangUp() }
        .buildAsync()

    private fun hangUp() { client.disconnect() }

    /** Connects. If this box vanishes, the broker says "offline" on [availabilityTopic] for it. */
    suspend fun connect(availabilityTopic: String?) {
        val builder = client.connectWith().cleanSession(true).keepAlive(KEEP_ALIVE_S)
        if (cfg.username.isNotBlank()) {
            builder.simpleAuth().username(cfg.username).password(cfg.password.toByteArray()).applySimpleAuth()
        }
        if (availabilityTopic != null) {
            builder.willPublish().topic(availabilityTopic).payload("offline".toByteArray())
                .qos(MqttQos.AT_LEAST_ONCE).retain(true).applyWillPublish()
        }
        withTimeout(2 * CONNECT_TIMEOUT_S * 1_000 + 1_000) { builder.send().await() }
    }

    suspend fun publish(topic: String, payload: String, retain: Boolean = true) {
        client.publishWith().topic(topic).payload(payload.toByteArray()).qos(MqttQos.AT_LEAST_ONCE).retain(retain)
            .send().await()
    }

    /** [onMessage] gets the topic and the text of each message, on the client's own thread. */
    suspend fun subscribe(filter: String, onMessage: (String, String) -> Unit) {
        client.subscribeWith().topicFilter(filter).qos(MqttQos.AT_LEAST_ONCE)
            .callback { msg -> onMessage(msg.topic.toString(), String(msg.payloadAsBytes).trim()) }
            .send().await()
    }

    /** Ends the connection, saying [goodbye] on [topic] first if it is still up. */
    suspend fun close(topic: String? = null, goodbye: String = "offline") {
        done = true
        if (!client.state.isConnected) return
        // Given up on for not answering: it won't take a goodbye either.
        if (topic != null && !lost.isCompleted) runCatching { withTimeout(3_000) { publish(topic, goodbye) } }
        runCatching { withTimeout(3_000) { client.disconnect().await() } }
    }

    companion object {
        private const val CONNECT_TIMEOUT_S = 10L
        private const val KEEP_ALIVE_S = 30

        /** Why the broker at [cfg] couldn't be reached or let go, in plain words. */
        fun reason(e: Throwable, cfg: MqttConfig): String {
            val causes = generateSequence(e) { it.cause.takeIf { c -> c !== it } }.take(8).toList()
            causes.filterIsInstance<Mqtt3ConnAckException>().firstOrNull()?.let { return refused(it.mqttMessage.returnCode) }
            val at = "${cfg.host}:${cfg.port}"
            return when {
                causes.any { it is java.net.UnknownHostException } -> "Can't find ${cfg.host} on the network"
                causes.any { it is javax.net.ssl.SSLException } -> "The secure connection to $at failed. Check Use TLS and the broker's certificate"
                causes.any { it is java.net.ConnectException || it is java.net.NoRouteToHostException } -> "Nothing answered at $at"
                causes.any { it is TimeoutCancellationException || it is java.net.SocketTimeoutException || it.message.orEmpty().contains("timeout", ignoreCase = true) } ->
                    "$at took too long to answer"
                else -> causes.firstNotNullOfOrNull { it.message?.takeIf(String::isNotBlank) } ?: e.javaClass.simpleName
            }
        }

        private fun refused(code: Mqtt3ConnAckReturnCode): String = when (code) {
            Mqtt3ConnAckReturnCode.BAD_USER_NAME_OR_PASSWORD, Mqtt3ConnAckReturnCode.NOT_AUTHORIZED -> "The broker didn't accept the username or password"
            Mqtt3ConnAckReturnCode.SERVER_UNAVAILABLE -> "The broker is starting up or too busy"
            else -> "The broker turned Ferry away ($code)"
        }
    }
}

/** How long to wait before trying the broker again: soon after a connection that had held, longer each time it doesn't. */
internal class Retry(private val now: () -> Long = System::currentTimeMillis) {
    private var tries = 0
    private var connectedAt = 0L

    fun connected() { connectedAt = now() }

    fun nextDelay(): Long {
        // One that lets go again within a minute counts as not having worked.
        if (connectedAt > 0 && now() - connectedAt >= STEADY_MS) tries = 0
        connectedAt = 0
        return STEPS[tries.coerceAtMost(STEPS.lastIndex)].also { tries++ }
    }

    companion object {
        val STEPS = listOf(1_000L, 2_000L, 5_000L, 15_000L)
        const val STEADY_MS = 60_000L
    }
}
