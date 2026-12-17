package com.nexustools.jitdynamo.ir

/**
 * Runtime host primitive number classifications used to preserve numeric kind discrimination on platforms without distinct boxing.
 */
enum class DynamoNumericKind {
    BYTE,
    SHORT,
    INT,
    LONG,
    FLOAT,
    DOUBLE
}
