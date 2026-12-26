package com.nexustools.jitdynamo.wasm

import com.nexustools.jitdynamo.ir.DynamoCmpPredicate
import com.nexustools.jitdynamo.ir.DynamoFunctionEffects
import com.nexustools.jitdynamo.ir.DynamoIrBuilder
import com.nexustools.jitdynamo.ir.DynamoIrVerifier
import com.nexustools.jitdynamo.ir.DynamoModule
import com.nexustools.jitdynamo.ir.DynamoParamDecl
import com.nexustools.jitdynamo.ir.DynamoType
import com.nexustools.jitdynamo.ir.opt.DynamoOptimizationLevel
import com.nexustools.knode.jest.dsl.JestSuite
import com.nexustools.knode.jest.dsl.expect
import com.nexustools.knode.jest.dsl.it
import com.nexustools.knode.jest.dsl.jestSuite

@JestSuite
val wasmBinaryAndCompilerSuite = jestSuite("WasmBinaryAndCompilerTest") {
    val verifier = DynamoIrVerifier()

    it("encodesSpecCompliantWasmSectionsLeb128Ieee754AndSimd") {
        val w = WasmBinaryWriter()
        w.writeHeader()

        val types = listOf(
            WasmBinaryWriter.FuncType(listOf(WasmBinaryWriter.ValueType.I32, WasmBinaryWriter.ValueType.F64), listOf(WasmBinaryWriter.ValueType.V128))
        )
        w.writeTypeSection(types)
        w.writeImportSection(
            listOf(
                WasmBinaryWriter.ImportEntry("env", "mem", WasmBinaryWriter.ImportDesc.Memory(WasmBinaryWriter.Limits(1, 16))),
                WasmBinaryWriter.ImportEntry("host", "log", WasmBinaryWriter.ImportDesc.Func(0))
            )
        )
        w.writeFunctionSection(listOf(0))
        w.writeTableSection(listOf(WasmBinaryWriter.TableEntry(WasmBinaryWriter.ValueType.FUNCREF, WasmBinaryWriter.Limits(1, 4))))
        w.writeMemorySection(listOf(WasmBinaryWriter.Limits(1, 2)))
        w.writeGlobalSection(
            listOf(
                WasmBinaryWriter.GlobalEntry(WasmBinaryWriter.ValueType.I32, mutable = true, initExpr = WasmBinaryWriter.i32ConstExpr(-42)),
                WasmBinaryWriter.GlobalEntry(WasmBinaryWriter.ValueType.F64, mutable = false, initExpr = WasmBinaryWriter.f64ConstExpr(-3.5))
            )
        )
        w.writeExportSection(listOf(WasmBinaryWriter.ExportEntry("main", WasmBinaryWriter.ExportKind.FUNC, 1)))
        w.writeStartSection(1)
        w.writeElementSection(listOf(WasmBinaryWriter.ElementSegment(0, WasmBinaryWriter.i32ConstExpr(0), intArrayOf(1))))

        val bodyWriter = WasmBinaryWriter().apply {
            writeV128Const(0x0102030405060708L, 0x1112131415161718L)
            writeByte(WasmBinaryWriter.Opcodes.F64_CONST)
            writeF64(2.5)
            writeSimdOp(WasmBinaryWriter.Opcodes.SIMD_F64X2_SPLAT)
            writeSimdOp(WasmBinaryWriter.Opcodes.SIMD_F64X2_ADD)
        }
        w.writeCodeSection(listOf(WasmBinaryWriter.CodeBody(listOf(WasmBinaryWriter.LocalDecl(2, WasmBinaryWriter.ValueType.I64)), bodyWriter.toByteArray())))
        w.writeDataSection(listOf(WasmBinaryWriter.DataSegment(0, WasmBinaryWriter.i32ConstExpr(0), byteArrayOf(0x41, 0x42))))
        w.writeNameCustomSection("simd_mod", listOf(WasmBinaryWriter.FunctionNameEntry(1, "main", listOf(0 to "x"))))

        val bytes = w.toByteArray()
        // Magic \0asm and version 1
        expect(bytes[0].toInt() and 0xFF).toBe(0x00)
        expect(bytes[1].toInt() and 0xFF).toBe(0x61)
        expect(bytes[2].toInt() and 0xFF).toBe(0x73)
        expect(bytes[3].toInt() and 0xFF).toBe(0x6D)
        expect(bytes[4].toInt() and 0xFF).toBe(0x01)
        expect(bytes[5].toInt() and 0xFF).toBe(0x00)
        expect(bytes[6].toInt() and 0xFF).toBe(0x00)
        expect(bytes[7].toInt() and 0xFF).toBe(0x00)

        // Walk section IDs in order: 1..11 then 0 (custom "name")
        val sectionIds = ArrayList<Int>()
        var cursor = 8
        while (cursor < bytes.size) {
            val secId = bytes[cursor++].toInt() and 0xFF
            sectionIds.add(secId)
            var secLen = 0
            var shift = 0
            while (true) {
                val b = bytes[cursor++].toInt() and 0xFF
                secLen = secLen or ((b and 0x7F) shl shift)
                if ((b and 0x80) == 0) break
                shift += 7
            }
            cursor += secLen
        }
        expect(cursor).toBe(bytes.size)
        expect(sectionIds).toEqual(listOf(1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 0))

        // Verify signed LEB128 boundary encodings
        val sWriter = WasmBinaryWriter()
        sWriter.writeS32(-1)
        expect(sWriter.toByteArray().toList()).toEqual(listOf(0x7F.toByte()))
        sWriter.clear()
        sWriter.writeS64(Long.MIN_VALUE)
        expect(sWriter.toByteArray().size).toBe(10)
    }

    it("structuresMultiExitLoopsAndFallsBackToDispatcherForIrreducibleCfgs") {
        val structurer = WasmCfgStructurer()

        // Multi-exit loop: loop header exits to bExitA on i >= n, and body exits to bExitB on i == 3
        val multiExitFn = DynamoIrBuilder(
            id = "multi_exit",
            params = listOf(DynamoParamDecl("n", DynamoType.I32)),
            returnType = DynamoType.I32
        ).apply {
            val rN = allocReg(DynamoType.I32)
            val rI = allocReg(DynamoType.I32)
            val rOne = allocReg(DynamoType.I32)
            val rThree = allocReg(DynamoType.I32)
            val rTen = allocReg(DynamoType.I32)
            val rCond1 = allocReg(DynamoType.Bool)
            val rCond2 = allocReg(DynamoType.Bool)
            val rOut = allocReg(DynamoType.I32)

            val bEntry = createBlock("entry")
            val bHeader = createBlock("header")
            val bBody = createBlock("body")
            val bStep = createBlock("step")
            val bExitA = createBlock("exitA")
            val bExitB = createBlock("exitB")
            val bMerge = createBlock("merge")

            switchToBlock(bEntry)
            loadParam(rN, 0)
            constI32(rI, 0)
            constI32(rOne, 1)
            constI32(rThree, 3)
            constI32(rTen, 10)
            jump(bHeader)

            switchToBlock(bHeader)
            cmpI32(rCond1, rI, rN, DynamoCmpPredicate.LT)
            branchIfTrue(rCond1, bBody, bExitA)

            switchToBlock(bBody)
            cmpI32(rCond2, rI, rThree, DynamoCmpPredicate.EQ)
            branchIfTrue(rCond2, bExitB, bStep)

            switchToBlock(bStep)
            addI32(rI, rI, rOne)
            jump(bHeader)

            switchToBlock(bExitA)
            move(rOut, rI)
            jump(bMerge)

            switchToBlock(bExitB)
            addI32(rOut, rI, rTen)
            jump(bMerge)

            switchToBlock(bMerge)
            ret(rOut)
        }.build()
        verifier.verify(multiExitFn)

        val multiNode = structurer.structure(multiExitFn)
        fun hasMultiExit(n: WasmCfgStructurer.WasmCfgNode): Boolean = when (n) {
            is WasmCfgStructurer.WasmCfgNode.MultiExitLoop -> true
            is WasmCfgStructurer.WasmCfgNode.Seq -> n.nodes.any(::hasMultiExit)
            is WasmCfgStructurer.WasmCfgNode.If -> hasMultiExit(n.thenNode) || (n.elseNode != null && hasMultiExit(n.elseNode!!))
            else -> false
        }
        expect(hasMultiExit(multiNode)).toBe(true)

        // Irreducible CFG (entry branches to b1 or b2, b1 <-> b2) -> Dispatcher
        val irrFn = DynamoIrBuilder(
            id = "irreducible_cfg",
            params = listOf(DynamoParamDecl("flag", DynamoType.Bool)),
            returnType = DynamoType.I32
        ).apply {
            val rFlag = allocReg(DynamoType.Bool)
            val rAcc = allocReg(DynamoType.I32)
            val rOne = allocReg(DynamoType.I32)
            val rTwo = allocReg(DynamoType.I32)
            val rLimit = allocReg(DynamoType.I32)
            val rCond = allocReg(DynamoType.Bool)

            val bEntry = createBlock("entry")
            val b1 = createBlock("b1")
            val b2 = createBlock("b2")
            val bExit = createBlock("exit")

            switchToBlock(bEntry)
            loadParam(rFlag, 0)
            constI32(rAcc, 0)
            constI32(rOne, 1)
            constI32(rTwo, 2)
            constI32(rLimit, 5)
            branchIfTrue(rFlag, b1, b2)

            switchToBlock(b1)
            addI32(rAcc, rAcc, rOne)
            cmpI32(rCond, rAcc, rLimit, DynamoCmpPredicate.LT)
            branchIfTrue(rCond, b2, bExit)

            switchToBlock(b2)
            addI32(rAcc, rAcc, rTwo)
            jump(b1)

            switchToBlock(bExit)
            ret(rAcc)
        }.build()
        verifier.verify(irrFn)

        val irrNode = structurer.structure(irrFn)
        expect(irrNode is WasmCfgStructurer.WasmCfgNode.Dispatcher).toBe(true)

        // Compile both to .wasm binaries on any KMP target
        val mod = DynamoModule("cfg_suite", functions = listOf(multiExitFn, irrFn))
        val artifact = WasmIrCompiler(optimizationLevel = DynamoOptimizationLevel.O0).compileModule(mod)
        expect(artifact.wasmBytes.size > 8).toBe(true)
        expect(artifact.functions.size).toBe(2)
    }

    it("omitsExceptionGlobalsForNoThrowFunctionsAndSupportsPureInlinedMath") {
        val pureFn = DynamoIrBuilder(
            id = "pure_math",
            params = listOf(DynamoParamDecl("x", DynamoType.F64), DynamoParamDecl("y", DynamoType.F64)),
            returnType = DynamoType.F64,
            effects = DynamoFunctionEffects(isPure = true, isReadOnly = true, isNoThrow = true, isNoAlloc = true, isLeaf = true)
        ).apply {
            val rX = allocReg(DynamoType.F64)
            val rY = allocReg(DynamoType.F64)
            val rE = allocReg(DynamoType.F64)
            val rL = allocReg(DynamoType.F64)
            val rT = allocReg(DynamoType.F64)
            val rErf = allocReg(DynamoType.F64)
            val rFma = allocReg(DynamoType.F64)

            loadParam(rX, 0)
            loadParam(rY, 1)
            expF64(rE, rX)
            expm1F64(rL, rY)
            logF64(rT, rE)
            tanhF64(rT, rT)
            erfF64(rErf, rX)
            fmaF64(rFma, rT, rL, rErf)
            ret(rFma)
        }.build()
        verifier.verify(pureFn)

        val mod = DynamoModule("pure_math_mod", functions = listOf(pureFn))
        val pureArtifact = WasmIrCompiler(
            optimizationLevel = DynamoOptimizationLevel.O3,
            mathStrategy = WasmMathIntrinsics.Strategy.PURE_WASM_INLINED
        ).compileModule(mod)

        expect(pureArtifact.usesExcGlobals).toBe(false)
        expect(pureArtifact.usesLinearMemory).toBe(false)
        expect(pureArtifact.requiredImports.isEmpty()).toBe(true)
        expect(pureArtifact.functions[0].usesExceptionState).toBe(false)
    }
}
