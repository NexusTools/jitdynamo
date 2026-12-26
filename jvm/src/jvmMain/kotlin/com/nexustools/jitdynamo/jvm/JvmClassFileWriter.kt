package com.nexustools.jitdynamo.jvm

import com.nexustools.jitdynamo.ir.DynamoAnnotation
import com.nexustools.jitdynamo.ir.DynamoClassDecl
import com.nexustools.jitdynamo.ir.DynamoConstantPool
import com.nexustools.jitdynamo.ir.DynamoEnumDecl
import com.nexustools.jitdynamo.ir.DynamoFieldDecl
import com.nexustools.jitdynamo.ir.DynamoFunctionDecl
import com.nexustools.jitdynamo.ir.DynamoInterfaceDecl
import com.nexustools.jitdynamo.ir.DynamoModifier
import com.nexustools.jitdynamo.ir.DynamoModule
import com.nexustools.jitdynamo.ir.DynamoNamespaceDecl
import com.nexustools.jitdynamo.ir.DynamoOpcode
import com.nexustools.jitdynamo.ir.DynamoType
import com.nexustools.jitdynamo.ir.DynamoVisibility
import com.nexustools.jitdynamo.spi.DynamoPolymorphicIC
import com.nexustools.jitdynamo.spi.DynamoShapeObject
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.lang.reflect.Modifier

/**
 * Direct JVMS v55.0 (`major_version = 55`, Java 11) `.class` binary writer for
 * [DynamoModule], [DynamoClassDecl], [DynamoInterfaceDecl], [DynamoEnumDecl], and [DynamoNamespaceDecl] trees,
 * supporting `MethodParameters`, generic `Signature`, `RuntimeVisibleAnnotations`, and `dexCompatible` lowering.
 */
class JvmClassFileWriter {
    data class EmittedModuleClasses(
        val classBytes: Map<String, ByteArray>,
        val bindings: List<JvmHooksContext.FunctionBinding>,
        val topLevelInitFunctionId: String?,
        val constantPoolsByFnId: Map<String, DynamoConstantPool> = emptyMap()
    )

    data class MethodParameterSpec(
        val name: String,
        val accessFlags: Int = 0
    )

    data class FieldSpec(
        val accessFlags: Int,
        val name: String,
        val descriptor: String,
        val constantValue: Any? = null,
        val signature: String? = null,
        val annotations: List<DynamoAnnotation> = emptyList()
    )

    data class MethodSpec(
        val accessFlags: Int,
        val name: String,
        val descriptor: String,
        val codeAttributeBytes: ByteArray? = null,
        val signature: String? = null,
        val methodParameters: List<MethodParameterSpec> = emptyList(),
        val annotations: List<DynamoAnnotation> = emptyList(),
        val parameterAnnotations: List<List<DynamoAnnotation>> = emptyList()
    )

    private data class CollectedNamespaceHolder(
        val holderBinaryName: String,
        val sourceFile: String,
        val functions: List<DynamoFunctionDecl>,
        val constants: Map<String, Any?>
    )

    private data class CollectedModuleDecls(
        val interfaces: List<DynamoInterfaceDecl>,
        val classes: List<DynamoClassDecl>,
        val enums: List<DynamoEnumDecl>,
        val namespaceHolders: List<CollectedNamespaceHolder>
    )

    @JvmOverloads
    fun emitModule(
        module: DynamoModule,
        parentClassLoader: ClassLoader? = null,
        dexCompatible: Boolean = false,
        requiresLoopHooks: Boolean = true
    ): EmittedModuleClasses {
        val collected = collectModuleDecls(module)
        val baseContext = buildModuleCompileContext(collected, parentClassLoader, requiresLoopHooks)
        val existingNames = HashSet<String>().apply {
            collected.interfaces.forEach { add(it.qualifiedName) }
            collected.classes.forEach { add(it.qualifiedName) }
            collected.enums.forEach { add(it.qualifiedName) }
        }
        val hasTopLevelHolder = module.functions.isNotEmpty() ||
            module.topLevelInit != null ||
            module.constants.isNotEmpty()
        val holderBinaryName = if (hasTopLevelHolder) {
            computeModuleHolderBinaryName(module, existingNames)
        } else {
            null
        }

        val usedHolderMethodNames = HashSet<String>()
        val topLevelEntries = ArrayList<Pair<DynamoFunctionDecl, String>>()
        val holderBindings = ArrayList<JvmHooksContext.FunctionBinding>()
        val enrichedMap = LinkedHashMap(baseContext.functionsByIdOrName)

        if (holderBinaryName != null) {
            existingNames.add(holderBinaryName)
            module.topLevelInit?.let { initFn ->
                val mName = uniqueMethodName("__topLevelInit", usedHolderMethodNames)
                topLevelEntries.add(initFn to mName)
            }
            for (fn in module.functions) {
                val mName = uniqueMethodName(fn.name, usedHolderMethodNames)
                topLevelEntries.add(fn to mName)
            }
            for ((fn, mName) in topLevelEntries) {
                val hasCaptures = fn.captureNames.isNotEmpty()
                val desc = functionMethodDescriptor(fn, hasCaptures)
                val binding = JvmHooksContext.FunctionBinding(
                    declaration = fn,
                    ownerBinaryName = holderBinaryName,
                    jvmMethodName = mName,
                    descriptor = desc,
                    isStatic = true,
                    icSlots = fn.icSlotNames.map { DynamoPolymorphicIC(it) },
                    hasCapturesParam = hasCaptures
                )
                holderBindings.add(binding)
                enrichedMap[fn.id] = binding
                if (fn.name !in enrichedMap) enrichedMap[fn.name] = binding
            }
        }

        // Pre-register namespace holder function bindings so cross-calls work via CALL_DIRECT
        val nsEntriesList = ArrayList<Pair<CollectedNamespaceHolder, List<Pair<DynamoFunctionDecl, String>>>>()
        val nsBindingsList = ArrayList<List<JvmHooksContext.FunctionBinding>>()
        for (nsHolder in collected.namespaceHolders) {
            var uniqueHolderName = nsHolder.holderBinaryName
            var idx = 1
            while (uniqueHolderName in existingNames) {
                uniqueHolderName = "${nsHolder.holderBinaryName}$${idx++}"
            }
            existingNames.add(uniqueHolderName)
            val resolvedHolder = nsHolder.copy(holderBinaryName = uniqueHolderName)
            val usedNsMethods = HashSet<String>()
            val fnEntries = ArrayList<Pair<DynamoFunctionDecl, String>>()
            val fnBindings = ArrayList<JvmHooksContext.FunctionBinding>()
            for (fn in resolvedHolder.functions) {
                val mName = uniqueMethodName(fn.name, usedNsMethods)
                fnEntries.add(fn to mName)
                val hasCaptures = fn.captureNames.isNotEmpty()
                val desc = functionMethodDescriptor(fn, hasCaptures)
                val binding = JvmHooksContext.FunctionBinding(
                    declaration = fn,
                    ownerBinaryName = resolvedHolder.holderBinaryName,
                    jvmMethodName = mName,
                    descriptor = desc,
                    isStatic = true,
                    icSlots = fn.icSlotNames.map { DynamoPolymorphicIC(it) },
                    hasCapturesParam = hasCaptures
                )
                fnBindings.add(binding)
                enrichedMap[fn.id] = binding
                if (fn.name !in enrichedMap) enrichedMap[fn.name] = binding
            }
            nsEntriesList.add(resolvedHolder to fnEntries)
            nsBindingsList.add(fnBindings)
        }

        val compileContext = baseContext.copy(functionsByIdOrName = enrichedMap)

        val classBytes = LinkedHashMap<String, ByteArray>()
        val bindings = ArrayList<JvmHooksContext.FunctionBinding>()

        for (iface in collected.interfaces) {
            val binaryName = iface.qualifiedName
            val bytes = writeInterface(
                iface = iface,
                moduleContext = compileContext,
                sourceFile = iface.sourceSpan?.file ?: module.sourceFile,
                dexCompatible = dexCompatible
            )
            classBytes[binaryName] = bytes
        }

        for (cls in collected.classes) {
            val binaryName = cls.qualifiedName
            val (bytes, clsBindings) = writeClassWithBindings(
                cls = cls,
                moduleContext = compileContext,
                sourceFile = cls.sourceSpan?.file ?: module.sourceFile,
                dexCompatible = dexCompatible
            )
            classBytes[binaryName] = bytes
            bindings.addAll(clsBindings)
        }

        for (en in collected.enums) {
            val binaryName = en.qualifiedName
            val (bytes, enBindings) = writeEnumWithBindings(
                en = en,
                moduleContext = compileContext,
                sourceFile = en.sourceSpan?.file ?: module.sourceFile,
                dexCompatible = dexCompatible
            )
            classBytes[binaryName] = bytes
            bindings.addAll(enBindings)
        }

        if (holderBinaryName != null) {
            emitHolderClass(
                holderBinaryName = holderBinaryName,
                sourceFile = module.sourceFile,
                constants = module.constants,
                entries = topLevelEntries,
                initialBindings = holderBindings,
                usedMethodNames = usedHolderMethodNames,
                compileContext = compileContext,
                dexCompatible = dexCompatible,
                outClassBytes = classBytes,
                outBindings = bindings
            )
        }

        for (i in nsEntriesList.indices) {
            val (nsHolder, entries) = nsEntriesList[i]
            val nsBindings = nsBindingsList[i]
            val usedNames = entries.mapTo(HashSet()) { it.second }
            emitHolderClass(
                holderBinaryName = nsHolder.holderBinaryName,
                sourceFile = nsHolder.sourceFile,
                constants = nsHolder.constants,
                entries = entries,
                initialBindings = nsBindings,
                usedMethodNames = usedNames,
                compileContext = compileContext,
                dexCompatible = dexCompatible,
                outClassBytes = classBytes,
                outBindings = bindings
            )
        }

        val constantPoolsByFnId = LinkedHashMap<String, DynamoConstantPool>()
        for (fn in module.allFunctions()) {
            constantPoolsByFnId[fn.id] = fn.constantPool
        }
        for (b in bindings) {
            constantPoolsByFnId[b.declaration.id] = b.declaration.constantPool
        }

        return EmittedModuleClasses(
            classBytes = classBytes,
            bindings = bindings,
            topLevelInitFunctionId = module.topLevelInit?.id,
            constantPoolsByFnId = constantPoolsByFnId
        )
    }

    private fun emitHolderClass(
        holderBinaryName: String,
        sourceFile: String,
        constants: Map<String, Any?>,
        entries: List<Pair<DynamoFunctionDecl, String>>,
        initialBindings: List<JvmHooksContext.FunctionBinding>,
        usedMethodNames: MutableSet<String>,
        compileContext: JvmMethodCodeEmitter.ModuleCompileContext,
        dexCompatible: Boolean,
        outClassBytes: MutableMap<String, ByteArray>,
        outBindings: MutableList<JvmHooksContext.FunctionBinding>
    ) {
        val holderInternal = JvmTypeDescriptor.toInternalName(holderBinaryName)
        val cp = JvmConstantPoolBuilder()
        val fields = ArrayList<FieldSpec>()
        val methods = ArrayList<MethodSpec>()
        val holderBindings = ArrayList(initialBindings)

        val clinitInits = ArrayList<Triple<String, DynamoType, Any?>>()
        for ((cName, cVal) in constants) {
            val cType = JvmTypeDescriptor.inferConstantType(cVal)
            val desc = JvmTypeDescriptor.descriptorOf(cType)
            val cv = constantValueIfSupported(cVal)
            fields.add(FieldSpec(ACC_PUBLIC or ACC_STATIC or ACC_FINAL, cName, desc, cv))
            if (cv == null && cVal != null) {
                clinitInits.add(Triple(cName, cType, cVal))
            }
        }
        if (clinitInits.isNotEmpty()) {
            val clinitEmitter = createEmitter(holderInternal, "<clinit>", "()V", true, cp, compileContext, dexCompatible)
            for ((name, type, value) in clinitInits) {
                clinitEmitter.emitConstantValue(value, type)
                clinitEmitter.emitPutStatic(holderInternal, name, JvmTypeDescriptor.descriptorOf(type))
            }
            clinitEmitter.emitOp(0xB1)
            methods.add(MethodSpec(ACC_STATIC, "<clinit>", "()V", clinitEmitter.buildCodeAttributeBytes()))
        }

        for ((idx, pair) in entries.withIndex()) {
            val (fn, mName) = pair
            val binding = holderBindings[idx]
            emitFunctionMethods(
                fn = fn,
                ownerInternal = holderInternal,
                ownerBinary = holderBinaryName,
                jvmMethodName = mName,
                accessFlags = ACC_PUBLIC or ACC_STATIC,
                isStatic = true,
                hasCapturesParam = binding.hasCapturesParam,
                cp = cp,
                compileContext = compileContext,
                dexCompatible = dexCompatible,
                outMethods = methods,
                outNestedBindings = holderBindings,
                usedMethodNames = usedMethodNames
            )
        }

        outClassBytes[holderBinaryName] = assembleClassFile(
            constantPool = cp,
            accessFlags = ACC_PUBLIC or ACC_SUPER,
            thisInternalName = holderInternal,
            superInternalName = JvmTypeDescriptor.OBJECT_INTERNAL,
            interfaces = emptyList(),
            fields = fields,
            methods = methods,
            sourceFile = sourceFile
        )
        outBindings.addAll(holderBindings)
    }

