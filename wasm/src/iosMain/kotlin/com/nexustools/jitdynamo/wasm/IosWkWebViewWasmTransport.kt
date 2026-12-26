@file:OptIn(ExperimentalForeignApi::class, BetaInteropApi::class)

package com.nexustools.jitdynamo.wasm

import com.nexustools.jitdynamo.ir.DynamoType
import com.nexustools.jitdynamo.spi.DynamoException
import kotlinx.cinterop.BetaInteropApi
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.ObjCSignatureOverride
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.convert
import kotlinx.cinterop.usePinned
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import platform.CoreGraphics.CGRectMake
import platform.Foundation.NSData
import platform.Foundation.NSError
import platform.Foundation.NSHTTPURLResponse
import platform.Foundation.NSNumber
import platform.Foundation.NSSelectorFromString
import platform.Foundation.NSURL
import platform.Foundation.NSURLRequest
import platform.Foundation.NSUTF8StringEncoding
import platform.Foundation.base64EncodedStringWithOptions
import platform.Foundation.create
import platform.Foundation.data
import platform.Foundation.dataUsingEncoding
import platform.Foundation.dataWithBytes
import platform.WebKit.WKContentWorld
import platform.WebKit.WKNavigation
import platform.WebKit.WKNavigationDelegateProtocol
import platform.WebKit.WKScriptMessage
import platform.WebKit.WKScriptMessageHandlerWithReplyProtocol
import platform.WebKit.WKURLSchemeHandlerProtocol
import platform.WebKit.WKURLSchemeTaskProtocol
import platform.WebKit.WKUserContentController
import platform.WebKit.WKWebView
import platform.WebKit.WKWebViewConfiguration
import platform.WebKit.WKWebsiteDataStore
import platform.darwin.NSObject
import platform.darwin.dispatch_async
import platform.darwin.dispatch_get_main_queue
import platform.posix.memcpy
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Out-of-process iOS/iPadOS `WKWebView` [WasmHostTransport] backed by a single non-persistent,
 * hidden `1x1` WebView, a custom `dynamo-wasm://` `WKURLSchemeHandler`, `WKScriptMessageHandlerWithReply`,
 * `callAsyncJavaScript`, and `webViewWebContentProcessDidTerminate` recovery notifications.
 */
internal class IosWkWebViewWasmTransport : WasmHostTransport {
    private val transportMutex = Mutex()
    private val wasmPayloads = HashMap<String, NSData>()
    private val arenaPayloads = HashMap<String, NSData>()
    private val poolsPayloads = HashMap<String, NSData>()
    private val bridgeScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    private var webView: WKWebView? = null
    private var schemeHandler: SchemeHandler? = null
    private var messageHandler: MessageHandler? = null
    private var navigationDelegate: NavigationDelegate? = null
    private var bootContinuation: CancellableContinuation<Unit>? = null
    private var isBooted: Boolean = false
    private var isClosed: Boolean = false
    private var nextPayloadToken: Long = 1L
    private var processTerminatedListener: (() -> Unit)? = null
    private var syscallHandler: WasmHostSyscallHandler? = null

