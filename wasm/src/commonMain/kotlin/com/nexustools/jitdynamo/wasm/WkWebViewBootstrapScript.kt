package com.nexustools.jitdynamo.wasm

import com.nexustools.jitdynamo.ir.DynamoOpcode

/**
 * Self-contained JavaScript/HTML WebAssembly host runtime served inside iOS/iPadOS `WKWebView`
 * from the single same-origin `dynamo-wasm://host` scheme and reusable standalone inside
 * NodeJS/browser tests.
 *
 * The runtime implements every `dynamo:*` import emitted by [WasmIrCompiler] (handle table,
 * strings, byte blobs, objects, arrays, closures, cells, environments, inline caches, dynamic
 * operators, exception matching, linear-memory access, host syscalls, and the loop-fuel watchdog)
 * so intra-plugin code runs synchronously inside JavaScriptCore with zero IPC round-trips, and
 * drives cooperative `HOST_SYSCALL` continuations through `invokeExportAsync`.
 */
object WkWebViewBootstrapScript {
    const val SCHEME: String = "dynamo-wasm"
    const val HOST_ORIGIN: String = "dynamo-wasm://host"
    const val BOOT_URL: String = "dynamo-wasm://host/boot/index.html"
    const val WASM_URL_PREFIX: String = "dynamo-wasm://host/wasm/"
    const val ARENA_URL_PREFIX: String = "dynamo-wasm://host/arena/"
    const val POOLS_URL_PREFIX: String = "dynamo-wasm://host/pools/"
    const val MESSAGE_HANDLER_NAME: String = "dynamoWasm"

    private const val OPCODE_NAMES_PLACEHOLDER = "__DYNAMO_OPCODE_NAMES_JSON__"

    private val runtimeSource: String by lazy {
        val names = DynamoOpcode.entries.joinToString(prefix = "[", postfix = "]", separator = ",") { "\"${it.name}\"" }
        JS_RUNTIME_SOURCE.replace(OPCODE_NAMES_PLACEHOLDER, names)
    }

    fun bootstrapJsSource(): String = runtimeSource

    fun bootstrapHtmlSource(): String = buildString(runtimeSource.length + 256) {
        append("<!DOCTYPE html><html><head><meta charset=\"utf-8\">")
        append("<title>Dynamo WASM Host</title></head><body><script>")
        append(runtimeSource)
        append("if(typeof window!=='undefined'&&window.webkit&&window.webkit.messageHandlers&&window.webkit.messageHandlers.")
        append(MESSAGE_HANDLER_NAME)
        append("){window.webkit.messageHandlers.")
        append(MESSAGE_HANDLER_NAME)
        append(".postMessage({type:'bootReady'});}")
        append("</script></body></html>")
    }

    /**
     * Serializes the constant pools, inline-cache descriptors, and per-function metadata of
     * [artifact] into the JSON document consumed by the JavaScript runtime's `seedPools`.
     */
    fun buildPoolsJson(artifact: WasmModuleArtifact): String = WasmPoolsJsonWriter.write(artifact)