    @JvmOverloads
    internal fun writeInterface(
        iface: DynamoInterfaceDecl,
        moduleContext: JvmMethodCodeEmitter.ModuleCompileContext = JvmMethodCodeEmitter.ModuleCompileContext(),
        sourceFile: String = iface.sourceSpan?.file ?: "<unknown>",
        dexCompatible: Boolean = false
    ): ByteArray {
        val cp = JvmConstantPoolBuilder()
        val thisInternal = JvmTypeDescriptor.toInternalName(iface.qualifiedName)
        val superIfaces = iface.superInterfaces.map { JvmTypeDescriptor.toInternalName(it) }
        val fields = ArrayList<FieldSpec>()
        val methods = ArrayList<MethodSpec>()

        for ((cName, cVal) in iface.constants) {
            val cType = JvmTypeDescriptor.inferConstantType(cVal)
            fields.add(
                FieldSpec(
                    accessFlags = ACC_PUBLIC or ACC_STATIC or ACC_FINAL,
                    name = cName,
                    descriptor = JvmTypeDescriptor.descriptorOf(cType),
                    constantValue = constantValueIfSupported(cVal)
                )
            )
        }

        for (m in iface.methods) {
            val isStaticMethod = DynamoModifier.STATIC in m.modifiers
            val isAbstractMethod = DynamoModifier.ABSTRACT in m.modifiers || m.function.blocks.isEmpty()
            val desc = JvmTypeDescriptor.methodDescriptor(
                m.function.params.map { it.type },
                m.function.returnType
            )
            val sig = methodGenericSignatureIfNeeded(m.function)
            val methodParams = buildMethodParameterSpecs(m.function, hasCapturesParam = false)
            val combinedAnns = m.annotations + m.function.annotations
            val paramAnns = buildParamAnnotations(m.function, hasCapturesParam = false)
            if (isAbstractMethod) {
                methods.add(
                    MethodSpec(
                        accessFlags = ACC_PUBLIC or ACC_ABSTRACT,
                        name = m.name,
                        descriptor = desc,
                        codeAttributeBytes = null,
                        signature = sig,
                        methodParameters = methodParams,
                        annotations = combinedAnns,
                        parameterAnnotations = paramAnns
                    )
                )
            } else {
                val flags = ACC_PUBLIC or (if (isStaticMethod) ACC_STATIC else 0)
                val emitter = createEmitter(thisInternal, m.name, desc, isStaticMethod, cp, moduleContext, dexCompatible)
                emitter.emitFunctionBody(m.function, moduleContext, hasCapturesParam = false)
                methods.add(
                    MethodSpec(
                        accessFlags = flags,
                        name = m.name,
                        descriptor = desc,
                        codeAttributeBytes = emitter.buildCodeAttributeBytes(),
                        signature = sig,
                        methodParameters = methodParams,
                        annotations = combinedAnns,
                        parameterAnnotations = paramAnns
                    )
                )
            }
        }

        val classSig = if (iface.typeParameters.isNotEmpty()) {
            JvmTypeDescriptor.classGenericSignature(
                iface.typeParameters,
                JvmTypeDescriptor.OBJECT_INTERNAL,
                superIfaces
            )
        } else null

        return assembleClassFile(
            constantPool = cp,
            accessFlags = ACC_PUBLIC or ACC_INTERFACE or ACC_ABSTRACT,
            thisInternalName = thisInternal,
            superInternalName = JvmTypeDescriptor.OBJECT_INTERNAL,
            interfaces = superIfaces,
            fields = fields,
            methods = methods,
            sourceFile = sourceFile,
            signature = classSig,
            annotations = iface.annotations
        )
    }

    @JvmOverloads
    internal fun writeClass(
        cls: DynamoClassDecl,
        moduleContext: JvmMethodCodeEmitter.ModuleCompileContext = JvmMethodCodeEmitter.ModuleCompileContext(),
        sourceFile: String = cls.sourceSpan?.file ?: "<unknown>",
        dexCompatible: Boolean = false
    ): ByteArray = writeClassWithBindings(cls, moduleContext, sourceFile, dexCompatible).first

    private fun writeClassWithBindings(
        cls: DynamoClassDecl,
        moduleContext: JvmMethodCodeEmitter.ModuleCompileContext,
        sourceFile: String,
        dexCompatible: Boolean
    ): Pair<ByteArray, List<JvmHooksContext.FunctionBinding>> {
        val cp = JvmConstantPoolBuilder()
        val thisBinary = cls.qualifiedName
        val thisInternal = JvmTypeDescriptor.toInternalName(thisBinary)
        val superInternal = cls.superClass?.let { sup ->
            val resolvedFqn = moduleContext.classesByName[sup]?.qualifiedName ?: sup
            JvmTypeDescriptor.toInternalName(resolvedFqn)
        } ?: JvmTypeDescriptor.OBJECT_INTERNAL
        val ifaceInternals = cls.interfaces.map { iface ->
            val resolvedFqn = moduleContext.interfacesByName[iface]?.qualifiedName ?: iface
            JvmTypeDescriptor.toInternalName(resolvedFqn)
        }.toMutableList()

        val isIface = DynamoModifier.INTERFACE in cls.modifiers
        val isEnumMod = DynamoModifier.ENUM in cls.modifiers
        val isAbstractMod = DynamoModifier.ABSTRACT in cls.modifiers
        val classFlags = if (isIface) {
            ACC_PUBLIC or ACC_INTERFACE or ACC_ABSTRACT
        } else {
            ACC_PUBLIC or ACC_SUPER or
                (if (isAbstractMod) ACC_ABSTRACT else 0) or
                (if (DynamoModifier.FINAL in cls.modifiers) ACC_FINAL else 0) or
                (if (isEnumMod) ACC_ENUM else 0)
        }

        val fields = ArrayList<FieldSpec>()
        val instanceFieldInits = ArrayList<Triple<String, DynamoType, Any?>>()
        val clinitInits = ArrayList<Triple<String, DynamoType, Any?>>()

        for (f in cls.fields) {
            val flags = visibilityToAccessFlags(f.visibility) or
                (if (DynamoModifier.FINAL in f.modifiers || DynamoModifier.READONLY in f.modifiers) ACC_FINAL else 0)
            fields.add(
                FieldSpec(
                    accessFlags = flags,
                    name = f.name,
                    descriptor = JvmTypeDescriptor.descriptorOf(f.type),
                    signature = fieldGenericSignatureIfNeeded(f.type),
                    annotations = f.annotations
                )
            )
            if (f.hasExplicitInitializer || f.initialValue != null) {
                instanceFieldInits.add(Triple(f.name, f.type, f.initialValue))
            }
        }

        for (sf in cls.staticFields) {
            val flags = visibilityToAccessFlags(sf.visibility) or ACC_STATIC or
                (if (DynamoModifier.FINAL in sf.modifiers || DynamoModifier.READONLY in sf.modifiers) ACC_FINAL else 0)
            fields.add(
                FieldSpec(
                    accessFlags = flags,
                    name = sf.name,
                    descriptor = JvmTypeDescriptor.descriptorOf(sf.type),
                    signature = fieldGenericSignatureIfNeeded(sf.type),
                    annotations = sf.annotations
                )
            )
            if (sf.hasExplicitInitializer || sf.initialValue != null) {
                clinitInits.add(Triple(sf.name, sf.type, sf.initialValue))
            }
        }

        for ((cName, cVal) in cls.constants) {
            val cType = JvmTypeDescriptor.inferConstantType(cVal)
            val cv = constantValueIfSupported(cVal)
            fields.add(
                FieldSpec(
                    ACC_PUBLIC or ACC_STATIC or ACC_FINAL,
                    cName,
                    JvmTypeDescriptor.descriptorOf(cType),
                    cv
                )
            )
            if (cv == null && cVal != null) {
                clinitInits.add(Triple(cName, cType, cVal))
            }
        }

        val methods = ArrayList<MethodSpec>()
        val bindings = ArrayList<JvmHooksContext.FunctionBinding>()
        val usedMethodNames = HashSet<String>().apply {
            cls.methods.forEach { add(it.name) }
            cls.staticMethods.forEach { add(it.name) }
        }

        if (clinitInits.isNotEmpty()) {
            val clinitEmitter = createEmitter(thisInternal, "<clinit>", "()V", true, cp, moduleContext, dexCompatible)
            for ((name, type, value) in clinitInits) {
                clinitEmitter.emitConstantValue(value, type)
                clinitEmitter.emitPutStatic(thisInternal, name, JvmTypeDescriptor.descriptorOf(type))
            }
            clinitEmitter.emitOp(0xB1)
            methods.add(MethodSpec(ACC_STATIC, "<clinit>", "()V", clinitEmitter.buildCodeAttributeBytes()))
        }

        if (!isIface && cls.constructors.isEmpty()) {
            val ctorEmitter = createEmitter(thisInternal, "<init>", "()V", false, cp, moduleContext, dexCompatible)
            ctorEmitter.emitAload(0)
            ctorEmitter.emitInvokeSpecial(superInternal, "<init>", "()V")
            for ((name, type, value) in instanceFieldInits) {
                ctorEmitter.emitAload(0)
                ctorEmitter.emitConstantValue(value, type)
                ctorEmitter.emitPutField(thisInternal, name, JvmTypeDescriptor.descriptorOf(type))
            }
            ctorEmitter.emitOp(0xB1)
            methods.add(MethodSpec(ACC_PUBLIC, "<init>", "()V", ctorEmitter.buildCodeAttributeBytes()))
        } else if (!isIface) {
            for (ctor in cls.constructors) {
                val ctorDesc = JvmTypeDescriptor.methodDescriptor(ctor.function.params.map { it.type }, DynamoType.Void)
                val ctorFlags = visibilityToAccessFlags(ctor.visibility)
                val emitter = createEmitter(thisInternal, "<init>", ctorDesc, false, cp, moduleContext, dexCompatible)
                if (ctor.function.blocks.isEmpty()) {
                    emitter.emitAload(0)
                    val superParams = ctor.function.params.take(ctor.superArgCount)
                    val superDesc = JvmTypeDescriptor.methodDescriptor(superParams.map { it.type }, DynamoType.Void)
                    for (i in superParams.indices) {
                        var slot = 1
                        for (j in 0 until i) slot += JvmTypeDescriptor.slotSize(superParams[j].type)
                        when (superParams[i].type) {
                            DynamoType.Bool,
                            DynamoType.I8,
                            DynamoType.U8,
                            DynamoType.I16,
                            DynamoType.I32 -> emitter.emitIload(slot)
                            DynamoType.I64 -> emitter.emitLload(slot)
                            DynamoType.F32 -> emitter.emitFload(slot)
                            DynamoType.F64 -> emitter.emitDload(slot)
                            else -> emitter.emitAload(slot)
                        }
                    }
                    emitter.emitInvokeSpecial(superInternal, "<init>", superDesc)
                    for ((name, type, value) in instanceFieldInits) {
                        emitter.emitAload(0)
                        emitter.emitConstantValue(value, type)
                        emitter.emitPutField(thisInternal, name, JvmTypeDescriptor.descriptorOf(type))
                    }
                    emitter.emitOp(0xB1)
                } else {
                    emitter.emitFunctionBody(
                        fn = ctor.function,
                        moduleContext = moduleContext,
                        constructorSuperClassInternal = superInternal,
                        constructorSuperArgCount = ctor.superArgCount,
                        constructorFieldInits = instanceFieldInits,
                        hasCapturesParam = false,
                        isConstructor = true
                    )
                }
                methods.add(
                    MethodSpec(
                        accessFlags = ctorFlags,
                        name = "<init>",
                        descriptor = ctorDesc,
                        codeAttributeBytes = emitter.buildCodeAttributeBytes(),
                        signature = methodGenericSignatureIfNeeded(ctor.function, overrideReturnType = DynamoType.Void),
                        methodParameters = buildMethodParameterSpecs(ctor.function, hasCapturesParam = false),
                        annotations = ctor.annotations + ctor.function.annotations,
                        parameterAnnotations = buildParamAnnotations(ctor.function, hasCapturesParam = false)
                    )
                )
                emitNestedFunctions(
                    parent = ctor.function,
                    ownerInternal = thisInternal,
                    ownerBinary = thisBinary,
                    cp = cp,
                    compileContext = moduleContext,
                    dexCompatible = dexCompatible,
                    outMethods = methods,
                    outBindings = bindings,
                    usedMethodNames = usedMethodNames
                )
            }
        }

        for (m in cls.methods) {
            val isAbstract = isIface || DynamoModifier.ABSTRACT in m.modifiers || m.function.blocks.isEmpty()
            val flags = visibilityToAccessFlags(m.visibility) or
                (if (DynamoModifier.FINAL in m.modifiers) ACC_FINAL else 0) or
                (if (isAbstract) ACC_ABSTRACT else 0)
            val desc = JvmTypeDescriptor.methodDescriptor(m.function.params.map { it.type }, m.function.returnType)
            if (isAbstract) {
                methods.add(
                    MethodSpec(
                        accessFlags = flags,
                        name = m.name,
                        descriptor = desc,
                        codeAttributeBytes = null,
                        signature = methodGenericSignatureIfNeeded(m.function),
                        methodParameters = buildMethodParameterSpecs(m.function, hasCapturesParam = false),
                        annotations = m.annotations + m.function.annotations,
                        parameterAnnotations = buildParamAnnotations(m.function, hasCapturesParam = false)
                    )
                )
            } else {
                val binding = JvmHooksContext.FunctionBinding(
                    declaration = m.function,
                    ownerBinaryName = thisBinary,
                    jvmMethodName = m.name,
                    descriptor = desc,
                    isStatic = false,
                    icSlots = m.function.icSlotNames.map { DynamoPolymorphicIC(it) }
                )
                bindings.add(binding)
                emitFunctionMethods(
                    fn = m.function,
                    ownerInternal = thisInternal,
                    ownerBinary = thisBinary,
                    jvmMethodName = m.name,
                    accessFlags = flags,
                    isStatic = false,
                    hasCapturesParam = false,
                    cp = cp,
                    compileContext = moduleContext,
                    dexCompatible = dexCompatible,
                    outMethods = methods,
                    outNestedBindings = bindings,
                    usedMethodNames = usedMethodNames,
                    extraAnnotations = m.annotations
                )
            }
        }

        for (sm in cls.staticMethods) {
            val flags = visibilityToAccessFlags(sm.visibility) or ACC_STATIC or
                (if (DynamoModifier.FINAL in sm.modifiers) ACC_FINAL else 0)
            val desc = JvmTypeDescriptor.methodDescriptor(sm.function.params.map { it.type }, sm.function.returnType)
            val binding = JvmHooksContext.FunctionBinding(
                declaration = sm.function,
                ownerBinaryName = thisBinary,
                jvmMethodName = sm.name,
                descriptor = desc,
                isStatic = true,
                icSlots = sm.function.icSlotNames.map { DynamoPolymorphicIC(it) }
            )
            bindings.add(binding)
            emitFunctionMethods(
                fn = sm.function,
                ownerInternal = thisInternal,
                ownerBinary = thisBinary,
                jvmMethodName = sm.name,
                accessFlags = flags,
                isStatic = true,
                hasCapturesParam = false,
                cp = cp,
                compileContext = moduleContext,
                dexCompatible = dexCompatible,
                outMethods = methods,
                outNestedBindings = bindings,
                usedMethodNames = usedMethodNames,
                extraAnnotations = sm.annotations
            )
        }

        val shapePlan = if (!isIface && !isEnumMod && !isAbstractMod && !hasCollidingShapeMethods(cls)) {
            buildShapeSynthesisPlan(cls, thisInternal, superInternal, ifaceInternals, moduleContext)
        } else {
            null
        }
        if (shapePlan != null && shapePlan.addShapeInterface) {
            ifaceInternals.add(DYNAMO_SHAPE_OBJECT_INTERNAL)
        }
        if (shapePlan != null) {
            emitShapeObjectMethods(
                thisInternal = thisInternal,
                superInternal = superInternal,
                plan = shapePlan,
                cp = cp,
                moduleContext = moduleContext,
                dexCompatible = dexCompatible,
                outMethods = methods
            )
        }

        val classSig = if (cls.typeParameters.isNotEmpty()) {
            JvmTypeDescriptor.classGenericSignature(cls.typeParameters, superInternal, ifaceInternals)
        } else null

        val bytes = assembleClassFile(
            constantPool = cp,
            accessFlags = classFlags,
            thisInternalName = thisInternal,
            superInternalName = superInternal,
            interfaces = ifaceInternals,
            fields = fields,
            methods = methods,
            sourceFile = sourceFile,
            signature = classSig,
            annotations = cls.annotations
        )
        return bytes to bindings
    }

