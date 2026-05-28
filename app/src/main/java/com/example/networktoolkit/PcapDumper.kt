package com.example.networktoolkit

import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong

class PcapDumper(
    private val dumpDir: String,
    private val hostname: String,
    clientSocket: Socket,
    serverSocket: Socket,
    private val pcapIpMode: String,
    connId: Long
) : TrafficDumper {
    companion object {
        private val fallbackCounter = AtomicLong(0)
    }

    private data class Endpoint(
        val ip: ByteArray,
        val port: Int,
        var seq: Int,
        var ack: Int
    )

    private val output: OutputStream
    private val clientEndpoint: Endpoint
    private val serverEndpoint: Endpoint

    init {
        val dir = File(dumpDir)
        if (!dir.exists()) dir.mkdirs()

        val safeHost = hostname.map { ch ->
            if (ch.isLetterOrDigit() || ch == '-' || ch == '_') ch else '_'
        }.joinToString("")

        val id = if (connId > 0) connId else fallbackCounter.incrementAndGet()
        val ts = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val file = File(dir, "${ts}_${safeHost}_$id.pcap")
        output = BufferedOutputStream(FileOutputStream(file, false))
        writeGlobalHeader()

        val clientIp = if (pcapIpMode == "real") clientSocket.inetAddress.address else fakeClientIp()
        val serverIp = if (pcapIpMode == "real") serverSocket.inetAddress.address else fakeServerIp()
        val clientPort = if (pcapIpMode == "real") clientSocket.port else 12345
        val serverPort = if (pcapIpMode == "real") serverSocket.port else serverSocket.port

        clientEndpoint = Endpoint(clientIp, clientPort, 1, 1)
        serverEndpoint = Endpoint(serverIp, serverPort, 1, 1)
    }

    @Synchronized
    override fun write(direction: Byte, data: ByteArray, offset: Int, length: Int) {
        if (length <= 0) return

        val src = if (direction == BinaryDumper.DIRECTION_CLIENT_TO_SERVER) clientEndpoint else serverEndpoint
        val dst = if (direction == BinaryDumper.DIRECTION_CLIENT_TO_SERVER) serverEndpoint else clientEndpoint

        val payload = data.copyOfRange(offset, offset + length)
        writePacket(src, dst, payload)
    }

    @Synchronized
    override fun close() {
        runCatching { output.flush() }
        runCatching { output.close() }
    }

    private fun writeGlobalHeader() {
        val header = ByteBuffer.allocate(24).order(ByteOrder.LITTLE_ENDIAN)
        header.putInt(0xa1b2c3d4.toInt())
        header.putShort(2)
        header.putShort(4)
        header.putInt(0)
        header.putInt(0)
        header.putInt(65535)
        header.putInt(1)
        output.write(header.array())
    }

    private fun writePacket(src: Endpoint, dst: Endpoint, payload: ByteArray) {
        val ethernetLen = 14
        val ipLen = 20
        val tcpLen = 20
        val totalLen = ethernetLen + ipLen + tcpLen + payload.size

        val tsMillis = System.currentTimeMillis()
        val tsSec = (tsMillis / 1000).toInt()
        val tsUsec = ((tsMillis % 1000) * 1000).toInt()

        val record = ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN)
        record.putInt(tsSec)
        record.putInt(tsUsec)
        record.putInt(totalLen)
        record.putInt(totalLen)
        output.write(record.array())

        val packet = ByteBuffer.allocate(totalLen).order(ByteOrder.BIG_ENDIAN)
        packet.put(byteArrayOf(0, 0, 0, 0, 0, 1))
        packet.put(byteArrayOf(0, 0, 0, 0, 0, 2))
        packet.putShort(0x0800.toShort())

        val ipHeaderStart = packet.position()
        packet.put(0x45.toByte())
        packet.put(0.toByte())
        packet.putShort((ipLen + tcpLen + payload.size).toShort())
        packet.putShort(0.toShort())
        packet.putShort(0x4000.toShort())
        packet.put(64.toByte())
        packet.put(6.toByte())
        packet.putShort(0.toShort())
        packet.put(src.ip)
        packet.put(dst.ip)

        val tcpHeaderStart = packet.position()
        packet.putShort(src.port.toShort())
        packet.putShort(dst.port.toShort())
        packet.putInt(src.seq)
        packet.putInt(src.ack)
        packet.put(0x50.toByte())
        packet.put(0x18.toByte())
        packet.putShort(65535.toShort())
        packet.putShort(0.toShort())
        packet.putShort(0.toShort())
        packet.put(payload)

        src.seq += payload.size
        dst.ack = src.seq

        output.write(packet.array())
        output.flush()
    }

    private fun fakeClientIp(): ByteArray = InetAddress.getByName("10.0.0.1").address
    private fun fakeServerIp(): ByteArray = InetAddress.getByName("10.0.0.2").address
}
