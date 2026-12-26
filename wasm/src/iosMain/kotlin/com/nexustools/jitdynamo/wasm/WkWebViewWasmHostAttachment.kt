package com.nexustools.jitdynamo.wasm

import kotlinx.cinterop.ExperimentalForeignApi
import platform.UIKit.UIApplication
import platform.UIKit.UISceneActivationStateForegroundActive
import platform.UIKit.UIView
import platform.UIKit.UIWindow
import platform.UIKit.UIWindowScene

/**
 * Host view attachment helper for the hidden iOS/iPadOS `WKWebView` WebAssembly execution host.
 * Callers may explicitly bind a [UIView] or [UIWindow], or rely on automatic resolution of the
 * active [UIWindowScene] `keyWindow`.
 */
object WkWebViewWasmHostAttachment {
    private var attachedView: UIView? = null
    private var attachedWindow: UIWindow? = null

    fun attachToContainerView(view: UIView) {
        attachedWindow = null
        attachedView = view
    }

    fun attachToWindow(window: UIWindow) {
        attachedView = null
        attachedWindow = window
    }

    fun clearAttachment() {
        attachedView = null
        attachedWindow = null
    }

    @OptIn(ExperimentalForeignApi::class)
    internal fun resolveHostView(): UIView? {
        attachedView?.let { return it }
        attachedWindow?.let { return it }

        val scenes = UIApplication.sharedApplication.connectedScenes
        var fallbackWindow: UIWindow? = null
        for (scene in scenes) {
            val windowScene = scene as? UIWindowScene ?: continue
            val keyWin = windowScene.keyWindow
            if (windowScene.activationState == UISceneActivationStateForegroundActive && keyWin != null) {
                return keyWin
            }
            if (fallbackWindow == null && keyWin != null) {
                fallbackWindow = keyWin
            }
        }
        return fallbackWindow ?: UIApplication.sharedApplication.keyWindow
    }
}