    @JvmOverloads
    internal fun writeEnum(
        en: DynamoEnumDecl,
        moduleContext: JvmMethodCodeEmitter.ModuleCompileContext = JvmMethodCodeEmitter.ModuleCompileContext(),
        sourceFile: String = en.sourceSpan?.file ?: "<unknown>",
        dexCompatible: Boolean = false
    ): ByteArray = writeEnumWithBindings(en, moduleContext, sourceFile, dexCompatible).first

    private fun writeEnumWithBindings(
        en: DynamoEnumDecl,
        moduleContext: JvmMethodCodeEmitter.ModuleCompileContext,
        sourceFile: String,
        dexCompatible: Boolean
    ): Pair<ByteArray, List<JvmHooksContext.FunctionBinding>> {
        val cp = JvmConstantPoolBuilder()
        val thisBinary = en.qualifiedName
        val thisInternal = JvmTypeDescriptor.toInternalName(thisBinary)
        val selfDesc = "L$thisInternal;"
        val valuesArrDesc = "[$selfDesc"
        val ifaceInternals = en.interfaces.map { JvmTypeDescriptor.toInternalName(it) }

        val inferredBackingType: DynamoType? = en.backingType ?: en.entries.firstNotNullOfOrNull { entry ->
            entry.backingValue?.let { JvmTypeDescriptor.inferConstantType(it) }
        }

        val fields = ArrayList<FieldSpec>()
        for (entry in en.entries) {
            fields.add(FieldSpec(ACC_PUBLIC or ACC_STATIC or ACC_FINAL or ACC_ENUM, entry.name, selfDesc))
        }
        fields.add(FieldSpec(ACC_PRIVATE or ACC_STATIC or ACC_FINAL or ACC_SYNTHETIC, "\$VALUES", valuesArrDesc))

        if (inferredBackingType != null) {
            fields.add(
                FieldSpec(
                    accessFlags = ACC_PUBLIC or ACC_FINAL,
                    name = "value",
                    descriptor = JvmTypeDescriptor.descriptorOf(inferredBackingType),
                    signature = fieldGenericSignatureIfNeeded(inferredBackingType)
                )
            )
        }

        val clinitConstants = ArrayList<Triple<String, DynamoType, Any?>>()
        for ((cName, cVal) in en.constants) {
            val cType = JvmTypeDescriptor.inferConstantType(cVal)
            val cv = constantValueIfSupported(cVal)
            fields.add(FieldSpec(ACC_PUBLIC or ACC_STATIC or ACC_FINAL, cName, JvmTypeDescriptor.descriptorOf(cType), cv))
            if (cv == null && cVal != null) {
                clinitConstants.add(Triple(cName, cType, cVal))
            }
        }

        val methods = ArrayList<MethodSpec>()
        val bindings = ArrayList<JvmHooksContext.FunctionBinding>()
        val usedMethodNames = HashSet<String>().apply {
            add("values")
            add("valueOf")
            en.methods.forEach { add(it.name) }
            en.staticMethods.forEach { add(it.name) }
        }

        val ctorDesc = if (inferredBackingType != null) {
            "(Ljava/lang/String;I${JvmTypeDescriptor.descriptorOf(inferredBackingType)})V"
        } else {
            "(Ljava/lang/String;I)V"
        }
        val ctorEmitter = createEmitter(thisInternal, "<init>", ctorDesc, false, cp, moduleContext, dexCompatible)
        ctorEmitter.emitAload(0)
        ctorEmitter.emitAload(1)
        ctorEmitter.emitIload(2)
        ctorEmitter.emitInvokeSpecial("java/lang/Enum", "<init>", "(Ljava/lang/String;I)V")
        if (inferredBackingType != null) {
            ctorEmitter.emitAload(0)
            when (inferredBackingType) {
                DynamoType.Bool,
                DynamoType.I8,
                DynamoType.U8,
                DynamoType.I16,
                DynamoType.I32 -> ctorEmitter.emitIload(3)
                DynamoType.I64 -> ctorEmitter.emitLload(3)
                DynamoType.F32 -> ctorEmitter.emitFload(3)
                DynamoType.F64 -> ctorEmitter.emitDload(3)
                else -> ctorEmitter.emitAload(3)
            }
            ctorEmitter.emitPutField(thisInternal, "value", JvmTypeDescriptor.descriptorOf(inferredBackingType))
        }
        ctorEmitter.emitOp(0xB1)
        methods.add(MethodSpec(ACC_PRIVATE, "<init>", ctorDesc, ctorEmitter.buildCodeAttributeBytes()))

        val clinitEmitter = createEmitter(thisInternal, "<clinit>", "()V", true, cp, moduleContext, dexCompatible)
        for ((ordinal, entry) in en.entries.withIndex()) {
            clinitEmitter.emitNew(thisInternal)
            clinitEmitter.emitOp(0x59) // dup
            clinitEmitter.emitLdcString(entry.name)
            clinitEmitter.emitIconst(ordinal)
            if (inferredBackingType != null) {
                clinitEmitter.emitConstantValue(entry.backingValue, inferredBackingType)
            }
            clinitEmitter.emitInvokeSpecial(thisInternal, "<init>", ctorDesc)
            clinitEmitter.emitPutStatic(thisInternal, entry.name, selfDesc)
        }
        clinitEmitter.emitIconst(en.entries.size)
        clinitEmitter.emitAnewarray(thisInternal)
        for ((ordinal, entry) in en.entries.withIndex()) {
            clinitEmitter.emitOp(0x59) // dup
            clinitEmitter.emitIconst(ordinal)
            clinitEmitter.emitGetStatic(thisInternal, entry.name, selfDesc)
            clinitEmitter.emitOp(0x53) // aastore
        }
        clinitEmitter.emitPutStatic(thisInternal, "\$VALUES", valuesArrDesc)
        for ((cName, cType, cVal) in clinitConstants) {
            clinitEmitter.emitConstantValue(cVal, cType)
            clinitEmitter.emitPutStatic(thisInternal, cName, JvmTypeDescriptor.descriptorOf(cType))
        }
        clinitEmitter.emitOp(0xB1)
        methods.add(MethodSpec(ACC_STATIC, "<clinit>", "()V", clinitEmitter.buildCodeAttributeBytes()))

        val valuesDesc = "()$valuesArrDesc"
        val valuesEmitter = createEmitter(thisInternal, "values", valuesDesc, true, cp, moduleContext, dexCompatible)
        valuesEmitter.emitGetStatic(thisInternal, "\$VALUES", valuesArrDesc)
        valuesEmitter.emitInvokeVirtual(valuesArrDesc, "clone", "()Ljava/lang/Object;")
        valuesEmitter.emitCheckcast(valuesArrDesc)
        valuesEmitter.emitOp(0xB0)
        methods.add(MethodSpec(ACC_PUBLIC or ACC_STATIC, "values", valuesDesc, valuesEmitter.buildCodeAttributeBytes()))

        val valueOfDesc = "(Ljava/lang/String;)$selfDesc"
        val valueOfEmitter = createEmitter(thisInternal, "valueOf", valueOfDesc, true, cp, moduleContext, dexCompatible)
        valueOfEmitter.emitLdcClass(thisInternal)
        valueOfEmitter.emitAload(0)
        valueOfEmitter.emitInvokeStatic(
            "java/lang/Enum",
            "valueOf",
            "(Ljava/lang/Class;Ljava/lang/String;)Ljava/lang/Enum;"
        )
        valueOfEmitter.emitCheckcast(thisInternal)
        valueOfEmitter.emitOp(0xB0)
        methods.add(
            MethodSpec(
                ACC_PUBLIC or ACC_STATIC,
                "valueOf",
                valueOfDesc,
                valueOfEmitter.buildCodeAttributeBytes(),
                methodParameters = listOf(MethodParameterSpec("name"))
            )
        )

        if (inferredBackingType != null && en.methods.none { it.name == "getValue" && it.function.params.isEmpty() }) {
            val getterDesc = "()${JvmTypeDescriptor.descriptorOf(inferredBackingType)}"
            val getterEmitter = createEmitter(thisInternal, "getValue", getterDesc, false, cp, moduleContext, dexCompatible)
            getterEmitter.emitAload(0)
            getterEmitter.emitGetField(thisInternal, "value", JvmTypeDescriptor.descriptorOf(inferredBackingType))
            getterEmitter.emitReturnForType(inferredBackingType)
            methods.add(MethodSpec(ACC_PUBLIC, "getValue", getterDesc, getterEmitter.buildCodeAttributeBytes()))
        }

        for (m in en.methods) {
            val desc = JvmTypeDescriptor.methodDescriptor(m.function.params.map { it.type }, m.function.returnType)
            val flags = visibilityToAccessFlags(m.visibility)
            bindings.add(
                JvmHooksContext.FunctionBinding(
                    declaration = m.function,
                    ownerBinaryName = thisBinary,
                    jvmMethodName = m.name,
                    descriptor = desc,
                    isStatic = false,
                    icSlots = m.function.icSlotNames.map { DynamoPolymorphicIC(it) }
                )
            )
            emitFunctionMethods(
                fn = m.function,
                ownerInternal = thisInternal,
                ownerBinary = thisBinary,
                jvmMethodName = m.name,
                accessFlags = flags,
                isStatic = false,
                hasCapturesParam = false,
                cp = cp,
                compileContext = moduleContext,
                dexCompatible = dexCompatible,
                outMethods = methods,
                outNestedBindings = bindings,
                usedMethodNames = usedMethodNames,
                extraAnnotations = m.annotations
            )
        }

        for (sm in en.staticMethods) {
            val desc = JvmTypeDescriptor.methodDescriptor(sm.function.params.map { it.type }, sm.function.returnType)
            val flags = visibilityToAccessFlags(sm.visibility) or ACC_STATIC
            bindings.add(
                JvmHooksContext.FunctionBinding(
                    declaration = sm.function,
                    ownerBinaryName = thisBinary,
                    jvmMethodName = sm.name,
                    descriptor = desc,
                    isStatic = true,
                    icSlots = sm.function.icSlotNames.map { DynamoPolymorphicIC(it) }
                )
            )
            emitFunctionMethods(
                fn = sm.function,
                ownerInternal = thisInternal,
                ownerBinary = thisBinary,
                jvmMethodName = sm.name,
                accessFlags = flags,
                isStatic = true,
                hasCapturesParam = false,
                cp = cp,
                compileContext = moduleContext,
                dexCompatible = dexCompatible,
                outMethods = methods,
                outNestedBindings = bindings,
                usedMethodNames = usedMethodNames,
                extraAnnotations = sm.annotations
            )
        }

        val bytes = assembleClassFile(
            constantPool = cp,
            accessFlags = ACC_PUBLIC or ACC_FINAL or ACC_SUPER or ACC_ENUM,
            thisInternalName = thisInternal,
            superInternalName = "java/lang/Enum",
            interfaces = ifaceInternals,
            fields = fields,
            methods = methods,
            sourceFile = sourceFile,
            annotations = en.annotations
        )
        return bytes to bindings
    }

