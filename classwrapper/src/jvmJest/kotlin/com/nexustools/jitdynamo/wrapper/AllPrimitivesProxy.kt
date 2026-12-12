package com.nexustools.jitdynamo.wrapper

interface AllPrimitivesProxy {
    fun echoBool(v: Boolean): Boolean
    fun echoByte(v: Byte): Byte
    fun echoShort(v: Short): Short
    fun echoChar(v: Char): Char
    fun echoInt(v: Int): Int
    fun echoLong(v: Long): Long
    fun echoFloat(v: Float): Float
    fun echoDouble(v: Double): Double
    fun echoString(v: String): String
    fun echoAny(v: Any): Any
    fun pingVoid()
}