    private inner class SchemeHandler : NSObject(), WKURLSchemeHandlerProtocol {
        @ObjCSignatureOverride
        override fun webView(webView: WKWebView, startURLSchemeTask: WKURLSchemeTaskProtocol) {
            val url = startURLSchemeTask.request.URL
            val urlString = url?.absoluteString ?: ""
            val path = url?.path ?: ""
            val host = url?.host ?: ""

            val responsePayload: Pair<NSData, String>? = when {
                urlString == WkWebViewBootstrapScript.BOOT_URL ||
                    (host == "host" && path == "/boot/index.html") ||
                    (host == "boot" && path == "/index.html") -> {
                    val html = WkWebViewBootstrapScript.bootstrapHtmlSource()
                    @Suppress("CAST_NEVER_SUCCEEDS")
                    val data = (html as platform.Foundation.NSString).dataUsingEncoding(NSUTF8StringEncoding)
                        ?: NSData.data()
                    data to "text/html; charset=utf-8"
                }
                host == "host" && path.startsWith("/wasm/") -> {
                    val moduleId = path.removePrefix("/wasm/").removeSuffix(".wasm")
                    wasmPayloads[moduleId]?.let { it to "application/wasm" }
                }
                host == "wasm" -> {
                    val moduleId = path.removePrefix("/").removeSuffix(".wasm")
                    wasmPayloads[moduleId]?.let { it to "application/wasm" }
                }
                host == "host" && path.startsWith("/arena/") -> {
                    val token = path.removePrefix("/arena/")
                    arenaPayloads.remove(token)?.let { it to "application/octet-stream" }
                }
                host == "arena" -> {
                    val token = path.removePrefix("/")
                    arenaPayloads.remove(token)?.let { it to "application/octet-stream" }
                }
                host == "host" && path.startsWith("/pools/") -> {
                    val moduleId = path.removePrefix("/pools/").removeSuffix(".json")
                    poolsPayloads.remove(moduleId)?.let { it to "application/json; charset=utf-8" }
                }
                else -> null
            }

            if (responsePayload == null || url == null) {
                startURLSchemeTask.didFailWithError(
                    NSError(domain = "DynamoWasmScheme", code = 404L, userInfo = null)
                )
                return
            }

            val (data, mimeType) = responsePayload
            val response = NSHTTPURLResponse(
                uRL = url,
                statusCode = 200L,
                HTTPVersion = "HTTP/1.1",
                headerFields = mapOf(
                    "Content-Type" to mimeType,
                    "Cache-Control" to "no-store",
                    "Access-Control-Allow-Origin" to WkWebViewBootstrapScript.HOST_ORIGIN
                )
            )
            startURLSchemeTask.didReceiveResponse(response)
            startURLSchemeTask.didReceiveData(data)
            startURLSchemeTask.didFinish()
        }

        @ObjCSignatureOverride
        override fun webView(webView: WKWebView, stopURLSchemeTask: WKURLSchemeTaskProtocol) {
            // Scheme tasks complete synchronously from in-memory NSData buffers.
        }
    }