    @JvmOverloads
    fun assembleClassFile(
        constantPool: JvmConstantPoolBuilder,
        accessFlags: Int,
        thisInternalName: String,
        superInternalName: String,
        interfaces: List<String>,
        fields: List<FieldSpec>,
        methods: List<MethodSpec>,
        sourceFile: String? = null,
        signature: String? = null,
        annotations: List<DynamoAnnotation> = emptyList()
    ): ByteArray {
        val thisClassIdx = constantPool.addClass(thisInternalName)
        val superClassIdx = constantPool.addClass(superInternalName)
        val ifaceIndices = interfaces.map { constantPool.addClass(it) }

        val fieldsBaos = ByteArrayOutputStream()
        val fieldsOut = DataOutputStream(fieldsBaos)
        fieldsOut.writeShort(fields.size)
        for (f in fields) {
            fieldsOut.writeShort(f.accessFlags)
            fieldsOut.writeShort(constantPool.addUtf8(f.name))
            fieldsOut.writeShort(constantPool.addUtf8(f.descriptor))
            val fieldAttrs = ArrayList<Pair<Int, ByteArray>>()
            val cv = f.constantValue
            if (cv != null) {
                val cvBaos = ByteArrayOutputStream()
                val cvOut = DataOutputStream(cvBaos)
                val cpIdx = when (cv) {
                    is Boolean -> constantPool.addInteger(if (cv) 1 else 0)
                    is Int -> constantPool.addInteger(cv)
                    is Short -> constantPool.addInteger(cv.toInt())
                    is Byte -> constantPool.addInteger(cv.toInt())
                    is Long -> constantPool.addLong(cv)
                    is Float -> constantPool.addFloat(cv)
                    is Double -> constantPool.addDouble(cv)
                    is String -> constantPool.addString(cv)
                    else -> throw IllegalArgumentException("Unsupported ConstantValue: $cv")
                }
                cvOut.writeShort(cpIdx)
                cvOut.flush()
                fieldAttrs.add(constantPool.addUtf8("ConstantValue") to cvBaos.toByteArray())
            }
            if (!f.signature.isNullOrEmpty()) {
                fieldAttrs.add(constantPool.addUtf8("Signature") to encodeSignatureAttribute(f.signature, constantPool))
            }
            if (f.annotations.isNotEmpty()) {
                fieldAttrs.add(
                    constantPool.addUtf8("RuntimeVisibleAnnotations") to encodeAnnotationsAttribute(f.annotations, constantPool)
                )
            }
            fieldsOut.writeShort(fieldAttrs.size)
            for ((attrNameIdx, attrBytes) in fieldAttrs) {
                fieldsOut.writeShort(attrNameIdx)
                fieldsOut.writeInt(attrBytes.size)
                fieldsOut.write(attrBytes)
            }
        }
        fieldsOut.flush()

        val methodsBaos = ByteArrayOutputStream()
        val methodsOut = DataOutputStream(methodsBaos)
        methodsOut.writeShort(methods.size)
        for (m in methods) {
            methodsOut.writeShort(m.accessFlags)
            methodsOut.writeShort(constantPool.addUtf8(m.name))
            methodsOut.writeShort(constantPool.addUtf8(m.descriptor))
            val methodAttrs = ArrayList<Pair<Int, ByteArray>>()
            if (m.codeAttributeBytes != null) {
                methodAttrs.add(constantPool.addUtf8("Code") to m.codeAttributeBytes)
            }
            if (!m.signature.isNullOrEmpty()) {
                methodAttrs.add(constantPool.addUtf8("Signature") to encodeSignatureAttribute(m.signature, constantPool))
            }
            if (m.methodParameters.isNotEmpty()) {
                val mpBaos = ByteArrayOutputStream()
                val mpOut = DataOutputStream(mpBaos)
                mpOut.writeByte(m.methodParameters.size)
                for (mp in m.methodParameters) {
                    val nameIdx = if (mp.name.isEmpty()) 0 else constantPool.addUtf8(mp.name)
                    mpOut.writeShort(nameIdx)
                    mpOut.writeShort(mp.accessFlags)
                }
                mpOut.flush()
                methodAttrs.add(constantPool.addUtf8("MethodParameters") to mpBaos.toByteArray())
            }
            if (m.annotations.isNotEmpty()) {
                methodAttrs.add(
                    constantPool.addUtf8("RuntimeVisibleAnnotations") to encodeAnnotationsAttribute(m.annotations, constantPool)
                )
            }
            if (m.parameterAnnotations.any { it.isNotEmpty() }) {
                methodAttrs.add(
                    constantPool.addUtf8("RuntimeVisibleParameterAnnotations") to
                        encodeParameterAnnotationsAttribute(m.parameterAnnotations, constantPool)
                )
            }
            methodsOut.writeShort(methodAttrs.size)
            for ((attrNameIdx, attrBytes) in methodAttrs) {
                methodsOut.writeShort(attrNameIdx)
                methodsOut.writeInt(attrBytes.size)
                methodsOut.write(attrBytes)
            }
        }
        methodsOut.flush()

        val classAttrs = ArrayList<Pair<Int, ByteArray>>()
        if (!sourceFile.isNullOrEmpty()) {
            val sfBaos = ByteArrayOutputStream()
            val sfOut = DataOutputStream(sfBaos)
            sfOut.writeShort(constantPool.addUtf8(sourceFile))
            sfOut.flush()
            classAttrs.add(constantPool.addUtf8("SourceFile") to sfBaos.toByteArray())
        }
        if (!signature.isNullOrEmpty()) {
            classAttrs.add(constantPool.addUtf8("Signature") to encodeSignatureAttribute(signature, constantPool))
        }
        if (annotations.isNotEmpty()) {
            classAttrs.add(
                constantPool.addUtf8("RuntimeVisibleAnnotations") to encodeAnnotationsAttribute(annotations, constantPool)
            )
        }
        val bsmEntries = constantPool.bootstrapMethods
        if (bsmEntries.isNotEmpty()) {
            val bsmBaos = ByteArrayOutputStream()
            val bsmOut = DataOutputStream(bsmBaos)
            bsmOut.writeShort(bsmEntries.size)
            for (bsm in bsmEntries) {
                bsmOut.writeShort(bsm.methodHandleIndex)
                bsmOut.writeShort(bsm.argumentIndices.size)
                for (argIdx in bsm.argumentIndices) {
                    bsmOut.writeShort(argIdx)
                }
            }
            bsmOut.flush()
            classAttrs.add(constantPool.addUtf8("BootstrapMethods") to bsmBaos.toByteArray())
        }

        val finalBaos = ByteArrayOutputStream()
        val out = DataOutputStream(finalBaos)
        out.writeInt(0xCAFEBABE.toInt())
        out.writeShort(0) // minor_version
        out.writeShort(55) // major_version (Java 11)
        constantPool.writeTo(out)
        out.writeShort(accessFlags)
        out.writeShort(thisClassIdx)
        out.writeShort(superClassIdx)
        out.writeShort(ifaceIndices.size)
        for (ifaceIdx in ifaceIndices) {
            out.writeShort(ifaceIdx)
        }
        out.write(fieldsBaos.toByteArray())
        out.write(methodsBaos.toByteArray())
        out.writeShort(classAttrs.size)
        for ((attrNameIdx, attrBytes) in classAttrs) {
            out.writeShort(attrNameIdx)
            out.writeInt(attrBytes.size)
            out.write(attrBytes)
        }
        out.flush()
        return finalBaos.toByteArray()
    }

    private fun createEmitter(
        ownerInternal: String,
        methodName: String,
        descriptor: String,
        isStatic: Boolean,
        cp: JvmConstantPoolBuilder,
        moduleContext: JvmMethodCodeEmitter.ModuleCompileContext,
        dexCompatible: Boolean
    ): JvmMethodCodeEmitter = JvmMethodCodeEmitter(
        ownerInternalName = ownerInternal,
        methodName = methodName,
        methodDescriptor = descriptor,
        isStatic = isStatic,
        constantPool = cp,
        dexCompatible = dexCompatible,
        parentClassLoader = moduleContext.parentClassLoader,
        moduleSuperResolver = moduleContext::resolveSuperInternalName,
        requiresLoopHooks = moduleContext.requiresLoopHooks
    )

