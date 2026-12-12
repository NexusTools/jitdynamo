package com.nexustools.jitdynamo.wrapper

interface RuntimeCalculatorProxy {
    fun compute(x: Long): Long
    fun label(prefix: String): String
}