    private inner class MessageHandler : NSObject(), WKScriptMessageHandlerWithReplyProtocol {
        override fun userContentController(
            userContentController: WKUserContentController,
            didReceiveScriptMessage: WKScriptMessage,
            replyHandler: (Any?, String?) -> Unit
        ) {
            val map = didReceiveScriptMessage.body as? Map<*, *>
            val msgType = map?.get("type") as? String
            when (msgType) {
                "bootReady" -> replyHandler("ok", null)
                "syscall" -> {
                    val reqMap = map["request"] as? Map<*, *>
                    if (reqMap == null) {
                        replyHandler(
                            mapOf(
                                "errorType" to "DynamoException",
                                "errorMessage" to "Missing syscall request payload"
                            ),
                            null
                        )
                        return
                    }
                    val moduleId = reqMap["moduleId"] as? String ?: ""
                    val target = reqMap["target"] as? String ?: ""
                    val isArena = readBridgeBool(reqMap["isArena"])
                    val rawArgs = reqMap["args"] as? List<*>
                    val args = rawArgs?.map { it } ?: emptyList()
                    val capId = readBridgeInt(reqMap["capId"])
                    val opId = readBridgeInt(reqMap["opId"])
                    val reqOffset = readBridgeInt(reqMap["reqOffset"])
                    val reqLength = readBridgeInt(reqMap["reqLength"])
                    val respOffset = readBridgeInt(reqMap["respOffset"])
                    val respCapacity = readBridgeInt(reqMap["respCapacity"])
                    val reqBytesBase64 = reqMap["reqBytesBase64"] as? String
                    val reqBytes = if (isArena && !reqBytesBase64.isNullOrEmpty()) {
                        base64ToByteArray(reqBytesBase64)
                    } else {
                        null
                    }
                    val request = WasmHostSyscallRequest(
                        moduleId = moduleId,
                        target = target,
                        isArena = isArena,
                        args = args,
                        capId = capId,
                        opId = opId,
                        reqOffset = reqOffset,
                        reqLength = reqLength,
                        respOffset = respOffset,
                        respCapacity = respCapacity,
                        reqBytes = reqBytes
                    )
                    val handler = syscallHandler
                    bridgeScope.launch {
                        val reply = if (handler == null) {
                            WasmHostSyscallReply(
                                errorType = "DynamoCapabilityDeniedException",
                                errorMessage = "No WasmHostSyscallHandler registered"
                            )
                        } else {
                            try {
                                handler.handle(request)
                            } catch (ce: CancellationException) {
                                WasmHostSyscallReply(
                                    errorType = "CancellationException",
                                    errorMessage = ce.message
                                )
                            } catch (t: Throwable) {
                                WasmHostSyscallReply(
                                    errorType = t::class.simpleName ?: "DynamoException",
                                    errorMessage = t.message
                                )
                            }
                        }
                        val replyMap = HashMap<String, Any?>()
                        if (reply.errorType != null) {
                            replyMap["errorType"] = reply.errorType
                            if (reply.errorMessage != null) {
                                replyMap["errorMessage"] = reply.errorMessage
                            }
                        } else {
                            if (reply.value != null) {
                                replyMap["value"] = reply.value
                            }
                            replyMap["replyLength"] = reply.replyLength
                            val rb = reply.replyBytes
                            if (rb != null && rb.isNotEmpty()) {
                                replyMap["replyBytesBase64"] = byteArrayToBase64(rb)
                            }
                        }
                        dispatch_async(dispatch_get_main_queue()) {
                            replyHandler(replyMap, null)
                        }
                    }
                }
                else -> replyHandler(null, null)
            }
        }
    }

    private inner class NavigationDelegate : NSObject(), WKNavigationDelegateProtocol {
        @ObjCSignatureOverride
        override fun webView(webView: WKWebView, didFinishNavigation: WKNavigation?) {
            val cont = bootContinuation
            bootContinuation = null
            isBooted = true
            if (cont != null && cont.isActive) {
                cont.resume(Unit)
            }
        }

        @ObjCSignatureOverride
        override fun webView(webView: WKWebView, didFailNavigation: WKNavigation?, withError: NSError) {
            val cont = bootContinuation
            bootContinuation = null
            isBooted = false
            if (cont != null && cont.isActive) {
                cont.resumeWithException(
                    DynamoException(withError, "WKWebView navigation failed: ${withError.localizedDescription}")
                )
            }
        }

        @ObjCSignatureOverride
        override fun webView(webView: WKWebView, didFailProvisionalNavigation: WKNavigation?, withError: NSError) {
            val cont = bootContinuation
            bootContinuation = null
            isBooted = false
            if (cont != null && cont.isActive) {
                cont.resumeWithException(
                    DynamoException(withError, "WKWebView provisional navigation failed: ${withError.localizedDescription}")
                )
            }
        }

        override fun webViewWebContentProcessDidTerminate(webView: WKWebView) {
            isBooted = false
            val cont = bootContinuation
            bootContinuation = null
            if (cont != null && cont.isActive) {
                cont.resumeWithException(
                    DynamoException(this, "WKWebView WebContent process terminated during boot")
                )
            }
            processTerminatedListener?.invoke()
        }
    }

