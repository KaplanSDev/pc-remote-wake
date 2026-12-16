package com.pckumanda.app

import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

class MqttTlsClient(
    private val host: String,
    private val port: Int,
    private val clientId: String,
    private val username: String = "",
    private val password: String = "",
    private val keepAliveSec: Int = 40,
    private val onConnected: () -> Unit,
    private val onDisconnected: (String) -> Unit,
    private val onMessage: (topic: String, payload: String) -> Unit
) {
    private val running = AtomicBoolean(false)
    private val writeLock = Any()
    @Volatile private var socket: SSLSocket? = null
    @Volatile private var out: OutputStream? = null
    private var packetId = 1
    private val subscriptions = mutableListOf<String>()

    fun start(topics: List<String>) {
        if (running.getAndSet(true)) return
        synchronized(subscriptions) {
            subscriptions.clear()
            subscriptions.addAll(topics)
        }
        Thread({ loop() }, "mqtt-tls-loop").start()
    }

    fun stop() {
        running.set(false)
        closeSocket()
    }

    fun isConnected(): Boolean = socket?.isConnected == true && socket?.isClosed == false

    private fun closeSocket() {
        try { socket?.close() } catch (_: Exception) {}
        socket = null
        out = null
    }

    private fun loop() {
        while (running.get()) {
            try {
                val factory = SSLSocketFactory.getDefault() as SSLSocketFactory
                val sslSock = factory.createSocket() as SSLSocket
                sslSock.connect(InetSocketAddress(host, port), 10_000)
                sslSock.soTimeout = 15_000
                sslSock.startHandshake()

                socket = sslSock
                val input = DataInputStream(sslSock.inputStream)
                val output = sslSock.outputStream
                out = output

                sendConnect(output)
                val hdr = input.readUnsignedByte()
                val rem = readRemainingLength(input)
                val connack = ByteArray(rem)
                input.readFully(connack)
                if (hdr != 0x20 || rem < 2 || connack[1].toInt() != 0) {
                    throw RuntimeException("MQTT CONNACK hatası: ${connack.getOrNull(1)}")
                }

                val subsCopy = synchronized(subscriptions) { subscriptions.toList() }
                for (t in subsCopy) {
                    sendSubscribe(t)
                }

                onConnected()

                // Keepalive thread
                val kaRunning = AtomicBoolean(true)
                val kaThread = Thread({
                    while (running.get() && kaRunning.get()) {
                        try {
                            Thread.sleep((keepAliveSec * 1000L) / 2L)
                            if (running.get() && kaRunning.get()) {
                                sendPing()
                            }
                        } catch (_: Exception) {
                            break
                        }
                    }
                }, "mqtt-ka")
                kaThread.start()

                sslSock.soTimeout = 0 // Blocking read while connected
                try {
                    while (running.get()) {
                        val firstByte = input.readUnsignedByte()
                        val remLen = readRemainingLength(input)
                        val body = ByteArray(remLen)
                        if (remLen > 0) input.readFully(body)

                        val type = firstByte and 0xF0
                        if (type == 0x30) { // PUBLISH
                            val topicLen = ((body[0].toInt() and 0xFF) shl 8) or (body[1].toInt() and 0xFF)
                            val topic = String(body, 2, topicLen, Charsets.UTF_8)
                            var pos = 2 + topicLen
                            val qos = (firstByte shr 1) and 0x03
                            if (qos > 0) pos += 2
                            val payload = String(body, pos, body.size - pos, Charsets.UTF_8)
                            onMessage(topic, payload)
                        }
                    }
                } finally {
                    kaRunning.set(false)
                    kaThread.interrupt()
                }
            } catch (e: Exception) {
                closeSocket()
                if (running.get()) {
                    onDisconnected(e.message ?: "Bağlantı koptu")
                    try { Thread.sleep(3500) } catch (_: InterruptedException) {}
                }
            }
        }
    }

    private fun encodeLength(out: ByteArrayOutputStream, lenInput: Int) {
        var len = lenInput
        do {
            var digit = len % 128
            len /= 128
            if (len > 0) digit = digit or 0x80
            out.write(digit)
        } while (len > 0)
    }

    private fun encodeString(out: ByteArrayOutputStream, str: String) {
        val b = str.toByteArray(Charsets.UTF_8)
        out.write((b.size shr 8) and 0xFF)
        out.write(b.size and 0xFF)
        out.write(b)
    }

    private fun readRemainingLength(input: DataInputStream): Int {
        var mult = 1
        var value = 0
        while (true) {
            val digit = input.readUnsignedByte()
            value += (digit and 0x7F) * mult
            if ((digit and 0x80) == 0) return value
            mult *= 128
        }
    }

    private fun sendConnect(output: OutputStream) {
        val varAndPayload = ByteArrayOutputStream()
        encodeString(varAndPayload, "MQTT")
        varAndPayload.write(0x04) // MQTT 3.1.1
        var flags = 0x02 // Clean session
        if (username.isNotEmpty()) flags = flags or 0x80
        if (password.isNotEmpty()) flags = flags or 0x40
        varAndPayload.write(flags)
        varAndPayload.write((keepAliveSec shr 8) and 0xFF)
        varAndPayload.write(keepAliveSec and 0xFF)

        encodeString(varAndPayload, clientId)
        if (username.isNotEmpty()) encodeString(varAndPayload, username)
        if (password.isNotEmpty()) encodeString(varAndPayload, password)

        val body = varAndPayload.toByteArray()
        val pkt = ByteArrayOutputStream()
        pkt.write(0x10)
        encodeLength(pkt, body.size)
        pkt.write(body)

        synchronized(writeLock) {
            output.write(pkt.toByteArray())
            output.flush()
        }
    }

    private fun sendSubscribe(topic: String) {
        val output = out ?: return
        val body = ByteArrayOutputStream()
        val pid = packetId++
        body.write((pid shr 8) and 0xFF)
        body.write(pid and 0xFF)
        encodeString(body, topic)
        body.write(0x00)

        val b = body.toByteArray()
        val pkt = ByteArrayOutputStream()
        pkt.write(0x82)
        encodeLength(pkt, b.size)
        pkt.write(b)

        synchronized(writeLock) {
            output.write(pkt.toByteArray())
            output.flush()
        }
    }

    fun publish(topic: String, payload: String, retain: Boolean = false): Boolean {
        val output = out ?: return false
        return try {
            val body = ByteArrayOutputStream()
            encodeString(body, topic)
            body.write(payload.toByteArray(Charsets.UTF_8))

            val b = body.toByteArray()
            val pkt = ByteArrayOutputStream()
            pkt.write(if (retain) 0x31 else 0x30)
            encodeLength(pkt, b.size)
            pkt.write(b)

            synchronized(writeLock) {
                output.write(pkt.toByteArray())
                output.flush()
            }
            true
        } catch (_: Exception) {
            false
        }
    }

    private fun sendPing() {
        val output = out ?: return
        synchronized(writeLock) {
            output.write(byteArrayOf(0xC0.toByte(), 0x00))
            output.flush()
        }
    }
}