    private fun emitFunctionMethods(
        fn: DynamoFunctionDecl,
        ownerInternal: String,
        ownerBinary: String,
        jvmMethodName: String,
        accessFlags: Int,
        isStatic: Boolean,
        hasCapturesParam: Boolean,
        cp: JvmConstantPoolBuilder,
        compileContext: JvmMethodCodeEmitter.ModuleCompileContext,
        dexCompatible: Boolean,
        outMethods: MutableList<MethodSpec>,
        outNestedBindings: MutableList<JvmHooksContext.FunctionBinding>,
        usedMethodNames: MutableSet<String>,
        extraAnnotations: List<DynamoAnnotation> = emptyList()
    ) {
        val desc = functionMethodDescriptor(fn, hasCapturesParam)
        val sig = methodGenericSignatureIfNeeded(fn, hasCapturesParam = hasCapturesParam)
        val methodParams = buildMethodParameterSpecs(fn, hasCapturesParam)
        val combinedAnns = extraAnnotations + fn.annotations
        val paramAnns = buildParamAnnotations(fn, hasCapturesParam)
        val hasYield = fn.isGenerator || fn.blocks.any { b -> b.instructions.any { it.opcode == DynamoOpcode.YIELD } }
        if (hasYield) {
            val stepName = uniqueMethodName("${jvmMethodName}\$step", usedMethodNames)
            val wrapperEmitter = createEmitter(ownerInternal, jvmMethodName, desc, isStatic, cp, compileContext, dexCompatible)
            wrapperEmitter.emitGeneratorWrapperAndStep(fn, stepName, hasCapturesParam)
            outMethods.add(
                MethodSpec(
                    accessFlags = accessFlags,
                    name = jvmMethodName,
                    descriptor = desc,
                    codeAttributeBytes = wrapperEmitter.buildCodeAttributeBytes(),
                    signature = sig,
                    methodParameters = methodParams,
                    annotations = combinedAnns,
                    parameterAnnotations = paramAnns
                )
            )

            val stepDesc = "([Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;"
            val stepEmitter = createEmitter(ownerInternal, stepName, stepDesc, true, cp, compileContext, dexCompatible)
            stepEmitter.emitGeneratorStepBody(fn, compileContext)
            outMethods.add(MethodSpec(ACC_PUBLIC or ACC_STATIC, stepName, stepDesc, stepEmitter.buildCodeAttributeBytes()))
        } else {
            val emitter = createEmitter(ownerInternal, jvmMethodName, desc, isStatic, cp, compileContext, dexCompatible)
            emitter.emitFunctionBody(fn, compileContext, hasCapturesParam = hasCapturesParam)
            outMethods.add(
                MethodSpec(
                    accessFlags = accessFlags,
                    name = jvmMethodName,
                    descriptor = desc,
                    codeAttributeBytes = emitter.buildCodeAttributeBytes(),
                    signature = sig,
                    methodParameters = methodParams,
                    annotations = combinedAnns,
                    parameterAnnotations = paramAnns
                )
            )
        }

        emitNestedFunctions(
            parent = fn,
            ownerInternal = ownerInternal,
            ownerBinary = ownerBinary,
            cp = cp,
            compileContext = compileContext,
            dexCompatible = dexCompatible,
            outMethods = outMethods,
            outBindings = outNestedBindings,
            usedMethodNames = usedMethodNames
        )
    }

    private fun emitNestedFunctions(
        parent: DynamoFunctionDecl,
        ownerInternal: String,
        ownerBinary: String,
        cp: JvmConstantPoolBuilder,
        compileContext: JvmMethodCodeEmitter.ModuleCompileContext,
        dexCompatible: Boolean,
        outMethods: MutableList<MethodSpec>,
        outBindings: MutableList<JvmHooksContext.FunctionBinding>,
        usedMethodNames: MutableSet<String>
    ) {
        for (nested in parent.nestedFunctions) {
            val methodName = uniqueMethodName("__closure_${sanitizeIdentifier(nested.id)}", usedMethodNames)
            val hasCaptures = nested.captureNames.isNotEmpty()
            val desc = functionMethodDescriptor(nested, hasCaptures)
            outBindings.add(
                JvmHooksContext.FunctionBinding(
                    declaration = nested,
                    ownerBinaryName = ownerBinary,
                    jvmMethodName = methodName,
                    descriptor = desc,
                    isStatic = true,
                    icSlots = nested.icSlotNames.map { DynamoPolymorphicIC(it) },
                    hasCapturesParam = hasCaptures
                )
            )
            emitFunctionMethods(
                fn = nested,
                ownerInternal = ownerInternal,
                ownerBinary = ownerBinary,
                jvmMethodName = methodName,
                accessFlags = ACC_PUBLIC or ACC_STATIC,
                isStatic = true,
                hasCapturesParam = hasCaptures,
                cp = cp,
                compileContext = compileContext,
                dexCompatible = dexCompatible,
                outMethods = outMethods,
                outNestedBindings = outBindings,
                usedMethodNames = usedMethodNames
            )
        }
    }

    private fun collectModuleDecls(module: DynamoModule): CollectedModuleDecls {
        val interfaces = ArrayList<DynamoInterfaceDecl>()
        val classes = ArrayList<DynamoClassDecl>()
        val enums = ArrayList<DynamoEnumDecl>()
        val namespaceHolders = ArrayList<CollectedNamespaceHolder>()

        fun normalizePkg(rawNs: String): String =
            rawNs.replace('\\', '.').replace("::", ".").replace('/', '.').trim('.')

        fun collectClassWithNested(cls: DynamoClassDecl, fallbackPkg: String) {
            val resolvedCls = if (cls.packageName.isEmpty() && fallbackPkg.isNotEmpty()) {
                cls.copy(packageName = fallbackPkg)
            } else {
                cls
            }
            classes.add(resolvedCls)
            for (nested in resolvedCls.nestedClasses) {
                val nestedPkg = nested.packageName.ifEmpty { resolvedCls.packageName }
                val nestedName = if (nested.packageName.isEmpty()) "${resolvedCls.name}$${nested.name}" else nested.name
                collectClassWithNested(nested.copy(name = nestedName, packageName = nestedPkg), nestedPkg)
            }
        }

        fun visitNamespace(ns: DynamoNamespaceDecl, parentPkg: String) {
            val nsRaw = ns.canonicalName.ifEmpty { ns.name }
            val nsPkg = normalizePkg(nsRaw).ifEmpty { parentPkg }
            for (iface in ns.interfaces) {
                interfaces.add(if (iface.packageName.isEmpty() && nsPkg.isNotEmpty()) iface.copy(packageName = nsPkg) else iface)
            }
            for (cls in ns.classes) {
                collectClassWithNested(cls, nsPkg)
            }
            for (en in ns.enums) {
                enums.add(if (en.packageName.isEmpty() && nsPkg.isNotEmpty()) en.copy(packageName = nsPkg) else en)
            }
            if (ns.functions.isNotEmpty() || ns.constants.isNotEmpty()) {
                val sanitizedNs = sanitizeIdentifier(ns.name).ifEmpty { "Namespace" }
                val holderName = if (nsPkg.isEmpty()) "${sanitizedNs}\$Namespace" else "$nsPkg.${sanitizedNs}\$Namespace"
                namespaceHolders.add(
                    CollectedNamespaceHolder(
                        holderBinaryName = holderName,
                        sourceFile = ns.sourceSpan?.file ?: module.sourceFile,
                        functions = ns.functions,
                        constants = ns.constants
                    )
                )
            }
            for (sub in ns.namespaces) {
                visitNamespace(sub, nsPkg)
            }
        }

        interfaces.addAll(module.interfaces)
        for (cls in module.classes) {
            collectClassWithNested(cls, module.packageName)
        }
        enums.addAll(module.enums)
        for (ns in module.namespaces) {
            visitNamespace(ns, module.packageName)
        }

        return CollectedModuleDecls(interfaces, classes, enums, namespaceHolders)
    }

    private fun buildModuleCompileContext(
        collected: CollectedModuleDecls,
        parentClassLoader: ClassLoader?,
        requiresLoopHooks: Boolean
    ): JvmMethodCodeEmitter.ModuleCompileContext {
        val classesByName = HashMap<String, DynamoClassDecl>()
        val interfacesByName = HashMap<String, DynamoInterfaceDecl>()
        val enumsByName = HashMap<String, DynamoEnumDecl>()
        val knownInternalNames = HashSet<String>()

        for (cls in collected.classes) {
            val internal = JvmTypeDescriptor.toInternalName(cls.qualifiedName)
            classesByName[cls.qualifiedName] = cls
            classesByName.putIfAbsent(cls.name, cls)
            classesByName[internal] = cls
            knownInternalNames.add(internal)
        }
        for (iface in collected.interfaces) {
            val internal = JvmTypeDescriptor.toInternalName(iface.qualifiedName)
            interfacesByName[iface.qualifiedName] = iface
            interfacesByName.putIfAbsent(iface.name, iface)
            interfacesByName[internal] = iface
            knownInternalNames.add(internal)
        }
        for (en in collected.enums) {
            val internal = JvmTypeDescriptor.toInternalName(en.qualifiedName)
            enumsByName[en.qualifiedName] = en
            enumsByName.putIfAbsent(en.name, en)
            enumsByName[internal] = en
            knownInternalNames.add(internal)
        }

        return JvmMethodCodeEmitter.ModuleCompileContext(
            classesByName = classesByName,
            interfacesByName = interfacesByName,
            enumsByName = enumsByName,
            functionsByIdOrName = emptyMap(),
            knownInternalNames = knownInternalNames,
            parentClassLoader = parentClassLoader,
            requiresLoopHooks = requiresLoopHooks
        )
    }

    private data class ShapeFieldSpec(
        val slotIndex: Int,
        val name: String,
        val ownerInternal: String,
        val descriptor: String,
        val dynamoType: DynamoType?,
        val isFinal: Boolean,
        val viaSuperDelegation: Boolean
    )

    private data class ShapeSynthesisPlan(
        val shapeId: Int,
        val addShapeInterface: Boolean,
        val fields: List<ShapeFieldSpec>
    )

    private fun hasCollidingShapeMethods(cls: DynamoClassDecl): Boolean =
        cls.methods.any { m ->
            (m.name == "getDynamoShapeId" && m.function.params.isEmpty()) ||
                (m.name == "resolveDynamoSlot" && m.function.params.size == 1) ||
                (m.name == "readDynamoSlot" && m.function.params.size == 1) ||
                (m.name == "writeDynamoSlot" && m.function.params.size == 2) ||
                (m.name == "__dynamoFieldNames" && m.function.params.isEmpty())
        } || cls.staticMethods.any { it.name in DYNAMO_SHAPE_METHOD_NAMES }

    private fun willModuleClassImplementShape(
        cls: DynamoClassDecl,
        moduleContext: JvmMethodCodeEmitter.ModuleCompileContext,
        visited: MutableSet<String> = HashSet()
    ): Boolean {
        if (DynamoModifier.INTERFACE in cls.modifiers ||
            DynamoModifier.ENUM in cls.modifiers ||
            DynamoModifier.ABSTRACT in cls.modifiers ||
            hasCollidingShapeMethods(cls)
        ) {
            return false
        }
        val sup = cls.superClass ?: return true
        if (!visited.add(cls.qualifiedName)) return false
        val supDecl = resolveModuleClass(sup, moduleContext)
        if (supDecl != null) return true
        val supInternal = JvmTypeDescriptor.toInternalName(sup)
        if (supInternal == JvmTypeDescriptor.OBJECT_INTERNAL) return true
        val extClass = loadClasspathClassOrNull(supInternal, moduleContext.parentClassLoader)
        return extClass == null || !DynamoShapeObject::class.java.isAssignableFrom(extClass)
    }

    private fun resolveModuleClass(
        rawName: String,
        moduleContext: JvmMethodCodeEmitter.ModuleCompileContext
    ): DynamoClassDecl? =
        moduleContext.classesByName[rawName]
            ?: moduleContext.classesByName[JvmTypeDescriptor.toInternalName(rawName)]
            ?: moduleContext.classesByName[JvmTypeDescriptor.toBinaryName(rawName)]