    override suspend fun probeAvailability(): WkWebViewWasmAvailability = transportMutex.withLock {
        checkOpen()
        val view = try {
            ensureBootedWebViewLocked()
        } catch (ce: CancellationException) {
            throw ce
        } catch (de: DynamoException) {
            return@withLock WkWebViewWasmAvailability(
                status = WkWebViewWasmAvailability.Status.UNAVAILABLE_WEBCONTENT_FAILED,
                supportsSimd = false,
                supportsWorker = false,
                detail = de.message ?: "WKWebView WebContent boot failed"
            )
        }

        val prefsLockdown = readLockdownPreference(view)
        if (prefsLockdown) {
            return@withLock WkWebViewWasmAvailability(
                status = WkWebViewWasmAvailability.Status.UNAVAILABLE_LOCKDOWN_MODE,
                supportsSimd = false,
                supportsWorker = false,
                detail = "WKWebpagePreferences.lockdownModeEnabled is true"
            )
        }

        val probeResult = try {
            callAsyncJs(
                view = view,
                functionBody = "return globalThis.__dynamoWasmHost.probeWasmAvailability();",
                arguments = null
            )
        } catch (ce: CancellationException) {
            throw ce
        } catch (de: DynamoException) {
            return@withLock WkWebViewWasmAvailability(
                status = WkWebViewWasmAvailability.Status.UNAVAILABLE_WEBCONTENT_FAILED,
                supportsSimd = false,
                supportsWorker = false,
                detail = de.message ?: "WebAssembly probe JS evaluation failed"
            )
        }

        val dict = probeResult as? Map<*, *>
            ?: return@withLock WkWebViewWasmAvailability(
                status = WkWebViewWasmAvailability.Status.UNAVAILABLE_WEBCONTENT_FAILED,
                detail = "Unexpected probe response from WKWebView: $probeResult"
            )

        val rawStatus = dict["status"] as? String ?: "UNAVAILABLE_WEBCONTENT_FAILED"
        val status = when (rawStatus) {
            "AVAILABLE" -> WkWebViewWasmAvailability.Status.AVAILABLE
            "UNAVAILABLE_LOCKDOWN_MODE" -> WkWebViewWasmAvailability.Status.UNAVAILABLE_LOCKDOWN_MODE
            else -> WkWebViewWasmAvailability.Status.UNAVAILABLE_WEBCONTENT_FAILED
        }
        val simd = readBridgeBool(dict["supportsSimd"])
        val worker = readBridgeBool(dict["supportsWorker"])
        val detail = dict["detail"] as? String ?: ""
        WkWebViewWasmAvailability(
            status = status,
            supportsSimd = simd,
            supportsWorker = worker,
            detail = detail
        )
    }

    override suspend fun instantiateModule(
        moduleId: String,
        artifact: WasmModuleArtifact,
        initialMemoryPages: Int,
        maxMemoryPages: Int
    ) {
        transportMutex.withLock {
            checkOpen()
            val view = ensureBootedWebViewLocked()
            wasmPayloads[moduleId] = byteArrayToNSData(artifact.wasmBytes)
            val poolsJson = WkWebViewBootstrapScript.buildPoolsJson(artifact)
            @Suppress("CAST_NEVER_SUCCEEDS")
            val poolsData = (poolsJson as platform.Foundation.NSString).dataUsingEncoding(NSUTF8StringEncoding)
                ?: NSData.data()
            poolsPayloads[moduleId] = poolsData
            val exportMeta = buildExportMetaMap(artifact)
            val wasmUrl = "${WkWebViewBootstrapScript.WASM_URL_PREFIX}$moduleId.wasm"
            val poolsUrl = "${WkWebViewBootstrapScript.POOLS_URL_PREFIX}$moduleId.json"
            try {
                callAsyncJs(
                    view = view,
                    functionBody = "return await globalThis.__dynamoWasmHost.instantiateModuleFromUrl(moduleId, url, initPages, maxPages, exportMeta, poolsUrl);",
                    arguments = mapOf(
                        "moduleId" to moduleId,
                        "url" to wasmUrl,
                        "initPages" to initialMemoryPages,
                        "maxPages" to maxMemoryPages,
                        "exportMeta" to exportMeta,
                        "poolsUrl" to poolsUrl
                    )
                )
            } finally {
                wasmPayloads.remove(moduleId)
                poolsPayloads.remove(moduleId)
            }
        }
    }

