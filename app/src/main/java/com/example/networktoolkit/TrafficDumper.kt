package com.example.networktoolkit

interface TrafficDumper {
    fun write(direction: Byte, data: ByteArray, offset: Int, length: Int)
    fun close()
}