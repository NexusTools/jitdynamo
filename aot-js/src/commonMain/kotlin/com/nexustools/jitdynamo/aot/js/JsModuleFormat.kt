package com.nexustools.jitdynamo.aot.js

/**
 * Output module format produced by [JsSourceEmitter].
 */
enum class JsModuleFormat {
    /** ES module format (`export function ...` / `export class ...`). */
    ESM,

    /** CommonJS format (`module.exports = ...`). */
    COMMONJS,

    /** Self-contained strict-mode factory body suitable for `new Function("__dynamoRuntime", body)`. */
    FUNCTION_FACTORY
}