    override suspend fun uploadArenaSlice(moduleId: String, byteOffset: Int, bytes: ByteArray) {
        transportMutex.withLock {
            checkOpen()
            val view = ensureBootedWebViewLocked()
            val token = registerArenaPayload(bytes)
            val sliceUrl = "${WkWebViewBootstrapScript.ARENA_URL_PREFIX}$token"
            try {
                callAsyncJs(
                    view = view,
                    functionBody = "return await globalThis.__dynamoWasmHost.uploadSliceFromUrl(moduleId, byteOffset, url);",
                    arguments = mapOf(
                        "moduleId" to moduleId,
                        "byteOffset" to byteOffset,
                        "url" to sliceUrl
                    )
                )
            } finally {
                arenaPayloads.remove(token)
            }
        }
    }

    override suspend fun downloadArenaSlice(moduleId: String, byteOffset: Int, byteLength: Int): ByteArray =
        transportMutex.withLock {
            checkOpen()
            val view = ensureBootedWebViewLocked()
            val raw = callAsyncJs(
                view = view,
                functionBody = "return globalThis.__dynamoWasmHost.downloadSliceBase64(moduleId, byteOffset, byteLength);",
                arguments = mapOf(
                    "moduleId" to moduleId,
                    "byteOffset" to byteOffset,
                    "byteLength" to byteLength
                )
            )
            val b64 = raw as? String ?: ""
            base64ToByteArray(b64)
        }

    override suspend fun invokeExportBatch(
        moduleId: String,
        exportName: String,
        steps: Int,
        iArg0: Int,
        iArg1: Int,
        fArg0: Double,
        inputSlices: List<WasmHostTransport.DirtySlice>,
        outputRangeOffset: Int,
        outputRangeLength: Int
    ): WasmHostTransport.BatchInvokeResult = transportMutex.withLock {
        checkOpen()
        val view = ensureBootedWebViewLocked()
        val tokens = ArrayList<String>(inputSlices.size)
        val sliceDescriptors = ArrayList<Map<String, Any>>(inputSlices.size)
        for (slice in inputSlices) {
            val tok = registerArenaPayload(slice.bytes)
            tokens.add(tok)
            sliceDescriptors.add(
                mapOf(
                    "byteOffset" to slice.byteOffset,
                    "url" to "${WkWebViewBootstrapScript.ARENA_URL_PREFIX}$tok"
                )
            )
        }
        try {
            val raw = callAsyncJs(
                view = view,
                functionBody = "return await globalThis.__dynamoWasmHost.runBatchUrlSlices(moduleId, exportName, steps, iArg0, iArg1, fArg0, slices, outOffset, outLength);",
                arguments = mapOf(
                    "moduleId" to moduleId,
                    "exportName" to exportName,
                    "steps" to steps,
                    "iArg0" to iArg0,
                    "iArg1" to iArg1,
                    "fArg0" to fArg0,
                    "slices" to sliceDescriptors,
                    "outOffset" to outputRangeOffset,
                    "outLength" to outputRangeLength
                )
            )
            val dict = raw as? Map<*, *>
                ?: throw DynamoException(raw, "Unexpected runBatchUrlSlices result from WKWebView")
            val rc = readBridgeInt(dict["returnCode"])
            val outB64 = dict["outputBase64"] as? String ?: ""
            val outBytes = base64ToByteArray(outB64)
            val outSlices = if (outputRangeLength > 0 && outBytes.isNotEmpty()) {
                listOf(WasmHostTransport.DirtySlice(outputRangeOffset, outBytes))
            } else {
                emptyList()
            }
            WasmHostTransport.BatchInvokeResult(rc, outSlices)
        } finally {
            for (tok in tokens) {
                arenaPayloads.remove(tok)
            }
        }
    }