    private fun loadClasspathClassOrNull(internalName: String, customParent: ClassLoader?): Class<*>? {
        val binaryName = JvmTypeDescriptor.toBinaryName(internalName)
        if (customParent != null) {
            try {
                return Class.forName(binaryName, false, customParent)
            } catch (_: ClassNotFoundException) {
                // Fall back to writer classloader.
            } catch (_: LinkageError) {
                // Fall back to writer classloader.
            }
        }
        return try {
            Class.forName(binaryName, false, JvmClassFileWriter::class.java.classLoader)
        } catch (_: ClassNotFoundException) {
            null
        } catch (_: LinkageError) {
            null
        }
    }

    private fun interfaceExtendsShapeObject(
        ifaceInternal: String,
        moduleContext: JvmMethodCodeEmitter.ModuleCompileContext,
        visited: MutableSet<String> = HashSet()
    ): Boolean {
        if (!visited.add(ifaceInternal)) return false
        if (ifaceInternal == DYNAMO_SHAPE_OBJECT_INTERNAL) return true
        val ifaceDecl = moduleContext.interfacesByName[ifaceInternal]
            ?: moduleContext.interfacesByName[JvmTypeDescriptor.toBinaryName(ifaceInternal)]
        if (ifaceDecl != null) {
            return ifaceDecl.superInterfaces.any {
                interfaceExtendsShapeObject(JvmTypeDescriptor.toInternalName(it), moduleContext, visited)
            }
        }
        val ext = loadClasspathClassOrNull(ifaceInternal, moduleContext.parentClassLoader)
        return ext != null && DynamoShapeObject::class.java.isAssignableFrom(ext)
    }

    private fun buildShapeSynthesisPlan(
        cls: DynamoClassDecl,
        thisInternal: String,
        superInternal: String,
        ifaceInternals: List<String>,
        moduleContext: JvmMethodCodeEmitter.ModuleCompileContext
    ): ShapeSynthesisPlan? {
        val moduleAncestors = ArrayList<DynamoClassDecl>()
        val visited = HashSet<String>()
        var curDecl: DynamoClassDecl? = cls
        var externalRootInternal: String? = null
        while (curDecl != null) {
            val qName = curDecl.qualifiedName
            if (!visited.add(qName)) break
            moduleAncestors.add(curDecl)
            val sup = curDecl.superClass ?: break
            val nextDecl = resolveModuleClass(sup, moduleContext)
            if (nextDecl != null) {
                curDecl = nextDecl
            } else {
                externalRootInternal = JvmTypeDescriptor.toInternalName(
                    moduleContext.classesByName[sup]?.qualifiedName ?: sup
                )
                break
            }
        }
        moduleAncestors.reverse()

        // Check external superclass chain (beyond module-declared classes)
        val externalAncestors = ArrayList<Class<*>>()
        if (externalRootInternal != null && externalRootInternal != JvmTypeDescriptor.OBJECT_INTERNAL) {
            var extCls = loadClasspathClassOrNull(externalRootInternal, moduleContext.parentClassLoader)
            if (extCls != null && DynamoShapeObject::class.java.isAssignableFrom(extCls)) {
                return null
            }
            while (extCls != null && extCls != Any::class.java) {
                if (DynamoShapeObject::class.java.isAssignableFrom(extCls)) {
                    return null
                }
                externalAncestors.add(extCls)
                extCls = extCls.superclass
            }
            externalAncestors.reverse()
        }

        val ancestorModuleImplementsShape = moduleAncestors.dropLast(1).any {
            willModuleClassImplementShape(it, moduleContext)
        }
        val alreadyInheritsInterface = ancestorModuleImplementsShape ||
            ifaceInternals.any { interfaceExtendsShapeObject(it, moduleContext) } ||
            moduleAncestors.dropLast(1).any { anc ->
                anc.interfaces.any { interfaceExtendsShapeObject(JvmTypeDescriptor.toInternalName(it), moduleContext) }
            }

        val shapeFields = ArrayList<ShapeFieldSpec>()
        val thisPackage = thisInternal.substringBeforeLast('/', "")
        for (extCls in externalAncestors) {
            val extInternal = JvmTypeDescriptor.toInternalName(extCls.name)
            val extPackage = extInternal.substringBeforeLast('/', "")
            for (f in extCls.declaredFields) {
                if (Modifier.isStatic(f.modifiers)) continue
                val accessible = Modifier.isPublic(f.modifiers) ||
                    Modifier.isProtected(f.modifiers) ||
                    (!Modifier.isPrivate(f.modifiers) && extPackage == thisPackage)
                if (!accessible) continue
                shapeFields.add(
                    ShapeFieldSpec(
                        slotIndex = shapeFields.size,
                        name = f.name,
                        ownerInternal = extInternal,
                        descriptor = jvmDescriptorForJavaClass(f.type),
                        dynamoType = null,
                        isFinal = Modifier.isFinal(f.modifiers),
                        viaSuperDelegation = false
                    )
                )
            }
        }

        for (anc in moduleAncestors) {
            val ancInternal = JvmTypeDescriptor.toInternalName(anc.qualifiedName)
            val isSelf = anc === cls
            val ancHasShape = !isSelf && willModuleClassImplementShape(anc, moduleContext)
            for (f in anc.fields) {
                val isPrivateSuper = !isSelf && f.visibility == DynamoVisibility.PRIVATE
                if (isPrivateSuper && !ancHasShape) {
                    continue
                }
                shapeFields.add(
                    ShapeFieldSpec(
                        slotIndex = shapeFields.size,
                        name = f.name,
                        ownerInternal = ancInternal,
                        descriptor = JvmTypeDescriptor.descriptorOf(f.type),
                        dynamoType = f.type,
                        isFinal = DynamoModifier.FINAL in f.modifiers || DynamoModifier.READONLY in f.modifiers,
                        viaSuperDelegation = isPrivateSuper
                    )
                )
            }
        }

        val shapeId = computeDeterministicShapeId(thisInternal, shapeFields)
        return ShapeSynthesisPlan(
            shapeId = shapeId,
            addShapeInterface = !alreadyInheritsInterface,
            fields = shapeFields
        )
    }

    private fun computeDeterministicShapeId(
        thisInternal: String,
        fields: List<ShapeFieldSpec>
    ): Int {
        var h = 0x811C9DC5.toInt()
        fun mix(text: String) {
            for (ch in text) {
                h = (h xor ch.code) * 0x01000193
            }
            h = (h xor 0xFF) * 0x01000193
        }
        mix(thisInternal)
        for (sf in fields) {
            mix(sf.name)
            mix(sf.descriptor)
        }
        return if (h == 0 || h == -1) 1 else h
    }

    private fun emitShapeObjectMethods(
        thisInternal: String,
        superInternal: String,
        plan: ShapeSynthesisPlan,
        cp: JvmConstantPoolBuilder,
        moduleContext: JvmMethodCodeEmitter.ModuleCompileContext,
        dexCompatible: Boolean,
        outMethods: MutableList<MethodSpec>
    ) {
        // 1. public int getDynamoShapeId()
        run {
            val emitter = createEmitter(thisInternal, "getDynamoShapeId", "()I", false, cp, moduleContext, dexCompatible)
            emitter.emitIconst(plan.shapeId)
            emitter.emitOp(0xAC) // ireturn
            outMethods.add(
                MethodSpec(
                    accessFlags = ACC_PUBLIC,
                    name = "getDynamoShapeId",
                    descriptor = "()I",
                    codeAttributeBytes = emitter.buildCodeAttributeBytes()
                )
            )
        }

        // 2. public String[] __dynamoFieldNames()
        run {
            val desc = "()[Ljava/lang/String;"
            val emitter = createEmitter(thisInternal, "__dynamoFieldNames", desc, false, cp, moduleContext, dexCompatible)
            emitter.emitIconst(plan.fields.size)
            emitter.emitAnewarray(JvmTypeDescriptor.STRING_INTERNAL)
            for (i in plan.fields.indices) {
                emitter.emitOp(0x59) // dup
                emitter.emitIconst(i)
                emitter.emitLdcString(plan.fields[i].name)
                emitter.emitOp(0x53) // aastore
            }
            emitter.emitOp(0xB0) // areturn
            outMethods.add(
                MethodSpec(
                    accessFlags = ACC_PUBLIC,
                    name = "__dynamoFieldNames",
                    descriptor = desc,
                    codeAttributeBytes = emitter.buildCodeAttributeBytes()
                )
            )
        }

        // 3. public int resolveDynamoSlot(String name)
        run {
            val desc = "(Ljava/lang/String;)I"
            val emitter = createEmitter(thisInternal, "resolveDynamoSlot", desc, false, cp, moduleContext, dexCompatible)
            if (plan.fields.isEmpty()) {
                emitter.emitIconst(-1)
                emitter.emitOp(0xAC) // ireturn
            } else {
                val uniqueByName = LinkedHashMap<String, Int>(plan.fields.size)
                for (sf in plan.fields) {
                    uniqueByName[sf.name] = sf.slotIndex
                }
                val notNullLbl = emitter.newLabel()
                emitter.emitAload(1)
                emitter.emitIfnonnull(notNullLbl)
                emitter.emitIconst(-1)
                emitter.emitOp(0xAC) // ireturn
                emitter.mark(notNullLbl)

                for ((fieldName, slotIdx) in uniqueByName) {
                    val nextLbl = emitter.newLabel()
                    emitter.emitLdcString(fieldName)
                    emitter.emitAload(1)
                    emitter.emitInvokeVirtual(JvmTypeDescriptor.STRING_INTERNAL, "equals", "(Ljava/lang/Object;)Z")
                    emitter.emitIfeq(nextLbl)
                    emitter.emitIconst(slotIdx)
                    emitter.emitOp(0xAC) // ireturn
                    emitter.mark(nextLbl)
                }
                emitter.emitIconst(-1)
                emitter.emitOp(0xAC) // ireturn
            }
            outMethods.add(
                MethodSpec(
                    accessFlags = ACC_PUBLIC,
                    name = "resolveDynamoSlot",
                    descriptor = desc,
                    codeAttributeBytes = emitter.buildCodeAttributeBytes(),
                    methodParameters = listOf(MethodParameterSpec("name"))
                )
            )
        }

        // 4. public Object readDynamoSlot(int slot)
        run {
            val desc = "(I)Ljava/lang/Object;"
            val emitter = createEmitter(thisInternal, "readDynamoSlot", desc, false, cp, moduleContext, dexCompatible)
            if (plan.fields.isEmpty()) {
                emitter.emitAconstNull()
                emitter.emitOp(0xB0) // areturn
            } else {
                val defaultLbl = emitter.newLabel()
                val caseLabels = List(plan.fields.size) { emitter.newLabel() }
                emitter.emitIload(1)
                emitter.emitTableSwitch(defaultLbl, 0, plan.fields.size - 1, caseLabels)
                for (i in plan.fields.indices) {
                    val sf = plan.fields[i]
                    emitter.mark(caseLabels[i])
                    if (sf.viaSuperDelegation) {
                        emitter.emitAload(0)
                        emitter.emitIload(1)
                        emitter.emitInvokeSpecial(superInternal, "readDynamoSlot", desc)
                        emitter.emitOp(0xB0) // areturn
                    } else {
                        emitter.emitAload(0)
                        emitter.emitGetField(sf.ownerInternal, sf.name, sf.descriptor)
                        emitBoxFieldValue(emitter, sf.descriptor)
                        emitter.emitOp(0xB0) // areturn
                    }
                }
                emitter.mark(defaultLbl)
                emitter.emitAconstNull()
                emitter.emitOp(0xB0) // areturn
            }
            outMethods.add(
                MethodSpec(
                    accessFlags = ACC_PUBLIC,
                    name = "readDynamoSlot",
                    descriptor = desc,
                    codeAttributeBytes = emitter.buildCodeAttributeBytes(),
                    methodParameters = listOf(MethodParameterSpec("slot"))
                )
            )
        }

        // 5. public void writeDynamoSlot(int slot, Object value)
        run {
            val desc = "(ILjava/lang/Object;)V"
            val emitter = createEmitter(thisInternal, "writeDynamoSlot", desc, false, cp, moduleContext, dexCompatible)
            if (plan.fields.isEmpty()) {
                emitter.emitOp(0xB1) // return
            } else {
                val defaultLbl = emitter.newLabel()
                val caseLabels = List(plan.fields.size) { emitter.newLabel() }
                emitter.emitIload(1)
                emitter.emitTableSwitch(defaultLbl, 0, plan.fields.size - 1, caseLabels)
                for (i in plan.fields.indices) {
                    val sf = plan.fields[i]
                    emitter.mark(caseLabels[i])
                    if (sf.viaSuperDelegation) {
                        emitter.emitAload(0)
                        emitter.emitIload(1)
                        emitter.emitAload(2)
                        emitter.emitInvokeSpecial(superInternal, "writeDynamoSlot", desc)
                        emitter.emitOp(0xB1) // return
                    } else if (sf.isFinal) {
                        val throwLbl = emitter.newLabel()
                        emitter.emitAload(0)
                        emitter.emitGetField(sf.ownerInternal, sf.name, sf.descriptor)
                        emitBoxFieldValue(emitter, sf.descriptor)
                        emitter.emitAload(2)
                        emitter.emitInvokeStatic(
                            "java/util/Objects",
                            "equals",
                            "(Ljava/lang/Object;Ljava/lang/Object;)Z"
                        )
                        emitter.emitIfeq(throwLbl)
                        emitter.emitOp(0xB1) // return
                        emitter.mark(throwLbl)
                        emitter.emitNew(DYNAMO_EXCEPTION_INTERNAL)
                        emitter.emitOp(0x59) // dup
                        emitter.emitAconstNull()
                        emitter.emitLdcString("Cannot modify final field '${sf.name}' on '$thisInternal'")
                        emitter.emitInvokeSpecial(
                            DYNAMO_EXCEPTION_INTERNAL,
                            "<init>",
                            "(Ljava/lang/Object;Ljava/lang/String;)V"
                        )
                        emitter.emitOp(0xBF) // athrow
                    } else {
                        emitWriteFieldCoerced(emitter, sf)
                    }
                }
                emitter.mark(defaultLbl)
                emitter.emitOp(0xB1) // return
            }
            outMethods.add(
                MethodSpec(
                    accessFlags = ACC_PUBLIC,
                    name = "writeDynamoSlot",
                    descriptor = desc,
                    codeAttributeBytes = emitter.buildCodeAttributeBytes(),
                    methodParameters = listOf(MethodParameterSpec("slot"), MethodParameterSpec("value"))
                )
            )
        }
    }

