package com.tailg.protocol

object VideoHeader {
    fun build7InchHandshake(width: Int, height: Int): ByteArray {
        val buf = ByteArray(69)
        val txt = "android".toByteArray()
        System.arraycopy(txt,0,buf,1,txt.size)
        buf[65] = (width shr 8).toByte()
        buf[66] = (width and 0xFF).toByte()
        buf[67] = (height shr 8).toByte()
        buf[68] = (height and 0xFF).toByte()
        return buf
    }
}