    override suspend fun invokeExportAsync(
        moduleId: String,
        exportName: String,
        args: List<Any?>,
        fuelLimit: Long
    ): Any? = transportMutex.withLock {
        checkOpen()
        val view = ensureBootedWebViewLocked()
        callAsyncJs(
            view = view,
            functionBody = "return await globalThis.__dynamoWasmHost.invokeExportAsync(moduleId, exportName, args, fuelLimit);",
            arguments = mapOf(
                "moduleId" to moduleId,
                "exportName" to exportName,
                "args" to args,
                "fuelLimit" to fuelLimit.toDouble()
            )
        )
    }

    override suspend fun disposeModule(moduleId: String) {
        transportMutex.withLock {
            wasmPayloads.remove(moduleId)
            poolsPayloads.remove(moduleId)
            val view = webView
            if (isClosed || !isBooted || view == null) return@withLock
            callAsyncJs(
                view = view,
                functionBody = "return globalThis.__dynamoWasmHost.disposeModule(moduleId);",
                arguments = mapOf("moduleId" to moduleId)
            )
        }
    }

    override fun setProcessTerminatedListener(listener: (() -> Unit)?) {
        processTerminatedListener = listener
    }

    override fun setSyscallHandler(handler: WasmHostSyscallHandler?) {
        syscallHandler = handler
    }

    override fun close() {
        if (isClosed) return
        isClosed = true
        isBooted = false
        processTerminatedListener = null
        syscallHandler = null
        bridgeScope.cancel()
        wasmPayloads.clear()
        arenaPayloads.clear()
        poolsPayloads.clear()
        val view = webView
        webView = null
        val cont = bootContinuation
        bootContinuation = null
        if (cont != null && cont.isActive) {
            cont.resumeWithException(DynamoException(this, "IosWkWebViewWasmTransport closed"))
        }
        if (view != null) {
            dispatch_async(dispatch_get_main_queue()) {
                view.navigationDelegate = null
                view.configuration.userContentController.removeScriptMessageHandlerForName(
                    WkWebViewBootstrapScript.MESSAGE_HANDLER_NAME
                )
                view.removeFromSuperview()
            }
        }
        schemeHandler = null
        messageHandler = null
        navigationDelegate = null
    }

    private suspend fun ensureBootedWebViewLocked(): WKWebView {
        val existing = webView
        if (existing != null && isBooted) {
            return existing
        }
        suspendCancellableCoroutine { cont: CancellableContinuation<Unit> ->
            dispatch_async(dispatch_get_main_queue()) {
                if (isClosed) {
                    if (cont.isActive) {
                        cont.resumeWithException(DynamoException(this, "IosWkWebViewWasmTransport closed"))
                    }
                    return@dispatch_async
                }
                val view = webView ?: createWebViewOnMainThread().also { webView = it }
                if (isBooted) {
                    if (cont.isActive) cont.resume(Unit)
                    return@dispatch_async
                }
                bootContinuation = cont
                val url = NSURL.URLWithString(WkWebViewBootstrapScript.BOOT_URL)!!
                view.loadRequest(NSURLRequest.requestWithURL(url))
            }
        }
        return webView ?: throw DynamoException(this, "WKWebView initialization failed")
    }

    private fun createWebViewOnMainThread(): WKWebView {
        val sh = SchemeHandler().also { schemeHandler = it }
        val mh = MessageHandler().also { messageHandler = it }
        val nd = NavigationDelegate().also { navigationDelegate = it }

        val config = WKWebViewConfiguration()
        config.websiteDataStore = WKWebsiteDataStore.nonPersistentDataStore()
        config.setURLSchemeHandler(sh, forURLScheme = WkWebViewBootstrapScript.SCHEME)
        config.userContentController.addScriptMessageHandlerWithReply(
            scriptMessageHandlerWithReply = mh,
            contentWorld = WKContentWorld.pageWorld,
            name = WkWebViewBootstrapScript.MESSAGE_HANDLER_NAME
        )

        val view = WKWebView(frame = CGRectMake(0.0, 0.0, 1.0, 1.0), configuration = config)
        view.alpha = 0.01
        view.userInteractionEnabled = false
        view.accessibilityElementsHidden = true
        view.navigationDelegate = nd
        WkWebViewWasmHostAttachment.resolveHostView()?.addSubview(view)
        return view
    }

