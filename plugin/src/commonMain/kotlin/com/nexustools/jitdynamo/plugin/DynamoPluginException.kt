package com.nexustools.jitdynamo.plugin

import com.nexustools.jitdynamo.spi.DynamoException

/**
 * Exception raised on plugin container corruption, digest/signature mismatch, binary frame error,
 * or lifecycle violations.
 */
class DynamoPluginException(
    message: String,
    cause: Throwable? = null
) : DynamoException(message, message, cause)
