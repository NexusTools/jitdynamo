package com.nexustools.jitdynamo.gradle

import com.nexustools.jitdynamo.ir.DynamoModule
import java.io.File

/**
 * Service Provider Interface (SPI) implemented by language frontends (JS, TS, PHP, custom DSLs)
 * to parse source files and lower them into [DynamoModule] IR for AOT/wrapper generation.
 */
interface JitDynamoFrontendProvider {
    val id: String

    val fileExtensions: Set<String>

    fun parseAndLower(file: File, basePackage: String): DynamoModule
}
