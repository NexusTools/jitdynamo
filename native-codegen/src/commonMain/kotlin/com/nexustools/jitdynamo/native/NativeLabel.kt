package com.nexustools.jitdynamo.native

/**
 * Label token representing a code offset in a [NativeCodeBuffer] for forward and backward branches.
 */
internal class NativeLabel(val name: String? = null) {
    internal var boundOffset: Int = -1
        private set

    val isBound: Boolean
        get() = boundOffset >= 0

    internal fun bindAt(offset: Int) {
        check(offset >= 0) { "Label offset must be non-negative: $offset" }
        check(boundOffset < 0) {
            "Label '${name ?: "<anonymous>"}' is already bound at offset $boundOffset"
        }
        boundOffset = offset
    }

    override fun toString(): String {
        val labelName = name ?: "<anonymous>"
        return if (isBound) "NativeLabel($labelName@$boundOffset)" else "NativeLabel($labelName@unbound)"
    }
}