    private fun emitBoxFieldValue(emitter: JvmMethodCodeEmitter, descriptor: String) {
        when (descriptor) {
            "Z" -> emitter.emitInvokeStatic("java/lang/Boolean", "valueOf", "(Z)Ljava/lang/Boolean;")
            "B" -> emitter.emitInvokeStatic("java/lang/Byte", "valueOf", "(B)Ljava/lang/Byte;")
            "S" -> emitter.emitInvokeStatic("java/lang/Short", "valueOf", "(S)Ljava/lang/Short;")
            "C" -> emitter.emitInvokeStatic("java/lang/Character", "valueOf", "(C)Ljava/lang/Character;")
            "I" -> emitter.emitInvokeStatic("java/lang/Integer", "valueOf", "(I)Ljava/lang/Integer;")
            "J" -> emitter.emitInvokeStatic("java/lang/Long", "valueOf", "(J)Ljava/lang/Long;")
            "F" -> emitter.emitInvokeStatic("java/lang/Float", "valueOf", "(F)Ljava/lang/Float;")
            "D" -> emitter.emitInvokeStatic("java/lang/Double", "valueOf", "(D)Ljava/lang/Double;")
            else -> Unit
        }
    }

    private fun emitWriteFieldCoerced(emitter: JvmMethodCodeEmitter, sf: ShapeFieldSpec) {
        when (sf.descriptor) {
            "Z" -> {
                emitter.emitAload(0)
                emitter.emitGetStatic(VALUE_CODEC_INTERNAL, "INSTANCE", VALUE_CODEC_DESC)
                emitter.emitAload(2)
                emitter.emitInvokeVirtual(VALUE_CODEC_INTERNAL, "toBoolean", "(Ljava/lang/Object;)Z")
            }
            "B" -> {
                emitter.emitAload(0)
                emitter.emitGetStatic(VALUE_CODEC_INTERNAL, "INSTANCE", VALUE_CODEC_DESC)
                emitter.emitAload(2)
                emitter.emitInvokeVirtual(VALUE_CODEC_INTERNAL, "toInt", "(Ljava/lang/Object;)I")
                emitter.emitOp(0x91) // i2b
            }
            "S" -> {
                emitter.emitAload(0)
                emitter.emitGetStatic(VALUE_CODEC_INTERNAL, "INSTANCE", VALUE_CODEC_DESC)
                emitter.emitAload(2)
                emitter.emitInvokeVirtual(VALUE_CODEC_INTERNAL, "toInt", "(Ljava/lang/Object;)I")
                emitter.emitOp(0x93) // i2s
            }
            "C" -> {
                emitter.emitAload(0)
                emitter.emitGetStatic(VALUE_CODEC_INTERNAL, "INSTANCE", VALUE_CODEC_DESC)
                emitter.emitAload(2)
                emitter.emitInvokeVirtual(VALUE_CODEC_INTERNAL, "toInt", "(Ljava/lang/Object;)I")
                emitter.emitOp(0x92) // i2c
            }
            "I" -> {
                emitter.emitAload(0)
                emitter.emitGetStatic(VALUE_CODEC_INTERNAL, "INSTANCE", VALUE_CODEC_DESC)
                emitter.emitAload(2)
                emitter.emitInvokeVirtual(VALUE_CODEC_INTERNAL, "toInt", "(Ljava/lang/Object;)I")
                if (sf.dynamoType == DynamoType.U8) {
                    emitter.emitIconst(0xFF)
                    emitter.emitOp(0x7E) // iand
                }
            }
            "J" -> {
                emitter.emitAload(0)
                emitter.emitGetStatic(VALUE_CODEC_INTERNAL, "INSTANCE", VALUE_CODEC_DESC)
                emitter.emitAload(2)
                emitter.emitInvokeVirtual(VALUE_CODEC_INTERNAL, "toLong", "(Ljava/lang/Object;)J")
            }
            "F" -> {
                emitter.emitAload(0)
                emitter.emitGetStatic(VALUE_CODEC_INTERNAL, "INSTANCE", VALUE_CODEC_DESC)
                emitter.emitAload(2)
                emitter.emitInvokeVirtual(VALUE_CODEC_INTERNAL, "toDouble", "(Ljava/lang/Object;)D")
                emitter.emitOp(0x90) // d2f
            }
            "D" -> {
                emitter.emitAload(0)
                emitter.emitGetStatic(VALUE_CODEC_INTERNAL, "INSTANCE", VALUE_CODEC_DESC)
                emitter.emitAload(2)
                emitter.emitInvokeVirtual(VALUE_CODEC_INTERNAL, "toDouble", "(Ljava/lang/Object;)D")
            }
            "Ljava/lang/String;" -> {
                if (sf.dynamoType is DynamoType.Nullable || sf.dynamoType == null) {
                    emitNullableCoercedPut(emitter, sf) {
                        emitter.emitGetStatic(VALUE_CODEC_INTERNAL, "INSTANCE", VALUE_CODEC_DESC)
                        emitter.emitAload(2)
                        emitter.emitInvokeVirtual(VALUE_CODEC_INTERNAL, "toStringValue", "(Ljava/lang/Object;)Ljava/lang/String;")
                    }
                    return
                } else {
                    emitter.emitAload(0)
                    emitter.emitGetStatic(VALUE_CODEC_INTERNAL, "INSTANCE", VALUE_CODEC_DESC)
                    emitter.emitAload(2)
                    emitter.emitInvokeVirtual(VALUE_CODEC_INTERNAL, "toStringValue", "(Ljava/lang/Object;)Ljava/lang/String;")
                }
            }
            "Ljava/lang/Boolean;" -> {
                emitNullableCoercedPut(emitter, sf) {
                    emitter.emitGetStatic(VALUE_CODEC_INTERNAL, "INSTANCE", VALUE_CODEC_DESC)
                    emitter.emitAload(2)
                    emitter.emitInvokeVirtual(VALUE_CODEC_INTERNAL, "toBoolean", "(Ljava/lang/Object;)Z")
                    emitter.emitInvokeStatic("java/lang/Boolean", "valueOf", "(Z)Ljava/lang/Boolean;")
                }
                return
            }
            "Ljava/lang/Byte;" -> {
                emitNullableCoercedPut(emitter, sf) {
                    emitter.emitGetStatic(VALUE_CODEC_INTERNAL, "INSTANCE", VALUE_CODEC_DESC)
                    emitter.emitAload(2)
                    emitter.emitInvokeVirtual(VALUE_CODEC_INTERNAL, "toInt", "(Ljava/lang/Object;)I")
                    emitter.emitOp(0x91) // i2b
                    emitter.emitInvokeStatic("java/lang/Byte", "valueOf", "(B)Ljava/lang/Byte;")
                }
                return
            }
            "Ljava/lang/Short;" -> {
                emitNullableCoercedPut(emitter, sf) {
                    emitter.emitGetStatic(VALUE_CODEC_INTERNAL, "INSTANCE", VALUE_CODEC_DESC)
                    emitter.emitAload(2)
                    emitter.emitInvokeVirtual(VALUE_CODEC_INTERNAL, "toInt", "(Ljava/lang/Object;)I")
                    emitter.emitOp(0x93) // i2s
                    emitter.emitInvokeStatic("java/lang/Short", "valueOf", "(S)Ljava/lang/Short;")
                }
                return
            }
            "Ljava/lang/Integer;" -> {
                emitNullableCoercedPut(emitter, sf) {
                    emitter.emitGetStatic(VALUE_CODEC_INTERNAL, "INSTANCE", VALUE_CODEC_DESC)
                    emitter.emitAload(2)
                    emitter.emitInvokeVirtual(VALUE_CODEC_INTERNAL, "toInt", "(Ljava/lang/Object;)I")
                    if (sf.dynamoType is DynamoType.Nullable && sf.dynamoType.inner == DynamoType.U8) {
                        emitter.emitIconst(0xFF)
                        emitter.emitOp(0x7E)
                    }
                    emitter.emitInvokeStatic("java/lang/Integer", "valueOf", "(I)Ljava/lang/Integer;")
                }
                return
            }
            "Ljava/lang/Long;" -> {
                emitNullableCoercedPut(emitter, sf) {
                    emitter.emitGetStatic(VALUE_CODEC_INTERNAL, "INSTANCE", VALUE_CODEC_DESC)
                    emitter.emitAload(2)
                    emitter.emitInvokeVirtual(VALUE_CODEC_INTERNAL, "toLong", "(Ljava/lang/Object;)J")
                    emitter.emitInvokeStatic("java/lang/Long", "valueOf", "(J)Ljava/lang/Long;")
                }
                return
            }
            "Ljava/lang/Float;" -> {
                emitNullableCoercedPut(emitter, sf) {
                    emitter.emitGetStatic(VALUE_CODEC_INTERNAL, "INSTANCE", VALUE_CODEC_DESC)
                    emitter.emitAload(2)
                    emitter.emitInvokeVirtual(VALUE_CODEC_INTERNAL, "toDouble", "(Ljava/lang/Object;)D")
                    emitter.emitOp(0x90) // d2f
                    emitter.emitInvokeStatic("java/lang/Float", "valueOf", "(F)Ljava/lang/Float;")
                }
                return
            }
            "Ljava/lang/Double;" -> {
                emitNullableCoercedPut(emitter, sf) {
                    emitter.emitGetStatic(VALUE_CODEC_INTERNAL, "INSTANCE", VALUE_CODEC_DESC)
                    emitter.emitAload(2)
                    emitter.emitInvokeVirtual(VALUE_CODEC_INTERNAL, "toDouble", "(Ljava/lang/Object;)D")
                    emitter.emitInvokeStatic("java/lang/Double", "valueOf", "(D)Ljava/lang/Double;")
                }
                return
            }
            JvmTypeDescriptor.OBJECT_DESC -> {
                emitter.emitAload(0)
                emitter.emitAload(2)
            }
            else -> {
                emitter.emitAload(0)
                emitter.emitAload(2)
                val targetInternal = if (sf.descriptor.startsWith("[")) {
                    sf.descriptor
                } else {
                    sf.descriptor.substring(1, sf.descriptor.length - 1)
                }
                emitter.emitCheckcast(targetInternal)
            }
        }
        emitter.emitPutField(sf.ownerInternal, sf.name, sf.descriptor)
        emitter.emitOp(0xB1) // return
    }