    private const val JS_RUNTIME_SOURCE: String = """(function() {
  'use strict';

  const OPCODE_NAMES = __DYNAMO_OPCODE_NAMES_JSON__;

  const MIN_WASM_PROBE = new Uint8Array([0x00, 0x61, 0x73, 0x6d, 0x01, 0x00, 0x00, 0x00]);
  const SIMD_WASM_PROBE = new Uint8Array([
    0x00, 0x61, 0x73, 0x6d, 0x01, 0x00, 0x00, 0x00,
    0x01, 0x04, 0x01, 0x60, 0x00, 0x00,
    0x03, 0x02, 0x01, 0x00,
    0x0a, 0x17, 0x01, 0x15, 0x00, 0xfd, 0x0c,
    0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0,
    0x1a, 0x0b
  ]);

  const erfBuf = new ArrayBuffer(8);
  const erfDv = new DataView(erfBuf);

  function fdlibmErf(x) {
    if (Number.isNaN(x)) return x;
    if (x === 0.0) return x;
    const ax = Math.abs(x);
    if (ax < 0.84375) {
      if (ax < 3.725290298461914e-9) {
        if (ax < 1.3877787807814457e-17) {
          return 0.125 * (8.0 * x + 1.02703333676410069053e+00 * x);
        }
        return x + 1.28379167095512586316e-01 * x;
      }
      const z = x * x;
      const r = 1.28379167095512558561e-01 + z * (-3.25042107247001499370e-01 + z * (-2.84817495755985104766e-02 + z * (-5.77027029648944159157e-03 + z * -2.37630166566501626084e-05)));
      const s = 1.0 + z * (3.97917223959155352819e-01 + z * (6.50222499887672944485e-02 + z * (5.08130628187576562776e-03 + z * (1.32494738004321644526e-04 + z * -3.96022827877536812320e-06))));
      return x + x * (r / s);
    }
    if (ax < 1.25) {
      const s2 = ax - 1.0;
      const p = -2.36211856075265944077e-03 + s2 * (4.14856118683748331666e-01 + s2 * (-3.72207876035701323847e-01 + s2 * (3.18346619901161753674e-01 + s2 * (-1.10894694282396677476e-01 + s2 * (3.54783043256182359371e-02 + s2 * -2.16637559486879084300e-03)))));
      const q = 1.0 + s2 * (1.06420880400844228286e-01 + s2 * (5.40397917702171048935e-01 + s2 * (7.18286544141962662868e-02 + s2 * (1.26171219808761642112e-01 + s2 * (1.36370839120290507362e-02 + s2 * 1.19844998467991074170e-02)))));
      const r = 8.45062911510467529297e-01 + p / q;
      return x >= 0.0 ? r : -r;
    }
    if (ax < 6.0) {
      const s = 1.0 / (ax * ax);
      let rPoly;
      let sPoly;
      if (ax < 2.857142857142857) {
        rPoly = -9.86494403484714822705e-03 + s * (-6.93858572707181764372e-01 + s * (-1.05586262253232909814e+01 + s * (-6.23753324503260060396e+01 + s * (-1.62396669462573470355e+02 + s * (-1.84605092906711035994e+02 + s * (-8.12874355063065934246e+01 + s * -9.81432934416914548592e+00))))));
        sPoly = 1.0 + s * (1.96512716674392571292e+01 + s * (1.37657754143519042600e+02 + s * (4.34565877475229228821e+02 + s * (6.45387271733267880336e+02 + s * (4.29008140027567833386e+02 + s * (1.08635005541779435134e+02 + s * (6.57024977031928170135e+00 + s * -6.04244152148580987438e-02)))))));
      } else {
        rPoly = -9.86494292470009928597e-03 + s * (-7.99283237680523006574e-01 + s * (-1.77579549177547519889e+01 + s * (-1.60636384855821916062e+02 + s * (-6.37566443368389627722e+02 + s * (-1.02509513161107724954e+03 + s * -4.83519191608651397019e+02)))));
        sPoly = 1.0 + s * (3.03380607434824582924e+01 + s * (3.25792512996573918826e+02 + s * (1.53672958608443695994e+03 + s * (3.19985821950859553908e+03 + s * (2.55305040643316442583e+03 + s * (4.74528541206955367215e+02 + s * -2.24409524465858183362e+01))))));
      }
      erfDv.setFloat64(0, ax, true);
      erfDv.setUint32(0, 0, true);
      const z = erfDv.getFloat64(0, true);
      const r = Math.exp(-z * z - 0.5625) * Math.exp((z - ax) * (z + ax) + rPoly / sPoly);
      const res = 1.0 - r / ax;
      return x >= 0.0 ? res : -res;
    }
    return x >= 0.0 ? 1.0 : -1.0;
  }

  const VELTKAMP_SPLIT = 134217729.0;
  const SCALE_UP = 1.3407807929942597e154;
  const SCALE_DOWN = 7.458340731200207e-155;

  function fmaUnscaled(a, b, c) {
    const p = a * b;
    const ca = VELTKAMP_SPLIT * a;
    const aHi = ca - (ca - a);
    const aLo = a - aHi;
    const cb = VELTKAMP_SPLIT * b;
    const bHi = cb - (cb - b);
    const bLo = b - bHi;
    const pErr = ((aHi * bHi - p) + aHi * bLo + aLo * bHi) + aLo * bLo;
    const s = p + c;
    const v = s - p;
    const sErr = (p - (s - v)) + (c - v);
    return s + (pErr + sErr);
  }

  function exactFma(a, b, c) {
    if (Number.isNaN(a) || Number.isNaN(b) || Number.isNaN(c)) return Number.NaN;
    if (!Number.isFinite(a) || !Number.isFinite(b)) {
      if (a === Infinity || a === -Infinity || b === Infinity || b === -Infinity) {
        return (a * b) + c;
      }
    }
    if (c === Infinity || c === -Infinity) return c;
    if (a === 0.0 || b === 0.0) return (a * b) + c;
    const absA = Math.abs(a);
    const absB = Math.abs(b);
    const absC = Math.abs(c);
    const needsScale = absA > 1e150 || absB > 1e150 || absC > 1e290 || absA < 1e-150 || absB < 1e-150;
    if (!needsScale) return fmaUnscaled(a, b, c);

    let sa = a;
    let sb = b;
    let sc = c;
    let shiftExp = 0;
    if (absA > 1e150) {
      sa *= SCALE_DOWN;
      shiftExp += 512;
    } else if (absA < 1e-150) {
      sa *= SCALE_UP;
      shiftExp -= 512;
    }
    if (absB > 1e150) {
      sb *= SCALE_DOWN;
      shiftExp += 512;
    } else if (absB < 1e-150) {
      sb *= SCALE_UP;
      shiftExp -= 512;
    }
    if (shiftExp > 0) {
      sc *= SCALE_DOWN;
      if (shiftExp > 512) sc *= SCALE_DOWN;
    } else if (shiftExp < 0) {
      if (absC < 1e150) {
        sc *= SCALE_UP;
        if (shiftExp < -512) {
          if (Math.abs(sc) < 1e150) {
            sc *= SCALE_UP;
          } else {
            return c;
          }
        }
      } else {
        return c;
      }
    }
    let res = fmaUnscaled(sa, sb, sc);
    let rem = shiftExp;
    while (rem >= 512) {
      res *= SCALE_UP;
      rem -= 512;
    }
    while (rem <= -512) {
      res *= SCALE_DOWN;
      rem += 512;
    }
    return res;
  }

  const mathImports = {
    rem: (a, b) => a % b,
    fmod: (a, b) => a % b,
    exp: Math.exp,
    expm1: Math.expm1,
    log: Math.log,
    log1p: Math.log1p,
    pow: Math.pow,
    sin: Math.sin,
    cos: Math.cos,
    tanh: Math.tanh,
    sinh: Math.sinh,
    cosh: Math.cosh,
    atan2: Math.atan2,
    hypot: Math.hypot,
    erf: fdlibmErf,
    fma: exactFma
  };

  const modules = new Map();

  function probeWasmAvailability() {
    const supportsWorker = typeof Worker === 'function';
    if (typeof WebAssembly !== 'object' || WebAssembly === null ||
        typeof WebAssembly.Module !== 'function' || typeof WebAssembly.Instance !== 'function') {
      return {
        status: 'UNAVAILABLE_LOCKDOWN_MODE',
        supportsSimd: false,
        supportsWorker: supportsWorker,
        detail: 'WebAssembly API unavailable (Lockdown Mode or disabled JIT)'
      };
    }
    try {
      const mod = new WebAssembly.Module(MIN_WASM_PROBE);
      new WebAssembly.Instance(mod, {});
    } catch (err) {
      return {
        status: 'UNAVAILABLE_LOCKDOWN_MODE',
        supportsSimd: false,
        supportsWorker: supportsWorker,
        detail: 'WebAssembly minimal module probe failed: ' + (err && err.message ? err.message : String(err))
      };
    }
    let supportsSimd = false;
    try {
      if (typeof WebAssembly.validate === 'function') {
        supportsSimd = Boolean(WebAssembly.validate(SIMD_WASM_PROBE));
      }
    } catch (_e) {
      supportsSimd = false;
    }
    return {
      status: 'AVAILABLE',
      supportsSimd: supportsSimd,
      supportsWorker: supportsWorker,
      detail: 'WebAssembly JIT active'
    };
  }

  function toUint8Array(input) {
    if (input instanceof Uint8Array) return input;
    if (input instanceof ArrayBuffer) return new Uint8Array(input);
    if (ArrayBuffer.isView(input)) return new Uint8Array(input.buffer, input.byteOffset, input.byteLength);
    if (Array.isArray(input)) return new Uint8Array(input);
    throw new TypeError('Expected Uint8Array, ArrayBuffer, or byte array');
  }

  function uint8ToBase64(u8) {
    if (u8.length === 0) return '';
    if (typeof Buffer === 'function') {
      return Buffer.from(u8.buffer, u8.byteOffset, u8.byteLength).toString('base64');
    }
    let bin = '';
    const chunk = 0x8000;
    for (let i = 0; i < u8.length; i += chunk) {
      const sub = u8.subarray(i, Math.min(i + chunk, u8.length));
      bin += String.fromCharCode.apply(null, sub);
    }
    return btoa(bin);
  }

  function base64ToUint8(b64) {
    if (!b64 || b64.length === 0) return new Uint8Array(0);
    if (typeof Buffer === 'function') {
      const buf = Buffer.from(b64, 'base64');
      return new Uint8Array(buf.buffer, buf.byteOffset, buf.byteLength);
    }
    const bin = atob(b64);
    const out = new Uint8Array(bin.length);
    for (let i = 0; i < bin.length; i++) {
      out[i] = bin.charCodeAt(i) & 0xff;
    }
    return out;
  }

  function ensureMemoryCapacity(entry, minBytes) {
    const curBytes = entry.memory.buffer.byteLength;
    if (minBytes <= curBytes) return;
    const neededPages = Math.ceil(minBytes / 65536);
    const curPages = curBytes >>> 16;
    const delta = neededPages - curPages;
    if (delta > 0) {
      entry.memory.grow(delta);
    }
  }

  function requireModule(moduleId) {
    const entry = modules.get(moduleId);
    if (!entry) {
      throw new Error('Unknown or disposed remote WASM module: ' + moduleId);
    }
    return entry;
  }

  function createEmptyPools() {
    return {
      stringPool: [],
      symbolPool: [],
      byteBlobPool: [],
      typePool: [],
      icDescriptors: [],
      functions: []
    };
  }

  function applyPoolsToEntry(entry, poolsOrJson) {
    if (!poolsOrJson) return;
    const pools = typeof poolsOrJson === 'string' ? JSON.parse(poolsOrJson) : poolsOrJson;
    entry.pools = {
      stringPool: Array.isArray(pools.stringPool) ? pools.stringPool : [],
      symbolPool: Array.isArray(pools.symbolPool) ? pools.symbolPool : [],
      byteBlobPool: Array.isArray(pools.byteBlobPool) ? pools.byteBlobPool : [],
      typePool: Array.isArray(pools.typePool) ? pools.typePool : [],
      icDescriptors: Array.isArray(pools.icDescriptors) ? pools.icDescriptors : [],
      functions: Array.isArray(pools.functions) ? pools.functions : []
    };
    entry.functionById.clear();
    entry.functionByName.clear();
    for (let i = 0; i < entry.pools.functions.length; i++) {
      const fnMeta = entry.pools.functions[i];
      if (!fnMeta) continue;
      if (fnMeta.id) entry.functionById.set(fnMeta.id, fnMeta);
      if (fnMeta.name && !entry.functionByName.has(fnMeta.name)) {
        entry.functionByName.set(fnMeta.name, fnMeta);
      }
      if (fnMeta.exportName && !entry.exportMeta[fnMeta.exportName]) {
        entry.exportMeta[fnMeta.exportName] = {
          paramKinds: fnMeta.paramKinds || [],
          returnKind: fnMeta.returnKind || null,
          passArenaParam: Boolean(fnMeta.passArenaParam)
        };
      }
    }
  }

  function seedPools(moduleId, poolsOrJson) {
    const entry = requireModule(moduleId);
    applyPoolsToEntry(entry, poolsOrJson);
  }

  function intern(entry, value) {
    if (value === null || value === undefined) return 0;
    entry.handles.push(value);
    return entry.handles.length - 1;
  }

  function getHandle(entry, handle) {
    const h = handle | 0;
    if (h <= 0 || h >= entry.handles.length) return null;
    return entry.handles[h];
  }

  function takeStagedArgs(entry) {
    if (entry.argStaging.length === 0) return [];
    const out = entry.argStaging.slice();
    entry.argStaging.length = 0;
    return out;
  }

  function signalError(entry, err) {
    const errObj = err instanceof Error ? err : new Error(String(err));
    entry.pendingError = errObj;
    const h = intern(entry, errObj);
    if (entry.exports && entry.exports.__set_exc_state) {
      entry.exports.__set_exc_state(1, h | 0);
    }
    return h;
  }

  function toNum(v) {
    if (typeof v === 'number') return v;
    if (typeof v === 'bigint') return Number(v);
    if (typeof v === 'boolean') return v ? 1 : 0;
    if (v === null || v === undefined) return 0;
    const n = Number(v);
    return Number.isNaN(n) ? 0 : n;
  }

  function toI32(v) {
    return toNum(v) | 0;
  }

  function toI64BigInt(v) {
    if (typeof v === 'bigint') return BigInt.asIntN(64, v);
    if (typeof v === 'number') return BigInt.asIntN(64, BigInt(Math.trunc(Number.isFinite(v) ? v : 0)));
    if (typeof v === 'boolean') return v ? 1n : 0n;
    if (v === null || v === undefined) return 0n;
    try { return BigInt.asIntN(64, BigInt(v)); } catch (_e) { return 0n; }
  }

  function toTruthy(v) {
    return Boolean(v);
  }

  function simpleTypeName(fullName) {
    if (!fullName) return '';
    const dot = fullName.lastIndexOf('.');
    const slash = fullName.lastIndexOf('/');
    const idx = Math.max(dot, slash);
    return idx >= 0 ? fullName.slice(idx + 1) : fullName;
  }

  function matchesException(val, fqn) {
    if (!fqn) return true;
    const targetSimple = simpleTypeName(fqn);
    if (targetSimple === 'Throwable' || targetSimple === 'Exception' || targetSimple === 'Error' || targetSimple === 'Any') {
      return true;
    }
    if (val === null || val === undefined) return false;
    const candidates = [];
    if (typeof val === 'object') {
      if (val.typeName) candidates.push(String(val.typeName));
      if (val.name) candidates.push(String(val.name));
      if (val.constructor && val.constructor.name) candidates.push(String(val.constructor.name));
    } else {
      candidates.push(typeof val);
    }
    for (let i = 0; i < candidates.length; i++) {
      const c = candidates[i];
      if (c === fqn || c === targetSimple || simpleTypeName(c) === targetSimple) return true;
    }
    return false;
  }

  function byteScaleFromImm(immLong) {
    return Number(BigInt(immLong) & 0xFFn) | 0;
  }

  function readByteOffset(idxOrOff, immLong) {
    const scale = byteScaleFromImm(immLong);
    const eff = scale > 0 ? scale : 1;
    return Number(BigInt(idxOrOff)) * eff;
  }

  function readArrayIndex(idxOrOff, immLong, elemBytes) {
    const scale = byteScaleFromImm(immLong);
    const n = Number(BigInt(idxOrOff));
    if (scale === 0 || scale === elemBytes) return n | 0;
    if (scale === 1) return Math.trunc(n / elemBytes);
    return Math.trunc((n * scale) / elemBytes);
  }

  function asDataView(target) {
    if (target instanceof Uint8Array) return new DataView(target.buffer, target.byteOffset, target.byteLength);
    if (ArrayBuffer.isView(target)) return new DataView(target.buffer, target.byteOffset, target.byteLength);
    if (target instanceof ArrayBuffer) return new DataView(target);
    return null;
  }

  function marshalValueForKind(entry, raw, kind) {
    if (kind === 'I64') return toI64BigInt(raw);
    if (kind === 'F64') return toNum(raw);
    if (kind === 'F32') return Math.fround(toNum(raw));
    if (kind === 'REF') return intern(entry, raw);
    return toI32(raw);
  }

  function unmarshalValueForKind(entry, raw, kind) {
    if (!kind) return undefined;
    if (kind === 'REF') return getHandle(entry, raw | 0);
    if (kind === 'I64') {
      if (typeof raw === 'bigint') {
        const minSafe = BigInt(Number.MIN_SAFE_INTEGER);
        const maxSafe = BigInt(Number.MAX_SAFE_INTEGER);
        return (raw >= minSafe && raw <= maxSafe) ? Number(raw) : raw;
      }
      return toNum(raw);
    }
    return raw;
  }

  function invokeLocalExport(entry, fnMeta, args, receiver, captures) {
    const fn = entry.exports ? entry.exports[fnMeta.exportName] : null;
    if (typeof fn !== 'function') {
      throw new Error("WASM export '" + fnMeta.exportName + "' not found in module '" + entry.moduleId + "'");
    }
    const kinds = fnMeta.paramKinds || [];
    const marshaled = new Array(kinds.length);
    for (let i = 0; i < kinds.length; i++) {
      marshaled[i] = marshalValueForKind(entry, i < args.length ? args[i] : null, kinds[i]);
    }
    entry.receiverStack.push(receiver !== undefined ? receiver : null);
    entry.capturesStack.push(captures || []);
    try {
      const raw = fn.apply(undefined, marshaled);
      return unmarshalValueForKind(entry, raw, fnMeta.returnKind);
    } finally {
      entry.receiverStack.pop();
      entry.capturesStack.pop();
    }
  }

  function createImportObject(entry) {
    function guarded(defaultVal, fn) {
      try {
        return fn();
      } catch (err) {
        signalError(entry, err);
        return defaultVal;
      }
    }

    function readProp(obj, name) {
      if (obj === null || obj === undefined) return null;
      return obj[name];
    }

    function writeProp(obj, name, val) {
      if (obj === null || obj === undefined) return;
      obj[name] = val;
    }

    function lookupSymbol(symIdx) {
      const syms = entry.pools.symbolPool;
      return (symIdx >= 0 && symIdx < syms.length) ? syms[symIdx] : '';
    }

    function lookupString(strIdx) {
      const strs = entry.pools.stringPool;
      return (strIdx >= 0 && strIdx < strs.length) ? strs[strIdx] : '';
    }

    function lookupIcName(icId) {
      const ics = entry.pools.icDescriptors;
      return (icId >= 0 && icId < ics.length) ? ics[icId].slotName : '';
    }

    const dynamoImports = {
      const_str: function(idx) {
        return intern(entry, lookupString(idx | 0));
      },
      const_bytes: function(idx) {
        const blobs = entry.pools.byteBlobPool;
        const b64 = (idx >= 0 && idx < blobs.length) ? blobs[idx] : '';
        return intern(entry, base64ToUint8(b64));
      },
      load_regex: function(fnIdx, constIdx) {
        const fnMeta = entry.pools.functions[fnIdx | 0];
        const desc = fnMeta && fnMeta.regexDescriptors ? fnMeta.regexDescriptors[constIdx | 0] : null;
        if (!desc) return 0;
        return guarded(0, function() {
          return intern(entry, new RegExp(desc.pattern || '', desc.flags || ''));
        });
      },
      load_template: function(fnIdx, constIdx) {
        const fnMeta = entry.pools.functions[fnIdx | 0];
        const tpl = fnMeta && fnMeta.formatTemplates ? fnMeta.formatTemplates[constIdx | 0] : null;
        return intern(entry, tpl);
      },
      load_precompiled: function(fnIdx, constIdx) {
        const fnMeta = entry.pools.functions[fnIdx | 0];
        const art = fnMeta && fnMeta.precompiledArtifacts ? fnMeta.precompiledArtifacts[constIdx | 0] : null;
        return intern(entry, art);
      },
      load_this: function() {
        const st = entry.receiverStack;
        return intern(entry, st.length > 0 ? st[st.length - 1] : null);
      },
      load_capture: function(capIdx) {
        const st = entry.capturesStack;
        const caps = st.length > 0 ? st[st.length - 1] : null;
        if (!caps || capIdx < 0 || capIdx >= caps.length) return 0;
        return intern(entry, caps[capIdx]);
      },
      box_bool: function(v) {
        return intern(entry, (v | 0) !== 0);
      },
      box_i32: function(v, tag) {
        const x = v | 0;
        const t = tag | 0;
        if (t === 1) return intern(entry, (x << 24) >> 24);
        if (t === 2) return intern(entry, x & 0xFF);
        if (t === 3) return intern(entry, (x << 16) >> 16);
        return intern(entry, x);
      },
      box_i64: function(v) {
        const minSafe = BigInt(Number.MIN_SAFE_INTEGER);
        const maxSafe = BigInt(Number.MAX_SAFE_INTEGER);
        return intern(entry, (v >= minSafe && v <= maxSafe) ? Number(v) : v);
      },
      box_f32: function(v) {
        return intern(entry, Math.fround(v));
      },
      box_f64: function(v) {
        return intern(entry, v);
      },
      unbox_i32: function(h) {
        return toI32(getHandle(entry, h));
      },
      unbox_i64: function(h) {
        return toI64BigInt(getHandle(entry, h));
      },
      unbox_f64: function(h) {
        return toNum(getHandle(entry, h));
      },
      to_bool: function(h) {
        return toTruthy(getHandle(entry, h)) ? 1 : 0;
      },
      dyn_binary: function(opcodeOrd, lhsH, rhsH) {
        return guarded(0, function() {
          const op = OPCODE_NAMES[opcodeOrd | 0] || '';
          const a = getHandle(entry, lhsH);
          const b = getHandle(entry, rhsH);
          let res;
          if (op === 'DYN_ADD') res = (typeof a === 'string' || typeof b === 'string') ? String(a) + String(b) : toNum(a) + toNum(b);
          else if (op === 'DYN_SUB') res = toNum(a) - toNum(b);
          else if (op === 'DYN_MUL') res = toNum(a) * toNum(b);
          else if (op === 'DYN_DIV') res = toNum(a) / toNum(b);
          else if (op === 'DYN_MOD') res = toNum(a) % toNum(b);
          else if (op === 'DYN_POW') res = Math.pow(toNum(a), toNum(b));
          else if (op === 'DYN_BIT_AND') res = toI32(a) & toI32(b);
          else if (op === 'DYN_BIT_OR') res = toI32(a) | toI32(b);
          else if (op === 'DYN_BIT_XOR') res = toI32(a) ^ toI32(b);
          else if (op === 'DYN_SHL') res = toI32(a) << toI32(b);
          else if (op === 'DYN_SHR') res = toI32(a) >> toI32(b);
          else if (op === 'DYN_USHR') res = toI32(a) >>> toI32(b);
          else res = null;
          return intern(entry, res);
        });
      },
      dyn_compare: function(opcodeOrd, lhsH, rhsH) {
        return guarded(0, function() {
          const op = OPCODE_NAMES[opcodeOrd | 0] || '';
          const a = getHandle(entry, lhsH);
          const b = getHandle(entry, rhsH);
          let res;
          if (op === 'DYN_EQ') res = a == b;
          else if (op === 'DYN_NE') res = a != b;
          else if (op === 'DYN_STRICT_EQ') res = a === b;
          else if (op === 'DYN_STRICT_NE') res = a !== b;
          else if (op === 'DYN_LT') res = a < b;
          else if (op === 'DYN_LE') res = a <= b;
          else if (op === 'DYN_GT') res = a > b;
          else if (op === 'DYN_GE') res = a >= b;
          else if (op === 'DYN_SPACESHIP') res = a < b ? -1 : (a > b ? 1 : 0);
          else res = false;
          return intern(entry, res);
        });
      },
      dyn_unary: function(opcodeOrd, h) {
        return guarded(0, function() {
          const op = OPCODE_NAMES[opcodeOrd | 0] || '';
          const a = getHandle(entry, h);
          let res;
          if (op === 'DYN_NEG') res = -toNum(a);
          else if (op === 'DYN_POS') res = +toNum(a);
          else if (op === 'DYN_BIT_NOT') res = ~toI32(a);
          else if (op === 'DYN_NOT') res = !toTruthy(a);
          else res = a;
          return intern(entry, res);
        });
      },
      dyn_concat: function(lhsH, rhsH) {
        const a = getHandle(entry, lhsH);
        const b = getHandle(entry, rhsH);
        return intern(entry, (a === null || a === undefined ? '' : String(a)) + (b === null || b === undefined ? '' : String(b)));
      },
      typeof: function(h) {
        const v = getHandle(entry, h);
        if (v === null || v === undefined) return intern(entry, 'undefined');
        return intern(entry, typeof v);
      },
      instanceof: function(valH, targetH, symIdx) {
        const val = getHandle(entry, valH);
        const target = getHandle(entry, targetH);
        if (typeof target === 'function') return (val instanceof target) ? 1 : 0;
        const typeName = symIdx >= 0 ? lookupSymbol(symIdx) : null;
        return matchesException(val, typeName) ? 1 : 0;
      },
      cast: function(valH, _typeIdx) {
        return valH | 0;
      },
      guard_type: function(valH, typeIdx) {
        const desc = entry.pools.typePool[typeIdx | 0];
        if (!desc) return 1;
        const val = getHandle(entry, valH);
        const kind = desc.kind;
        if (kind === 'Dynamic' || kind === 'Any') return 1;
        if (kind === 'Str') return typeof val === 'string' ? 1 : 0;
        if (kind === 'Bool') return typeof val === 'boolean' ? 1 : 0;
        if (kind === 'I32' || kind === 'I64' || kind === 'F32' || kind === 'F64' || kind === 'I8' || kind === 'U8' || kind === 'I16') {
          return typeof val === 'number' || typeof val === 'bigint' ? 1 : 0;
        }
        return val !== null && val !== undefined ? 1 : 0;
      },
      new_object: function(symIdx) {
        const obj = Object.create(null);
        if (symIdx >= 0) {
          obj.__className = lookupSymbol(symIdx);
        }
        return intern(entry, obj);
      },
      get_field: function(objH, symIdx) {
        return intern(entry, readProp(getHandle(entry, objH), lookupSymbol(symIdx)));
      },
      set_field: function(objH, symIdx, valH) {
        writeProp(getHandle(entry, objH), lookupSymbol(symIdx), getHandle(entry, valH));
      },
      get_prop_ic: function(objH, icId) {
        return intern(entry, readProp(getHandle(entry, objH), lookupIcName(icId)));
      },
      set_prop_ic: function(objH, icId, valH) {
        writeProp(getHandle(entry, objH), lookupIcName(icId), getHandle(entry, valH));
      },
      get_index: function(objH, idxH) {
        const obj = getHandle(entry, objH);
        const idx = getHandle(entry, idxH);
        if (obj === null || obj === undefined) return 0;
        return intern(entry, obj[idx]);
      },
      set_index: function(objH, idxH, valH) {
        const obj = getHandle(entry, objH);
        const idx = getHandle(entry, idxH);
        if (obj === null || obj === undefined) return;
        obj[idx] = getHandle(entry, valH);
      },
      delete_prop: function(objH, symIdx) {
        const obj = getHandle(entry, objH);
        if (obj === null || obj === undefined) return 0;
        return delete obj[lookupSymbol(symIdx)] ? 1 : 0;
      },
      delete_index: function(objH, idxH) {
        const obj = getHandle(entry, objH);
        const idx = getHandle(entry, idxH);
        if (obj === null || obj === undefined) return 0;
        return delete obj[idx] ? 1 : 0;
      },
      get_static: function(symIdx) {
        return intern(entry, entry.statics[lookupSymbol(symIdx)]);
      },
      set_static: function(symIdx, valH) {
        entry.statics[lookupSymbol(symIdx)] = getHandle(entry, valH);
      },
      alloc_cell: function(initH) {
        return intern(entry, { __dynamoCell: true, value: getHandle(entry, initH) });
      },
      load_cell: function(cellH) {
        const cell = getHandle(entry, cellH);
        return intern(entry, cell && cell.__dynamoCell ? cell.value : cell);
      },
      store_cell: function(cellH, valH) {
        const cell = getHandle(entry, cellH);
        if (cell && cell.__dynamoCell) cell.value = getHandle(entry, valH);
      },
      load_env: function(fnIdx, symIdx) {
        const name = lookupSymbol(symIdx);
        const fnMeta = entry.pools.functions[fnIdx | 0];
        if (fnMeta && Array.isArray(fnMeta.captureNames)) {
          const capIdx = fnMeta.captureNames.indexOf(name);
          const caps = entry.capturesStack.length > 0 ? entry.capturesStack[entry.capturesStack.length - 1] : null;
          if (capIdx >= 0 && caps && capIdx < caps.length) {
            const isByRef = fnMeta.captureIsByRef && fnMeta.captureIsByRef[capIdx];
            const rawCap = caps[capIdx];
            return intern(entry, isByRef && rawCap && rawCap.__dynamoCell ? rawCap.value : rawCap);
          }
        }
        return intern(entry, entry.env[name]);
      },
      store_env: function(fnIdx, symIdx, valH) {
        const name = lookupSymbol(symIdx);
        const val = getHandle(entry, valH);
        const fnMeta = entry.pools.functions[fnIdx | 0];
        if (fnMeta && Array.isArray(fnMeta.captureNames)) {
          const capIdx = fnMeta.captureNames.indexOf(name);
          const caps = entry.capturesStack.length > 0 ? entry.capturesStack[entry.capturesStack.length - 1] : null;
          if (capIdx >= 0 && caps && capIdx < caps.length) {
            const isByRef = fnMeta.captureIsByRef && fnMeta.captureIsByRef[capIdx];
            if (isByRef && caps[capIdx] && caps[capIdx].__dynamoCell) {
              caps[capIdx].value = val;
            } else {
              caps[capIdx] = val;
            }
            return;
          }
        }
        entry.env[name] = val;
      },
      define_env: function(symIdx, valH) {
        entry.env[lookupSymbol(symIdx)] = getHandle(entry, valH);
      },
      arg_reset: function() {
        entry.argStaging.length = 0;
      },
      arg_push: function(h) {
        entry.argStaging.push(getHandle(entry, h));
      },
      str_concat_n: function() {
        const args = takeStagedArgs(entry);
        let out = '';
        for (let i = 0; i < args.length; i++) {
          const v = args[i];
          if (v !== null && v !== undefined) out += String(v);
        }
        return intern(entry, out);
      },
      new_array: function() {
        return intern(entry, takeStagedArgs(entry));
      },
      new_instance: function(symIdx) {
        const args = takeStagedArgs(entry);
        const obj = Object.create(null);
        obj.__className = lookupSymbol(symIdx);
        obj.__args = args;
        return intern(entry, obj);
      },
      construct: function(calleeH) {
        return guarded(0, function() {
          const args = takeStagedArgs(entry);
          const callee = getHandle(entry, calleeH);
          if (typeof callee === 'function') {
            return intern(entry, new callee(...args));
          }
          const obj = Object.create(null);
          obj.__args = args;
          return intern(entry, obj);
        });
      },
      call_direct: function(symIdx) {
        return guarded(0, function() {
          const args = takeStagedArgs(entry);
          const name = lookupSymbol(symIdx);
          const fnMeta = entry.functionById.get(name) || entry.functionByName.get(name);
          if (fnMeta) {
            return intern(entry, invokeLocalExport(entry, fnMeta, args, null, []));
          }
          throw new Error("Unresolved direct call target in WKWebView WASM host: '" + name + "'");
        });
      },
      call_virtual: function(receiverH, symIdx) {
        return guarded(0, function() {
          const args = takeStagedArgs(entry);
          const receiver = getHandle(entry, receiverH);
          const name = lookupSymbol(symIdx);
          const method = receiver ? receiver[name] : null;
          if (typeof method === 'function') {
            return intern(entry, method.apply(receiver, args));
          }
          throw new Error("Method '" + name + "' is not callable on receiver");
        });
      },
      call_method_ic: function(receiverH, icId) {
        return guarded(0, function() {
          const args = takeStagedArgs(entry);
          const receiver = getHandle(entry, receiverH);
          const name = lookupIcName(icId);
          const method = receiver ? receiver[name] : null;
          if (typeof method === 'function') {
            return intern(entry, method.apply(receiver, args));
          }
          throw new Error("Method '" + name + "' is not callable on receiver");
        });
      },
      call_dynamic: function(calleeH, receiverH) {
        return guarded(0, function() {
          const args = takeStagedArgs(entry);
          const callee = getHandle(entry, calleeH);
          const receiver = getHandle(entry, receiverH);
          if (typeof callee === 'function') {
            return intern(entry, callee.apply(receiver, args));
          }
          throw new Error('Dynamic callee is not a function');
        });
      },
      make_closure: function(_fnIdx, symIdx) {
        return guarded(0, function() {
          const captures = takeStagedArgs(entry);
          const targetId = lookupSymbol(symIdx);
          const fnMeta = entry.functionById.get(targetId) || entry.functionByName.get(targetId);
          if (!fnMeta) {
            throw new Error("Closure target '" + targetId + "' not found in module pools");
          }
          const closureFn = function() {
            const callArgs = Array.prototype.slice.call(arguments);
            return invokeLocalExport(entry, fnMeta, callArgs, this, captures);
          };
          return intern(entry, closureFn);
        });
      },
      throw: function(handle) {
        const payload = getHandle(entry, handle);
        entry.pendingError = payload instanceof Error ? payload : new Error('Guest WASM exception: ' + String(payload));
        if (entry.exports && entry.exports.__set_exc_state) {
          entry.exports.__set_exc_state(1, handle | 0);
        }
      },
      throw_oob: function(offset, width, len) {
        signalError(entry, new RangeError('Arena access out of bounds: offset=' + offset + ', width=' + width + ', byteLength=' + len));
      },
      throw_div_zero: function() {
        signalError(entry, new RangeError('/ by zero'));
      },
      matches_exception: function(handle, symIdx) {
        const fqn = symIdx >= 0 ? lookupSymbol(symIdx) : null;
        return matchesException(getHandle(entry, handle), fqn) ? 1 : 0;
      },
      await: function(h) {
        return h | 0;
      },
      mem_load_f64: function(handle, idxOrOff, immLong) {
        return guarded(0.0, function() {
          const target = getHandle(entry, handle);
          if (target instanceof Float64Array) return target[readArrayIndex(idxOrOff, immLong, 8)];
          const dv = asDataView(target);
          if (dv) return dv.getFloat64(readByteOffset(idxOrOff, immLong), true);
          throw new TypeError('MEM_LOAD_F64 unsupported target');
        });
      },
      mem_store_f64: function(handle, idxOrOff, value, immLong) {
        guarded(0, function() {
          const target = getHandle(entry, handle);
          if (target instanceof Float64Array) { target[readArrayIndex(idxOrOff, immLong, 8)] = value; return 0; }
          const dv = asDataView(target);
          if (dv) { dv.setFloat64(readByteOffset(idxOrOff, immLong), value, true); return 0; }
          throw new TypeError('MEM_STORE_F64 unsupported target');
        });
      },
      mem_load_i32: function(handle, idxOrOff, immLong) {
        return guarded(0, function() {
          const target = getHandle(entry, handle);
          if (target instanceof Int32Array) return target[readArrayIndex(idxOrOff, immLong, 4)];
          const dv = asDataView(target);
          if (dv) return dv.getInt32(readByteOffset(idxOrOff, immLong), true);
          throw new TypeError('MEM_LOAD_I32 unsupported target');
        });
      },
      mem_store_i32: function(handle, idxOrOff, value, immLong) {
        guarded(0, function() {
          const target = getHandle(entry, handle);
          if (target instanceof Int32Array) { target[readArrayIndex(idxOrOff, immLong, 4)] = value | 0; return 0; }
          const dv = asDataView(target);
          if (dv) { dv.setInt32(readByteOffset(idxOrOff, immLong), value | 0, true); return 0; }
          throw new TypeError('MEM_STORE_I32 unsupported target');
        });
      },
      mem_load_i64: function(handle, idxOrOff, immLong) {
        return guarded(0n, function() {
          const target = getHandle(entry, handle);
          const dv = asDataView(target);
          if (dv) return dv.getBigInt64(readByteOffset(idxOrOff, immLong), true);
          throw new TypeError('MEM_LOAD_I64 unsupported target');
        });
      },
      mem_store_i64: function(handle, idxOrOff, value, immLong) {
        guarded(0, function() {
          const target = getHandle(entry, handle);
          const dv = asDataView(target);
          if (dv) { dv.setBigInt64(readByteOffset(idxOrOff, immLong), toI64BigInt(value), true); return 0; }
          throw new TypeError('MEM_STORE_I64 unsupported target');
        });
      },
      mem_load_u8: function(handle, idxOrOff, immLong) {
        return guarded(0, function() {
          const target = getHandle(entry, handle);
          if (target instanceof Uint8Array) return target[readByteOffset(idxOrOff, immLong)] & 0xFF;
          const dv = asDataView(target);
          if (dv) return dv.getUint8(readByteOffset(idxOrOff, immLong));
          throw new TypeError('MEM_LOAD_U8 unsupported target');
        });
      },
      mem_store_u8: function(handle, idxOrOff, value, immLong) {
        guarded(0, function() {
          const target = getHandle(entry, handle);
          if (target instanceof Uint8Array) { target[readByteOffset(idxOrOff, immLong)] = value & 0xFF; return 0; }
          const dv = asDataView(target);
          if (dv) { dv.setUint8(readByteOffset(idxOrOff, immLong), value & 0xFF); return 0; }
          throw new TypeError('MEM_STORE_U8 unsupported target');
        });
      },
      mem_copy: function(dstH, dstOff, srcH, srcOff, len) {
        guarded(0, function() {
          const dst = getHandle(entry, dstH);
          const src = getHandle(entry, srcH);
          const d = Number(dstOff) | 0;
          const s = Number(srcOff) | 0;
          const n = Number(len) | 0;
          if (n <= 0) return 0;
          const dView = dst instanceof Uint8Array ? dst : new Uint8Array(dst.buffer, dst.byteOffset, dst.byteLength);
          const sView = src instanceof Uint8Array ? src : new Uint8Array(src.buffer, src.byteOffset, src.byteLength);
          dView.set(sView.subarray(s, s + n), d);
          return 0;
        });
      },
      mem_fill: function(handle, off, len, fillByte) {
        guarded(0, function() {
          const target = getHandle(entry, handle);
          const o = Number(off) | 0;
          const n = Number(len) | 0;
          if (n <= 0) return 0;
          const view = target instanceof Uint8Array ? target : new Uint8Array(target.buffer, target.byteOffset, target.byteLength);
          view.fill(fillByte & 0xFF, o, o + n);
          return 0;
        });
      },
      mem_len: function(handle, immLong) {
        return guarded(0n, function() {
          const target = getHandle(entry, handle);
          let byteLen = 0;
          if (target && typeof target.byteLength === 'number') byteLen = target.byteLength;
          else if (Array.isArray(target)) byteLen = target.length;
          const scale = byteScaleFromImm(immLong);
          return BigInt(scale > 1 ? Math.trunc(byteLen / scale) : byteLen);
        });
      },
      host_syscall: function(symIdx, _capId, _opId) {
        const target = lookupSymbol(symIdx);
        const err = Object.assign(
          new Error("Capability '" + target + "' requires cooperative invokeExportAsync"),
          { name: 'DynamoCapabilityDeniedException', typeName: 'DynamoCapabilityDeniedException' }
        );
        signalError(entry, err);
        return 0;
      },
      host_syscall_arena: function(symIdx, _capId, _opId, _reqOff, _reqLen, _respOff, _respCap) {
        const target = lookupSymbol(symIdx);
        const err = Object.assign(
          new Error("Arena capability '" + target + "' requires cooperative invokeExportAsync"),
          { name: 'DynamoCapabilityDeniedException', typeName: 'DynamoCapabilityDeniedException' }
        );
        signalError(entry, err);
        return 0;
      },
      fuel_exhausted: function() {
        entry.fuelExhausted = true;
        entry.pendingError = Object.assign(
          new Error('WASM loop fuel exhausted (limit=' + entry.lastFuelLimit + ')'),
          { name: 'DynamoExecutionLimitException', typeName: 'DynamoExecutionLimitException', limitKind: 'loop_fuel' }
        );
        if (entry.exports && entry.exports.__set_exc_state) {
          entry.exports.__set_exc_state(1, 0);
        }
      }
    };
    return {
      env: { memory: entry.memory },
      math: mathImports,
      dynamo: dynamoImports
    };
  }

  function instantiateModule(moduleId, wasmBytesInput, initialMemoryPages, maxMemoryPages, exportMeta, pools) {
    const wasmBytes = toUint8Array(wasmBytesInput);
    const initPages = initialMemoryPages > 0 ? (initialMemoryPages | 0) : 1;
    const memOpts = maxMemoryPages > 0
      ? { initial: initPages, maximum: maxMemoryPages | 0 }
      : { initial: initPages };
    const memory = new WebAssembly.Memory(memOpts);
    const entry = {
      moduleId: moduleId,
      memory: memory,
      instance: null,
      exports: null,
      exportMeta: exportMeta || {},
      arenaByteLength: 0,
      handles: [null],
      argStaging: [],
      receiverStack: [],
      capturesStack: [],
      pools: createEmptyPools(),
      env: Object.create(null),
      statics: Object.create(null),
      functionById: new Map(),
      functionByName: new Map(),
      pendingError: null,
      fuelExhausted: false,
      lastFuelLimit: null
    };
    if (pools) {
      applyPoolsToEntry(entry, pools);
    }
    const imports = createImportObject(entry);
    return WebAssembly.instantiate(wasmBytes, imports).then(function(res) {
      entry.instance = res.instance;
      entry.exports = res.instance.exports;
      modules.set(moduleId, entry);
      return moduleId;
    });
  }

  function instantiateModuleFromUrl(moduleId, url, initialMemoryPages, maxMemoryPages, exportMeta, poolsUrl) {
    const wasmPromise = fetch(url).then(function(resp) {
      if (!resp.ok) {
        throw new Error('Failed to fetch WASM binary ' + url + ': status=' + resp.status);
      }
      return resp.arrayBuffer();
    });
    const poolsPromise = poolsUrl
      ? fetch(poolsUrl).then(function(resp) {
          if (!resp.ok) {
            throw new Error('Failed to fetch WASM pools ' + poolsUrl + ': status=' + resp.status);
          }
          return resp.text();
        })
      : Promise.resolve(null);
    return Promise.all([wasmPromise, poolsPromise]).then(function(pair) {
      return instantiateModule(moduleId, new Uint8Array(pair[0]), initialMemoryPages, maxMemoryPages, exportMeta, pair[1]);
    });
  }

  async function invokeExportAsync(moduleId, exportName, args, fuelLimit, syscallHandler) {
    const entry = requireModule(moduleId);
    const fn = entry.exports ? entry.exports[exportName] : null;
    if (typeof fn !== 'function') {
      throw new Error("WASM export '" + exportName + "' not found in module '" + moduleId + "'");
    }
    const meta = entry.exportMeta && entry.exportMeta[exportName];
    const argList = Array.isArray(args) ? args : [];
    const paramKinds = (meta && Array.isArray(meta.paramKinds)) ? meta.paramKinds : null;
    const callArgs = paramKinds
      ? paramKinds.map(function(k, i) { return marshalValueForKind(entry, i < argList.length ? argList[i] : null, k); })
      : argList.slice();

    entry.pendingError = null;
    entry.fuelExhausted = false;
    entry.lastFuelLimit = fuelLimit != null ? fuelLimit : null;
    if (entry.exports.__set_exc_state) {
      entry.exports.__set_exc_state(0, 0);
    }
    if (entry.exports.__set_fuel) {
      const limitVal = fuelLimit != null ? BigInt(Math.trunc(Number(fuelLimit))) : 9007199254740991n;
      entry.exports.__set_fuel(limitVal);
    }
    if (entry.exports.__reset_continuation) {
      entry.exports.__reset_continuation();
      const contBase = (Math.max(entry.arenaByteLength, 16384) + 15) & ~15;
      ensureMemoryCapacity(entry, contBase + 16384);
      if (entry.exports.__set_cont_frame) {
        entry.exports.__set_cont_frame(contBase | 0);
      }
      if (entry.exports.__set_arena_state) {
        entry.exports.__set_arena_state(entry.arenaByteLength | 0, 0);
      }
    }

    while (true) {
      const raw = fn.apply(undefined, callArgs);
      const yieldStatus = entry.exports.__get_yield_status ? (entry.exports.__get_yield_status() | 0) : 0;

      if (entry.fuelExhausted || yieldStatus === 2) {
        entry.fuelExhausted = false;
        const limitErr = entry.pendingError || Object.assign(
          new Error('WASM loop fuel exhausted (limit=' + entry.lastFuelLimit + ')'),
          { name: 'DynamoExecutionLimitException', typeName: 'DynamoExecutionLimitException', limitKind: 'loop_fuel' }
        );
        entry.pendingError = null;
        if (entry.exports.__set_exc_state) entry.exports.__set_exc_state(0, 0);
        if (entry.exports.__reset_continuation) entry.exports.__reset_continuation();
        throw limitErr;
      }

      if (yieldStatus === 1) {
        const getInfo = entry.exports.__get_yield_info;
        const resumeState = getInfo(1) | 0;
        const symIdx = getInfo(2) | 0;
        const capId = getInfo(3) | 0;
        const opId = getInfo(4) | 0;
        const isArena = (getInfo(5) | 0) !== 0;
        const reqOff = getInfo(6) | 0;
        const reqLen = getInfo(7) | 0;
        const respOff = getInfo(8) | 0;
        const respCap = getInfo(9) | 0;
        const req = {
          moduleId: moduleId,
          isArena: isArena,
          target: (symIdx >= 0 && symIdx < entry.pools.symbolPool.length) ? entry.pools.symbolPool[symIdx] : '',
          capId: capId,
          opId: opId,
          args: isArena ? [] : takeStagedArgs(entry),
          reqOffset: reqOff,
          reqLength: reqLen,
          respOffset: respOff,
          respCapacity: respCap,
          reqBytesBase64: (isArena && reqLen > 0) ? uint8ToBase64(downloadSlice(moduleId, reqOff, reqLen)) : ''
        };

        let reply;
        if (typeof syscallHandler === 'function') {
          reply = await syscallHandler(req);
        } else if (typeof window !== 'undefined' && window.webkit && window.webkit.messageHandlers && window.webkit.messageHandlers.dynamoWasm) {
          reply = await window.webkit.messageHandlers.dynamoWasm.postMessage({ type: 'syscall', request: req });
        } else {
          reply = { errorType: 'DynamoCapabilityDeniedException', errorMessage: 'No host syscall handler registered for ' + req.target };
        }

        if (reply && reply.errorType) {
          const errObj = Object.assign(
            new Error(reply.errorMessage || reply.errorType),
            { name: String(reply.errorType), typeName: String(reply.errorType) }
          );
          const excHandle = intern(entry, errObj);
          if (entry.exports.__set_exc_state) entry.exports.__set_exc_state(1, excHandle | 0);
          entry.exports.__set_yield_resume(resumeState, excHandle | 0, 1);
        } else if (isArena) {
          let bytes = null;
          if (reply && reply.replyBytes) {
            bytes = toUint8Array(reply.replyBytes);
          } else if (reply && reply.replyBytesBase64) {
            bytes = base64ToUint8(reply.replyBytesBase64);
          }
          if (bytes && bytes.byteLength > 0) {
            ensureMemoryCapacity(entry, respOff + bytes.byteLength);
            new Uint8Array(entry.memory.buffer, respOff, bytes.byteLength).set(bytes);
          }
          const rLen = (reply && reply.replyLength != null) ? (reply.replyLength | 0) : (bytes ? bytes.byteLength : 0);
          entry.exports.__set_yield_resume(resumeState, rLen, 0);
        } else {
          const resHandle = intern(entry, reply ? reply.value : null);
          entry.exports.__set_yield_resume(resumeState, resHandle | 0, 0);
        }
        continue;
      }

      if (entry.pendingError) {
        const err = entry.pendingError;
        entry.pendingError = null;
        if (entry.exports.__set_exc_state) entry.exports.__set_exc_state(0, 0);
        throw err;
      }
      if (entry.exports.__get_exc_flag && (entry.exports.__get_exc_flag() | 0) !== 0) {
        const h = entry.exports.__get_exc_handle ? (entry.exports.__get_exc_handle() | 0) : 0;
        if (entry.exports.__set_exc_state) entry.exports.__set_exc_state(0, 0);
        throw getHandle(entry, h) || new Error("WASM guest exception in export '" + exportName + "'");
      }
      return unmarshalValueForKind(entry, raw, meta ? meta.returnKind : null);
    }
  }

  function uploadSlice(moduleId, byteOffset, bytesInput) {
    const entry = requireModule(moduleId);
    const off = byteOffset | 0;
    if (off < 0) throw new RangeError('byteOffset must be >= 0: ' + off);
    const src = toUint8Array(bytesInput);
    const end = off + src.byteLength;
    ensureMemoryCapacity(entry, end);
    if (src.byteLength > 0) {
      new Uint8Array(entry.memory.buffer, off, src.byteLength).set(src);
    }
    if (end > entry.arenaByteLength) {
      entry.arenaByteLength = end;
    }
    if (entry.exports && entry.exports.__set_arena_state) {
      entry.exports.__set_arena_state(entry.arenaByteLength | 0, 0);
    }
  }

  function uploadSliceFromUrl(moduleId, byteOffset, url) {
    return fetch(url).then(function(resp) {
      if (!resp.ok) {
        throw new Error('Failed to fetch arena slice ' + url + ': status=' + resp.status);
      }
      return resp.arrayBuffer();
    }).then(function(buf) {
      uploadSlice(moduleId, byteOffset, new Uint8Array(buf));
    });
  }

  function downloadSlice(moduleId, byteOffset, byteLength) {
    const entry = requireModule(moduleId);
    const off = byteOffset | 0;
    const len = byteLength | 0;
    if (off < 0 || len < 0 || off + len > entry.memory.buffer.byteLength) {
      throw new RangeError('Arena download out of bounds: offset=' + off + ', length=' + len + ', memSize=' + entry.memory.buffer.byteLength);
    }
    if (len === 0) return new Uint8Array(0);
    return new Uint8Array(entry.memory.buffer.slice(off, off + len));
  }

  function buildCallArgs(entry, exportName, fn, iArg0, iArg1, fArg0) {
    const meta = entry.exportMeta && entry.exportMeta[exportName];
    if (!meta || !Array.isArray(meta.paramKinds)) {
      const arity = fn.length | 0;
      const args = [];
      if (arity >= 1) args.push(iArg0 | 0);
      if (arity >= 2) args.push(iArg1 | 0);
      if (arity >= 3) args.push(Number(fArg0));
      while (args.length < arity) args.push(0);
      return args;
    }
    const kinds = meta.paramKinds;
    const passArena = Boolean(meta.passArenaParam);
    const args = new Array(kinds.length);
    for (let i = 0; i < kinds.length; i++) {
      const slot = passArena ? (i - 1) : i;
      let rawVal = 0;
      if (slot === 0) rawVal = iArg0 | 0;
      else if (slot === 1) rawVal = iArg1 | 0;
      else if (slot === 2) rawVal = Number(fArg0);
      const k = kinds[i];
      if (k === 'I64') {
        args[i] = BigInt.asIntN(64, BigInt(Math.trunc(rawVal)));
      } else if (k === 'F64') {
        args[i] = Number(rawVal);
      } else if (k === 'F32') {
        args[i] = Math.fround(Number(rawVal));
      } else {
        args[i] = rawVal | 0;
      }
    }
    return args;
  }

  function runBatch(moduleId, exportName, steps, iArg0, iArg1, fArg0, slices, outOffset, outLength) {
    const entry = requireModule(moduleId);
    const count = steps | 0;
    if (count < 0) throw new RangeError('steps must be >= 0: ' + count);
    if (Array.isArray(slices)) {
      for (let i = 0; i < slices.length; i++) {
        const s = slices[i];
        uploadSlice(moduleId, s.byteOffset | 0, s.bytes);
      }
    }
    const outOff = outOffset | 0;
    const outLen = outLength | 0;
    if (outLen > 0) {
      ensureMemoryCapacity(entry, outOff + outLen);
      if (outOff + outLen > entry.arenaByteLength) {
        entry.arenaByteLength = outOff + outLen;
      }
    }
    if (entry.exports && entry.exports.__set_arena_state) {
      entry.exports.__set_arena_state(entry.arenaByteLength | 0, 0);
    }
    const fn = entry.exports ? entry.exports[exportName] : null;
    if (typeof fn !== 'function') {
      throw new Error("WASM export '" + exportName + "' not found in module '" + moduleId + "'");
    }
    const callArgs = buildCallArgs(entry, exportName, fn, iArg0, iArg1, fArg0);
    entry.pendingError = null;
    if (entry.exports.__set_exc_state) {
      entry.exports.__set_exc_state(0, 0);
    }
    let rc = 0;
    for (let step = 0; step < count; step++) {
      const raw = fn.apply(undefined, callArgs);
      if (entry.pendingError) {
        const err = entry.pendingError;
        entry.pendingError = null;
        throw err;
      }
      if (entry.exports.__get_exc_flag && (entry.exports.__get_exc_flag() | 0) !== 0) {
        if (entry.exports.__set_exc_state) {
          entry.exports.__set_exc_state(0, 0);
        }
        throw new Error("WASM guest exception in export '" + exportName + "'");
      }
      if (raw === undefined || raw === null) {
        rc = 0;
      } else if (typeof raw === 'bigint') {
        rc = Number(BigInt.asIntN(32, raw)) | 0;
      } else {
        rc = raw | 0;
      }
    }
    const outputSlices = [];
    if (outLen > 0) {
      outputSlices.push({
        byteOffset: outOff,
        bytes: downloadSlice(moduleId, outOff, outLen)
      });
    }
    return {
      returnCode: rc,
      outputSlices: outputSlices
    };
  }

  function runBatchUrlSlices(moduleId, exportName, steps, iArg0, iArg1, fArg0, sliceDescriptors, outOffset, outLength) {
    const loads = Array.isArray(sliceDescriptors)
      ? sliceDescriptors.map(function(desc) {
          return fetch(desc.url).then(function(r) {
            if (!r.ok) throw new Error('Slice fetch failed: ' + desc.url);
            return r.arrayBuffer();
          }).then(function(buf) {
            return { byteOffset: desc.byteOffset | 0, bytes: new Uint8Array(buf) };
          });
        })
      : [];
    return Promise.all(loads).then(function(resolvedSlices) {
      const res = runBatch(moduleId, exportName, steps, iArg0, iArg1, fArg0, resolvedSlices, outOffset, outLength);
      const outBase64 = res.outputSlices.length > 0 ? uint8ToBase64(res.outputSlices[0].bytes) : '';
      return {
        returnCode: res.returnCode,
        outputBase64: outBase64
      };
    });
  }

  function disposeModule(moduleId) {
    return modules.delete(moduleId);
  }

  function activeModuleCount() {
    return modules.size;
  }

  const host = {
    probeWasmAvailability: probeWasmAvailability,
    instantiateModule: instantiateModule,
    instantiateModuleFromUrl: instantiateModuleFromUrl,
    uploadSlice: uploadSlice,
    uploadSliceFromUrl: uploadSliceFromUrl,
    downloadSlice: downloadSlice,
    downloadSliceBase64: function(moduleId, byteOffset, byteLength) {
      return uint8ToBase64(downloadSlice(moduleId, byteOffset, byteLength));
    },
    runBatch: runBatch,
    runBatchUrlSlices: runBatchUrlSlices,
    seedPools: seedPools,
    invokeExportAsync: invokeExportAsync,
    disposeModule: disposeModule,
    activeModuleCount: activeModuleCount,
    uint8ToBase64: uint8ToBase64,
    base64ToUint8: base64ToUint8
  };

  if (typeof globalThis !== 'undefined') {
    globalThis.__dynamoWasmHost = host;
  }
  return host;
})();"""
}
