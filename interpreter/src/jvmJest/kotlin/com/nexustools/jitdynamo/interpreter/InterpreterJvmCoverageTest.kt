package com.nexustools.jitdynamo.interpreter

import com.nexustools.jitdynamo.ir.DynamoIrBuilder
import com.nexustools.jitdynamo.ir.DynamoType
import com.nexustools.jitdynamo.ir.opt.DynamoOptimizationLevel
import com.nexustools.jitdynamo.spi.DynamoDefaultRuntimeHooks
import com.nexustools.knode.jest.dsl.JestSuite
import com.nexustools.knode.jest.dsl.expect
import com.nexustools.knode.jest.dsl.it
import com.nexustools.knode.jest.dsl.jestSuite
import java.util.concurrent.CancellationException

private class SubCancellationException(msg: String) : CancellationException(msg)

@JestSuite
val interpreterJvmCoverageTestSuite = jestSuite("InterpreterJvmCoverageTest") {
    it("exercisesIsNonCatchableFatalAcrossJvmErrorsAndCancellationSubclasses") {
        val hooks = object : DynamoDefaultRuntimeHooks() {
            override fun callDirect(functionName: String, args: Array<Any?>): Any? = when (functionName) {
                "throwAssert" -> throw AssertionError("catchable_assert")
                "throwLinkage" -> throw LinkageError("fatal_linkage")
                "throwCancel" -> throw SubCancellationException("fatal_cancel")
                else -> null
            }
        }
        val interpreter = DynamoInterpreter(hooks, optimizationLevel = DynamoOptimizationLevel.O0)

        fun buildTryCatchCaller(callee: String) = DynamoIrBuilder("try_$callee", returnType = DynamoType.Str).apply {
            val rRes = allocReg(DynamoType.Dynamic)
            val rCaught = allocReg(DynamoType.Dynamic)
            val rStr = allocReg(DynamoType.Str)
            val bTry = createBlock("try")
            val bCatch = createBlock("catch")

            switchToBlock(bTry)
            callDirect(rRes, callee)
            constStr(rStr, "ok")
            ret(rStr)

            switchToBlock(bCatch)
            catchException(rCaught)
            constStr(rStr, "caught")
            ret(rStr)

            addTryRegion(bTry, bTry, catchBlock = bCatch, catchReg = rCaught)
        }.build()

        // AssertionError IS catchable (not non-catchable fatal)
        expect(interpreter.execute(buildTryCatchCaller("throwAssert"))).toBe("caught")

        // LinkageError and CancellationException subclass bypass catch block
        expect {
            interpreter.execute(buildTryCatchCaller("throwLinkage"))
        }.toThrow(LinkageError::class)
        expect {
            interpreter.execute(buildTryCatchCaller("throwCancel"))
        }.toThrow(SubCancellationException::class)

        // Direct test of InterpreterConcurrentMap.putIfAbsent
        val cmap = InterpreterConcurrentMap<String, Int>()
        expect(cmap.putIfAbsent("k", 1) == null).toBe(true)
        expect(cmap.putIfAbsent("k", 2)).toBe(1)
        expect(cmap.removeIfSame("k", 99)).toBe(false)
        expect(cmap.removeIfSame("k", 1)).toBe(true)
    }
}