    private suspend fun readLockdownPreference(view: WKWebView): Boolean =
        suspendCancellableCoroutine { cont ->
            dispatch_async(dispatch_get_main_queue()) {
                val prefs = view.configuration.defaultWebpagePreferences
                val selector = NSSelectorFromString("isLockdownModeEnabled")
                val enabled = if (prefs.respondsToSelector(selector)) {
                    prefs.lockdownModeEnabled
                } else {
                    false
                }
                if (cont.isActive) cont.resume(enabled)
            }
        }

    private suspend fun callAsyncJs(
        view: WKWebView,
        functionBody: String,
        arguments: Map<Any?, *>?
    ): Any? = suspendCancellableCoroutine { cont ->
        dispatch_async(dispatch_get_main_queue()) {
            if (isClosed) {
                if (cont.isActive) {
                    cont.resumeWithException(DynamoException(this, "IosWkWebViewWasmTransport closed"))
                }
                return@dispatch_async
            }
            view.callAsyncJavaScript(
                functionBody = functionBody,
                arguments = arguments,
                inFrame = null,
                inContentWorld = WKContentWorld.pageWorld
            ) { result, error ->
                if (!cont.isActive) return@callAsyncJavaScript
                if (error != null) {
                    cont.resumeWithException(
                        DynamoException(error, "WKWebView JS error: ${error.localizedDescription}")
                    )
                } else {
                    cont.resume(result)
                }
            }
        }
    }

    private fun registerArenaPayload(bytes: ByteArray): String {
        val token = "slice_${nextPayloadToken++}"
        arenaPayloads[token] = byteArrayToNSData(bytes)
        return token
    }

    private fun buildExportMetaMap(artifact: WasmModuleArtifact): Map<Any?, Any?> = buildMap {
        for (fn in artifact.functions) {
            val firstType = fn.declaration.params.firstOrNull()?.type
            val passArenaParam = firstType != null && !firstType.isPrimitiveNumeric() && firstType != DynamoType.Str
            put(
                fn.exportName,
                mapOf(
                    "paramKinds" to fn.paramKinds.map { it.name },
                    "passArenaParam" to passArenaParam
                )
            )
        }
    }

    private fun byteArrayToNSData(bytes: ByteArray): NSData {
        if (bytes.isEmpty()) return NSData.data()
        return bytes.usePinned { pinned ->
            NSData.dataWithBytes(bytes = pinned.addressOf(0), length = bytes.size.convert())
        }
    }

    private fun byteArrayToBase64(bytes: ByteArray): String {
        if (bytes.isEmpty()) return ""
        return byteArrayToNSData(bytes).base64EncodedStringWithOptions(0u)
    }

    private fun base64ToByteArray(base64: String): ByteArray {
        if (base64.isEmpty()) return ByteArray(0)
        val data = NSData.create(base64EncodedString = base64, options = 0u)
            ?: throw DynamoException(base64, "Invalid base64 payload returned from WKWebView")
        val len = data.length.toInt()
        if (len == 0) return ByteArray(0)
        val out = ByteArray(len)
        val src = data.bytes ?: return ByteArray(0)
        out.usePinned { pinned ->
            memcpy(pinned.addressOf(0), src, len.convert())
        }
        return out
    }

    private fun readBridgeBool(value: Any?): Boolean = when (value) {
        is Boolean -> value
        is NSNumber -> value.boolValue
        is Number -> value.toInt() != 0
        else -> false
    }

    private fun readBridgeInt(value: Any?): Int = when (value) {
        is Int -> value
        is Number -> value.toInt()
        is NSNumber -> value.intValue
        else -> 0
    }

    private fun checkOpen() {
        if (isClosed) {
            throw DynamoException(this, "IosWkWebViewWasmTransport has been closed")
        }
    }
}