    private inline fun emitNullableCoercedPut(
        emitter: JvmMethodCodeEmitter,
        sf: ShapeFieldSpec,
        emitNonNull: () -> Unit
    ) {
        val nullLbl = emitter.newLabel()
        val putLbl = emitter.newLabel()
        emitter.emitAload(0)
        emitter.emitAload(2)
        emitter.emitIfnull(nullLbl)
        emitNonNull()
        emitter.emitGoto(putLbl)
        emitter.mark(nullLbl)
        emitter.emitAconstNull()
        emitter.mark(putLbl)
        emitter.emitPutField(sf.ownerInternal, sf.name, sf.descriptor)
        emitter.emitOp(0xB1) // return
    }

    private fun fieldGenericSignatureIfNeeded(type: DynamoType): String? =
        if (JvmTypeDescriptor.hasGenericType(type)) JvmTypeDescriptor.genericFieldSignature(type) else null

    private fun methodGenericSignatureIfNeeded(
        fn: DynamoFunctionDecl,
        hasCapturesParam: Boolean = false,
        overrideReturnType: DynamoType? = null
    ): String? {
        val ret = overrideReturnType ?: fn.returnType
        val needsSig = fn.typeParameters.isNotEmpty() ||
            fn.params.any { JvmTypeDescriptor.hasGenericType(it.type) } ||
            JvmTypeDescriptor.hasGenericType(ret)
        if (!needsSig) return null
        val paramTypes = if (hasCapturesParam) {
            fn.params.map { it.type } + DynamoType.ArrayOf(DynamoType.Dynamic)
        } else {
            fn.params.map { it.type }
        }
        return JvmTypeDescriptor.methodGenericSignature(fn.typeParameters, paramTypes, ret)
    }

    private fun buildMethodParameterSpecs(
        fn: DynamoFunctionDecl,
        hasCapturesParam: Boolean
    ): List<MethodParameterSpec> {
        if (fn.params.isEmpty() && !hasCapturesParam) return emptyList()
        val list = ArrayList<MethodParameterSpec>(fn.params.size + 1)
        for (p in fn.params) {
            list.add(MethodParameterSpec(name = p.name, accessFlags = 0))
        }
        if (hasCapturesParam) {
            list.add(MethodParameterSpec(name = "\$captures", accessFlags = ACC_SYNTHETIC))
        }
        return list
    }

    private fun buildParamAnnotations(
        fn: DynamoFunctionDecl,
        hasCapturesParam: Boolean
    ): List<List<DynamoAnnotation>> {
        if (fn.params.none { it.annotations.isNotEmpty() }) return emptyList()
        val list = ArrayList<List<DynamoAnnotation>>(fn.params.size + 1)
        for (p in fn.params) {
            list.add(p.annotations)
        }
        if (hasCapturesParam) {
            list.add(emptyList())
        }
        return list
    }

    private fun encodeSignatureAttribute(signature: String, cp: JvmConstantPoolBuilder): ByteArray {
        val baos = ByteArrayOutputStream(2)
        val out = DataOutputStream(baos)
        out.writeShort(cp.addUtf8(signature))
        out.flush()
        return baos.toByteArray()
    }

    private fun encodeAnnotationsAttribute(
        annotations: List<DynamoAnnotation>,
        cp: JvmConstantPoolBuilder
    ): ByteArray {
        val baos = ByteArrayOutputStream()
        val out = DataOutputStream(baos)
        out.writeShort(annotations.size)
        for (ann in annotations) {
            writeAnnotation(out, ann, cp)
        }
        out.flush()
        return baos.toByteArray()
    }

    private fun encodeParameterAnnotationsAttribute(
        parameterAnnotations: List<List<DynamoAnnotation>>,
        cp: JvmConstantPoolBuilder
    ): ByteArray {
        val baos = ByteArrayOutputStream()
        val out = DataOutputStream(baos)
        out.writeByte(parameterAnnotations.size)
        for (paramAnns in parameterAnnotations) {
            out.writeShort(paramAnns.size)
            for (ann in paramAnns) {
                writeAnnotation(out, ann, cp)
            }
        }
        out.flush()
        return baos.toByteArray()
    }

    private fun writeAnnotation(
        out: DataOutputStream,
        ann: DynamoAnnotation,
        cp: JvmConstantPoolBuilder
    ) {
        val desc = "L${JvmTypeDescriptor.toInternalName(ann.fqn)};"
        out.writeShort(cp.addUtf8(desc))
        out.writeShort(ann.arguments.size)
        for ((name, value) in ann.arguments) {
            out.writeShort(cp.addUtf8(name))
            writeElementValue(out, value, cp)
        }
    }

    private fun writeElementValue(
        out: DataOutputStream,
        value: Any?,
        cp: JvmConstantPoolBuilder
    ) {
        when (value) {
            is Boolean -> {
                out.writeByte('Z'.code)
                out.writeShort(cp.addInteger(if (value) 1 else 0))
            }
            is Byte -> {
                out.writeByte('B'.code)
                out.writeShort(cp.addInteger(value.toInt()))
            }
            is Short -> {
                out.writeByte('S'.code)
                out.writeShort(cp.addInteger(value.toInt()))
            }
            is Char -> {
                out.writeByte('C'.code)
                out.writeShort(cp.addInteger(value.code))
            }
            is Int -> {
                out.writeByte('I'.code)
                out.writeShort(cp.addInteger(value))
            }
            is Long -> {
                out.writeByte('J'.code)
                out.writeShort(cp.addLong(value))
            }
            is Float -> {
                out.writeByte('F'.code)
                out.writeShort(cp.addFloat(value))
            }
            is Double -> {
                out.writeByte('D'.code)
                out.writeShort(cp.addDouble(value))
            }
            is String -> {
                out.writeByte('s'.code)
                out.writeShort(cp.addUtf8(value))
            }
            is Enum<*> -> {
                out.writeByte('e'.code)
                out.writeShort(cp.addUtf8("L${JvmTypeDescriptor.toInternalName(value.javaClass.name)};"))
                out.writeShort(cp.addUtf8(value.name))
            }
            is Class<*> -> {
                out.writeByte('c'.code)
                out.writeShort(cp.addUtf8(jvmDescriptorForJavaClass(value)))
            }
            is DynamoAnnotation -> {
                out.writeByte('@'.code)
                writeAnnotation(out, value, cp)
            }
            is List<*> -> {
                out.writeByte('['.code)
                out.writeShort(value.size)
                for (item in value) writeElementValue(out, item, cp)
            }
            is Array<*> -> {
                out.writeByte('['.code)
                out.writeShort(value.size)
                for (item in value) writeElementValue(out, item, cp)
            }
            is IntArray -> {
                out.writeByte('['.code)
                out.writeShort(value.size)
                for (item in value) writeElementValue(out, item, cp)
            }
            is LongArray -> {
                out.writeByte('['.code)
                out.writeShort(value.size)
                for (item in value) writeElementValue(out, item, cp)
            }
            is BooleanArray -> {
                out.writeByte('['.code)
                out.writeShort(value.size)
                for (item in value) writeElementValue(out, item, cp)
            }
            is ByteArray -> {
                out.writeByte('['.code)
                out.writeShort(value.size)
                for (item in value) writeElementValue(out, item, cp)
            }
            is ShortArray -> {
                out.writeByte('['.code)
                out.writeShort(value.size)
                for (item in value) writeElementValue(out, item, cp)
            }
            is FloatArray -> {
                out.writeByte('['.code)
                out.writeShort(value.size)
                for (item in value) writeElementValue(out, item, cp)
            }
            is DoubleArray -> {
                out.writeByte('['.code)
                out.writeShort(value.size)
                for (item in value) writeElementValue(out, item, cp)
            }
            is CharArray -> {
                out.writeByte('['.code)
                out.writeShort(value.size)
                for (item in value) writeElementValue(out, item, cp)
            }
            else -> {
                out.writeByte('s'.code)
                out.writeShort(cp.addUtf8(value?.toString() ?: "null"))
            }
        }
    }

    private fun jvmDescriptorForJavaClass(cls: Class<*>): String = when (cls) {
        java.lang.Void.TYPE -> "V"
        java.lang.Boolean.TYPE -> "Z"
        java.lang.Byte.TYPE -> "B"
        java.lang.Short.TYPE -> "S"
        java.lang.Character.TYPE -> "C"
        java.lang.Integer.TYPE -> "I"
        java.lang.Long.TYPE -> "J"
        java.lang.Float.TYPE -> "F"
        java.lang.Double.TYPE -> "D"
        else -> if (cls.isArray) cls.name.replace('.', '/') else "L${cls.name.replace('.', '/')};"
    }

    private fun functionMethodDescriptor(fn: DynamoFunctionDecl, hasCapturesParam: Boolean): String {
        val paramTypes = if (hasCapturesParam) {
            fn.params.map { it.type } + DynamoType.ArrayOf(DynamoType.Dynamic)
        } else {
            fn.params.map { it.type }
        }
        return JvmTypeDescriptor.methodDescriptor(paramTypes, fn.returnType)
    }

    private fun computeModuleHolderBinaryName(module: DynamoModule, existingClassNames: Set<String>): String {
        val sanitized = sanitizeIdentifier(module.name).ifEmpty { "DynamoModule" }
        val base = if (module.packageName.isEmpty()) sanitized else "${module.packageName}.$sanitized"
        var candidate = if (base in existingClassNames) "${base}\$Module" else base
        var idx = 1
        while (candidate in existingClassNames) {
            candidate = "${base}\$Module${idx++}"
        }
        return candidate
    }

    private fun uniqueMethodName(base: String, used: MutableSet<String>): String {
        val clean = sanitizeIdentifier(base).ifEmpty { "fn" }
        if (used.add(clean)) return clean
        var idx = 1
        while (true) {
            val candidate = "${clean}\$$idx"
            if (used.add(candidate)) return candidate
            idx++
        }
    }

    private fun sanitizeIdentifier(raw: String): String = buildString {
        for (ch in raw) {
            if (ch.isLetterOrDigit() || ch == '_' || ch == '$') append(ch) else append('_')
        }
    }

    private fun constantValueIfSupported(value: Any?): Any? = when (value) {
        is Boolean, is Int, is Long, is Double, is String -> value
        is Short, is Byte -> (value as Number).toInt()
        is Float -> value.toDouble()
        else -> null
    }

    private fun visibilityToAccessFlags(visibility: DynamoVisibility): Int = when (visibility) {
        DynamoVisibility.PUBLIC -> ACC_PUBLIC
        DynamoVisibility.PROTECTED -> ACC_PROTECTED
        DynamoVisibility.PRIVATE -> ACC_PRIVATE
        DynamoVisibility.INTERNAL -> ACC_PUBLIC
    }

    companion object {
        const val ACC_PUBLIC = 0x0001
        const val ACC_PRIVATE = 0x0002
        const val ACC_PROTECTED = 0x0004
        const val ACC_STATIC = 0x0008
        const val ACC_FINAL = 0x0010
        const val ACC_SUPER = 0x0020
        const val ACC_INTERFACE = 0x0200
        const val ACC_ABSTRACT = 0x0400
        const val ACC_SYNTHETIC = 0x1000
        const val ACC_ENUM = 0x4000

        private const val DYNAMO_SHAPE_OBJECT_INTERNAL = "com/nexustools/jitdynamo/spi/DynamoShapeObject"
        private const val DYNAMO_EXCEPTION_INTERNAL = "com/nexustools/jitdynamo/spi/DynamoException"
        private const val VALUE_CODEC_INTERNAL = "com/nexustools/jitdynamo/spi/DynamoValueCodec"
        private const val VALUE_CODEC_DESC = "L$VALUE_CODEC_INTERNAL;"
        private val DYNAMO_SHAPE_METHOD_NAMES = setOf(
            "getDynamoShapeId",
            "resolveDynamoSlot",
            "readDynamoSlot",
            "writeDynamoSlot",
            "__dynamoFieldNames"
        )
    }
}
