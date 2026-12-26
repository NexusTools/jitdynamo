@file:OptIn(ExperimentalJsExport::class)

package com.nexustools.jitdynamo.js

import com.nexustools.jitdynamo.ir.DynamoFunctionDecl
import com.nexustools.jitdynamo.ir.DynamoIrBuilder
import com.nexustools.jitdynamo.ir.DynamoModule
import com.nexustools.jitdynamo.ir.DynamoParamDecl
import com.nexustools.jitdynamo.ir.DynamoType
import kotlin.js.ExperimentalJsExport
import kotlin.js.JsExport

/**
 * JS-exported builder facade producing [JsDynamoModule] instances.
 */
@JsExport
class JsDynamoIrBuilder(
    val moduleName: String
) {
    private val functions = ArrayList<DynamoFunctionDecl>()

    fun build(): JsDynamoModule = JsDynamoModule(
        DynamoModule(name = moduleName, functions = functions.toList())
    )

    fun buildAddI64Function(name: String): JsDynamoModule {
        val fn = DynamoIrBuilder(
            id = name,
            params = listOf(
                DynamoParamDecl("a", DynamoType.I64),
                DynamoParamDecl("b", DynamoType.I64)
            ),
            returnType = DynamoType.I64
        ).apply {
            val rA = allocReg(DynamoType.I64)
            val rB = allocReg(DynamoType.I64)
            val rSum = allocReg(DynamoType.I64)
            val entry = createBlock("entry")
            switchToBlock(entry)
            loadParam(rA, 0)
            loadParam(rB, 1)
            addI64(rSum, rA, rB)
            ret(rSum)
        }.build()
        functions.add(fn)
        return build()
    }
}
