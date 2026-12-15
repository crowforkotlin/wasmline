/**
 * Provides the JNI bridge for the Wasmline native API.
 *
 * Date: 2026-08-02
 * Author: crowforkotlin
 */

/**
 * Provides the floating-point initialization symbol required by the Wasmtime
 * static library on non-MSVC Windows targets.
 */
#if defined(_WIN32) || defined(_WIN64)
extern "C" {
int _fltused = 0;
}
#endif

#include "WasmlineJni.h"
#include "../../nativeMain/native/WasmlineNative.h"
#include "JniRawImportHandler.h"
#include "JniUtf8String.h"
#include "wasmline/invocation/TypedInvocationCodec.h"
#include "wasmline/protocol/WasmlineProtocol.h"
#include "wasmline/runtime/AotLoadPathDiagnostics.h"
#include "wasmline/runtime/ComponentResourceDrop.h"
#include <limits>
#include <vector>

static jbyteArray newByteArray(JNIEnv *env, const void *data, size_t size) {
  if (!env || size > static_cast<size_t>(std::numeric_limits<jsize>::max()))
    return nullptr;
  jbyteArray array = env->NewByteArray(static_cast<jsize>(size));
  if (!array || env->ExceptionCheck()) {
    if (array)
      env->DeleteLocalRef(array);
    return nullptr;
  }
  if (size > 0) {
    env->SetByteArrayRegion(array, 0, static_cast<jsize>(size),
                            reinterpret_cast<const jbyte *>(data));
    if (env->ExceptionCheck()) {
      env->DeleteLocalRef(array);
      return nullptr;
    }
  }
  return array;
}

static jbyteArray newByteArray(JNIEnv *env, const std::string &data) {
  return newByteArray(env, data.data(), data.size());
}

static jbyteArray newByteArray(JNIEnv *env, const std::vector<uint8_t> &data) {
  return newByteArray(env, data.data(), data.size());
}

static jbyteArray transportFailure(JNIEnv *env, const char *message) {
  return newByteArray(
      env, wasmline::WasmlineResponseCodec::failure(
               wasmline::WasmlineErrorCode::TRANSPORT_FAILURE, message));
}

static jbyteArray rawFailure(JNIEnv *env, wasmline::WasmlineErrorCode code,
                             const char *message) {
  return newByteArray(env,
                      wasmline::TypedInvocationCodec::encodeResult(
                          wasmline::InvocationResult::failure(code, message),
                          wasmline::TypedInvocationKind::RAW));
}

static jbyteArray loadPrecompiledModuleWithFormatCommon(JNIEnv *env,
                                                        jstring keyStr,
                                                        jstring pathStr,
                                                        jint formatCode,
                                                        bool unsafe) {
  if (!env || !keyStr || !pathStr)
    return transportFailure(env, "JNI Core Wasm load received a null input.");
  const JniUtf8String keyUtf8(env, keyStr);
  if (env->ExceptionCheck())
    return nullptr;
  const char *key = keyUtf8.cString();
  const JniUtf8String pathUtf8(env, pathStr);
  if (env->ExceptionCheck())
    return nullptr;
  const char *path = pathUtf8.cString();
  if (!key || !path) {
    return transportFailure(env, "JNI Core Wasm load could not read its input.");
  }
  size_t outLen = 0;
  char *response = wasmline_load_module_with_format(
      key, path, static_cast<int32_t>(formatCode), unsafe, &outLen);
  if (!response)
    return transportFailure(env, "JNI Core Wasm load returned no response.");
  jbyteArray result = newByteArray(env, response, outLen);
  wasmline_free_memory(response);
  return result;
}

static jbyteArray loadPrecompiledComponentWithFormatCommon(JNIEnv *env,
                                                           jstring keyStr,
                                                           jstring pathStr,
                                                           jint formatCode,
                                                           bool unsafe) {
  if (!env || !keyStr || !pathStr)
    return transportFailure(env, "JNI Component load received a null input.");
  const JniUtf8String keyUtf8(env, keyStr);
  if (env->ExceptionCheck())
    return nullptr;
  const char *key = keyUtf8.cString();
  const JniUtf8String pathUtf8(env, pathStr);
  if (env->ExceptionCheck())
    return nullptr;
  const char *path = pathUtf8.cString();
  if (!key || !path) {
    return transportFailure(env, "JNI Component load could not read its input.");
  }
  size_t outLen = 0;
  char *response = wasmline_load_component_with_format(
      key, path, static_cast<int32_t>(formatCode), unsafe, &outLen);
  if (!response)
    return transportFailure(env, "JNI Component load returned no response.");
  jbyteArray result = newByteArray(env, response, outLen);
  wasmline_free_memory(response);
  return result;
}

extern "C" {

JNIEXPORT jboolean JNICALL Java_crow_wasmline_JniWasmlineBindings_nativeWarmUp(
    JNIEnv *env, jclass thiz, jboolean usePulley) {
  return wasmline::Api::warmupEngine(usePulley == JNI_TRUE) ? JNI_TRUE
                                                            : JNI_FALSE;
}

JNIEXPORT jstring JNICALL
Java_crow_wasmline_JniWasmlineBindings_nativeRuntimeIdentity(JNIEnv *env,
                                                             jclass thiz,
                                                             jint field) {
  const auto *identity = wasmline_get_native_runtime_identity();
  if (!env || !identity)
    return nullptr;
  const char *value = "";
  switch (field) {
  case 0:
    value = identity->cranelift_aot_compatibility_profile_id;
    break;
  case 1:
    value = identity->pulley_aot_compatibility_profile_id;
    break;
  case 2:
    value = identity->wasmline_release_version;
    break;
  case 3:
    value = identity->operating_system;
    break;
  case 4:
    value = identity->architecture;
    break;
  case 5:
    value = identity->supported_cpu_feature_profiles;
    break;
  case 6:
    value = identity->wasmtime_version;
    break;
  default:
    return nullptr;
  }
  return env->NewStringUTF(value);
}

JNIEXPORT jint JNICALL
Java_crow_wasmline_JniWasmlineBindings_nativeRuntimeIdentityInt(JNIEnv *env,
                                                                jclass thiz,
                                                                jint field) {
  const auto *identity = wasmline_get_native_runtime_identity();
  if (!identity)
    return 0;
  switch (field) {
  case 0:
    return identity->backend;
  case 1:
    return static_cast<jint>(identity->supported_artifact_formats);
  case 2:
    return identity->native_bridge_abi_version;
  case 3:
    return identity->pointer_width;
  default:
    return 0;
  }
}

JNIEXPORT void JNICALL
Java_crow_wasmline_JniWasmlineBindings_nativeReleaseEngine(JNIEnv *env,
                                                           jclass thiz) {
  wasmline::Api::releaseEngine();
}

JNIEXPORT void JNICALL
Java_crow_wasmline_JniWasmlineBindings_nativeResetAotLoadPathDiagnostics(
    JNIEnv *env, jclass thiz) {
  wasmline::AotLoadPathDiagnostics::reset();
}

JNIEXPORT jlong JNICALL
Java_crow_wasmline_JniWasmlineBindings_nativeAotLoadPathDiagnostics(
    JNIEnv *env, jclass thiz) {
  return static_cast<jlong>(wasmline::AotLoadPathDiagnostics::snapshot());
}

JNIEXPORT jbyteArray JNICALL
Java_crow_wasmline_JniWasmlineBindings_nativeLoadAotWithFormat(
    JNIEnv *env, jclass thiz, jstring keyStr, jstring pathStr,
    jint formatCode) {
  return loadPrecompiledModuleWithFormatCommon(env, keyStr, pathStr, formatCode,
                                               false);
}

JNIEXPORT jbyteArray JNICALL
Java_crow_wasmline_JniWasmlineBindings_nativeLoadAotUnsafeWithFormat(
    JNIEnv *env, jclass thiz, jstring keyStr, jstring pathStr,
    jint formatCode) {
  return loadPrecompiledModuleWithFormatCommon(env, keyStr, pathStr, formatCode,
                                               true);
}

JNIEXPORT jbyteArray JNICALL
Java_crow_wasmline_JniWasmlineBindings_nativeLoadComponentWithFormat(
    JNIEnv *env, jclass thiz, jstring keyStr, jstring pathStr,
    jint formatCode) {
  return loadPrecompiledComponentWithFormatCommon(env, keyStr, pathStr,
                                                   formatCode, false);
}

JNIEXPORT jbyteArray JNICALL
Java_crow_wasmline_JniWasmlineBindings_nativeLoadComponentUnsafeWithFormat(
    JNIEnv *env, jclass thiz, jstring keyStr, jstring pathStr,
    jint formatCode) {
  return loadPrecompiledComponentWithFormatCommon(env, keyStr, pathStr,
                                                   formatCode, true);
}

JNIEXPORT void JNICALL
Java_crow_wasmline_JniWasmlineBindings_nativeReleaseModule(JNIEnv *env,
                                                           jclass thiz,
                                                           jstring keyStr) {
  if (!env || !keyStr)
    return;
  const JniUtf8String keyUtf8(env, keyStr);
  if (env->ExceptionCheck())
    return;
  const char *key = keyUtf8.cString();
  if (!key)
    return;
  wasmline::Api::releaseModule(key);
}

JNIEXPORT jbyteArray JNICALL
Java_crow_wasmline_JniWasmlineBindings_nativeInvokeInbound(
    JNIEnv *env, jclass thiz, jstring keyStr, jstring actionStr,
    jbyteArray inputBytes) {
  if (!env)
    return nullptr;
  if (!keyStr || !actionStr || !inputBytes) {
    return transportFailure(env,
                            "JNI inbound invocation received a null input.");
  }

  const JniUtf8String keyUtf8(env, keyStr);
  if (env->ExceptionCheck())
    return nullptr;
  const JniUtf8String actionUtf8(env, actionStr);
  if (env->ExceptionCheck())
    return nullptr;
  const char *key = keyUtf8.cString();
  const char *action = actionUtf8.cString();
  const size_t actionLen = actionUtf8.size();
  if (!key || !action) {
    return transportFailure(
        env, "JNI inbound invocation could not read its string input.");
  }

  jsize dataLen = env->GetArrayLength(inputBytes);
  if (dataLen < 0) {
    return transportFailure(
        env, "JNI inbound invocation could not read its byte input.");
  }
  jbyte *dataPtr =
      dataLen == 0 ? nullptr : env->GetByteArrayElements(inputBytes, nullptr);
  if (env->ExceptionCheck()) {
    if (dataPtr)
      env->ReleaseByteArrayElements(inputBytes, dataPtr, JNI_ABORT);
    return nullptr;
  }
  if (dataLen > 0 && !dataPtr) {
    return transportFailure(
        env, "JNI inbound invocation could not read its byte input.");
  }

  std::string resultData = wasmline::Api::invokeInbound(
      key, action, actionLen, (const char *)dataPtr, (size_t)dataLen);

  if (dataPtr)
    env->ReleaseByteArrayElements(inputBytes, dataPtr, JNI_ABORT);

  return newByteArray(env, resultData);
}

static jbyteArray invokeTypedCommon(JNIEnv *env, jstring keyStr,
                                    jstring exportStr, jbyteArray inputBytes,
                                    wasmline::TypedInvocationKind kind,
                                    bool componentInstance = false) {
  if (!env)
    return nullptr;
  wasmline::InvocationResult result = wasmline::InvocationResult::failure(
      wasmline::WasmlineErrorCode::TRANSPORT_FAILURE,
      "Typed invocation could not be executed.");

  const JniUtf8String keyUtf8(env, keyStr);
  if (env->ExceptionCheck())
    return nullptr;
  const char *key = keyUtf8.cString();
  const JniUtf8String exportUtf8(env, exportStr);
  if (env->ExceptionCheck())
    return nullptr;
  const char *exportName = exportUtf8.data();
  jsize inputLen = 0;
  jbyte *input = nullptr;
  std::string inputData;
  const bool hasValidObjects =
      keyStr && exportStr && inputBytes && key && exportName;
  if (hasValidObjects) {
    inputLen = env->GetArrayLength(inputBytes);
    if (inputLen > 0) {
      input = env->GetByteArrayElements(inputBytes, nullptr);
      if (env->ExceptionCheck()) {
        if (input)
          env->ReleaseByteArrayElements(inputBytes, input, JNI_ABORT);
        return nullptr;
      }
    }
    if (inputLen < 0 || (inputLen > 0 && !input)) {
      result = wasmline::InvocationResult::failure(
          wasmline::WasmlineErrorCode::TRANSPORT_FAILURE,
          "JNI typed invocation could not read its byte input.");
    } else {
      inputData = inputLen == 0
                      ? std::string()
                      : std::string(reinterpret_cast<const char *>(input),
                                    static_cast<size_t>(inputLen));
    }
  } else {
    result = wasmline::InvocationResult::failure(
        wasmline::WasmlineErrorCode::TRANSPORT_FAILURE,
        "JNI typed invocation received a null input.");
  }

  if (hasValidObjects && inputLen >= 0 && (inputLen == 0 || input != nullptr)) {
    std::string decodeError;
    if (kind == wasmline::TypedInvocationKind::RAW) {
      std::vector<wasmline::RawValue> arguments;
      if (!wasmline::TypedInvocationCodec::decodeRawArguments(
              inputData, &arguments, &decodeError)) {
        result = wasmline::InvocationResult::failure(
            wasmline::WasmlineErrorCode::INVALID_PAYLOAD,
            decodeError.empty() ? "Raw invocation payload is invalid."
                                : decodeError);
      } else {
        result = wasmline::Api::invokeRaw(
            key, std::string_view(exportName, exportUtf8.size()), arguments);
      }
    } else {
      std::vector<wasmline::ComponentValue> arguments;
      if (!wasmline::TypedInvocationCodec::decodeComponentArguments(
              inputData, &arguments, &decodeError)) {
        result = wasmline::InvocationResult::failure(
            wasmline::WasmlineErrorCode::INVALID_PAYLOAD,
            decodeError.empty() ? "Component invocation payload is invalid."
                                : decodeError);
      } else {
        result =
            componentInstance
                ? wasmline::Api::invokeComponentInstance(
                      key, std::string_view(exportName, exportUtf8.size()),
                      arguments)
                : wasmline::Api::invokeComponent(
                      key, std::string_view(exportName, exportUtf8.size()),
                      arguments);
      }
    }
  }

  const std::vector<uint8_t> output =
      wasmline::TypedInvocationCodec::encodeResult(result, kind);
  if (input)
    env->ReleaseByteArrayElements(inputBytes, input, JNI_ABORT);

  return newByteArray(env, output);
}

JNIEXPORT jbyteArray JNICALL
Java_crow_wasmline_JniWasmlineBindings_nativeInvokeRaw(JNIEnv *env, jclass thiz,
                                                       jstring keyStr,
                                                       jstring exportStr,
                                                       jbyteArray inputBytes) {
  return invokeTypedCommon(env, keyStr, exportStr, inputBytes,
                           wasmline::TypedInvocationKind::RAW);
}

JNIEXPORT jbyteArray JNICALL
Java_crow_wasmline_JniWasmlineBindings_nativeCoreModuleExports(JNIEnv *env,
                                                               jclass thiz,
                                                               jstring keyStr) {
  if (!env || !keyStr)
    return nullptr;
  const JniUtf8String keyUtf8(env, keyStr);
  if (env->ExceptionCheck())
    return nullptr;
  const char *key = keyUtf8.cString();
  if (!key)
    return nullptr;
  size_t length = 0;
  char *bytes = wasmline_core_module_exports(key, &length);
  if (!bytes)
    return nullptr;
  jbyteArray result = newByteArray(env, bytes, length);
  wasmline_free_memory(bytes);
  return result;
}

JNIEXPORT jbyteArray JNICALL
Java_crow_wasmline_JniWasmlineBindings_nativeCoreCreateSession(
    JNIEnv *env, jclass thiz, jstring artifactKeyStr, jstring sessionKeyStr,
    jbyteArray importsBytes, jobject dispatcher, jstring memoryExportNameStr) {
  if (!env)
    return nullptr;
  if (!artifactKeyStr || !sessionKeyStr || !importsBytes || !dispatcher) {
    return transportFailure(env, "JNI Core session received a null input.");
  }
  const JniUtf8String artifactKeyUtf8(env, artifactKeyStr);
  if (env->ExceptionCheck())
    return nullptr;
  const char *artifactKey = artifactKeyUtf8.cString();
  const JniUtf8String sessionKeyUtf8(env, sessionKeyStr);
  if (env->ExceptionCheck())
    return nullptr;
  const char *sessionKey = sessionKeyUtf8.cString();
  const JniUtf8String memoryExportUtf8(env, memoryExportNameStr);
  if (env->ExceptionCheck())
    return nullptr;
  const char *memoryExportName = memoryExportUtf8.cString();
  jsize importsLength = env->GetArrayLength(importsBytes);
  jbyte *imports = nullptr;
  if (importsLength > 0) {
    imports = env->GetByteArrayElements(importsBytes, nullptr);
    if (env->ExceptionCheck()) {
      if (imports)
        env->ReleaseByteArrayElements(importsBytes, imports, JNI_ABORT);
      return nullptr;
    }
  }
  if (!artifactKey || !sessionKey || importsLength < 0 ||
      (importsLength > 0 && !imports) ||
      (memoryExportNameStr && !memoryExportName)) {
    if (imports)
      env->ReleaseByteArrayElements(importsBytes, imports, JNI_ABORT);
    return transportFailure(env, "JNI Core session input could not be read.");
  }
  auto handler = std::make_unique<JniRawImportHandler>(env, dispatcher);
  std::vector<uint8_t> response;
  if (!handler->isValid()) {
    response = wasmline::TypedInvocationCodec::encodeResult(
        wasmline::InvocationResult::failure(
            wasmline::WasmlineErrorCode::IMPORT_HANDLER_FAILED,
            "JNI raw import dispatcher is not initialized."),
        wasmline::TypedInvocationKind::RAW);
  } else {
    size_t outLength = 0;
    JniRawImportHandler *rawHandler = handler.release();
    char *raw = wasmline_core_create_session(
        artifactKey, sessionKey, importsLength == 0 ? nullptr : imports,
        static_cast<size_t>(importsLength), &JniRawImportHandler::callback,
        &JniRawImportHandler::freeBuffer, rawHandler,
        &JniRawImportHandler::finalize, memoryExportName, &outLength);
    if (raw && outLength > 0) {
      response.assign(reinterpret_cast<uint8_t *>(raw),
                      reinterpret_cast<uint8_t *>(raw) + outLength);
      wasmline_free_memory(raw);
    } else {
      response = wasmline::TypedInvocationCodec::encodeResult(
          wasmline::InvocationResult::failure(
              wasmline::WasmlineErrorCode::INSTANTIATION_FAILED,
              "Native Core session creation returned no response."),
          wasmline::TypedInvocationKind::RAW);
    }
  }
  if (imports)
    env->ReleaseByteArrayElements(importsBytes, imports, JNI_ABORT);
  return newByteArray(env, response);
}

JNIEXPORT jbyteArray JNICALL
Java_crow_wasmline_JniWasmlineBindings_nativeCoreInvoke(JNIEnv *env,
                                                        jclass thiz,
                                                        jstring sessionKeyStr,
                                                        jstring exportStr,
                                                        jbyteArray inputBytes) {
  if (!env || !sessionKeyStr || !exportStr || !inputBytes)
    return nullptr;
  const JniUtf8String sessionKeyUtf8(env, sessionKeyStr);
  if (env->ExceptionCheck())
    return nullptr;
  const char *sessionKey = sessionKeyUtf8.cString();
  const JniUtf8String exportUtf8(env, exportStr);
  if (env->ExceptionCheck())
    return nullptr;
  const char *exportName = exportUtf8.data();
  const jsize length = env->GetArrayLength(inputBytes);
  if (length < 0)
    return nullptr;
  jbyte *input =
      length > 0 ? env->GetByteArrayElements(inputBytes, nullptr) : nullptr;
  if (env->ExceptionCheck()) {
    if (input)
      env->ReleaseByteArrayElements(inputBytes, input, JNI_ABORT);
    return nullptr;
  }
  if (!sessionKey || !exportName || (length > 0 && !input)) {
    if (input)
      env->ReleaseByteArrayElements(inputBytes, input, JNI_ABORT);
    return nullptr;
  }
  size_t outLength = 0;
  char *output = wasmline_core_invoke(sessionKey, exportName,
                                      exportUtf8.size(), input,
                                      static_cast<size_t>(length), &outLength);
  if (input)
    env->ReleaseByteArrayElements(inputBytes, input, JNI_ABORT);
  if (!output)
    return nullptr;
  jbyteArray result = newByteArray(env, output, outLength);
  wasmline_free_memory(output);
  return result;
}

JNIEXPORT void JNICALL
Java_crow_wasmline_JniWasmlineBindings_nativeCoreReleaseSession(
    JNIEnv *env, jclass thiz, jstring sessionKeyStr) {
  if (!env || !sessionKeyStr)
    return;
  const JniUtf8String sessionKeyUtf8(env, sessionKeyStr);
  if (env->ExceptionCheck())
    return;
  const char *sessionKey = sessionKeyUtf8.cString();
  if (!sessionKey)
    return;
  wasmline_core_release_session(sessionKey);
}

static jbyteArray coreMemoryScalarCarrier(JNIEnv *env, jstring sessionKeyStr,
                                          jboolean pages, jlong delta,
                                          bool grow) {
  if (!env)
    return nullptr;
  if (!sessionKeyStr || delta < 0) {
    return rawFailure(
        env, wasmline::WasmlineErrorCode::MEMORY_OUT_OF_BOUNDS,
        "JNI raw memory scalar operation received an invalid input.");
  }
  const JniUtf8String sessionKeyUtf8(env, sessionKeyStr);
  if (env->ExceptionCheck())
    return nullptr;
  const char *sessionKey = sessionKeyUtf8.cString();
  if (!sessionKey) {
    return rawFailure(env, wasmline::WasmlineErrorCode::TRANSPORT_FAILURE,
                      "JNI raw memory session key could not be read.");
  }
  size_t outLength = 0;
  char *output =
      grow ? wasmline_core_memory_grow(sessionKey, static_cast<uint64_t>(delta),
                                       &outLength)
           : wasmline_core_memory_size(sessionKey, pages == JNI_TRUE,
                                       &outLength);
  if (!output) {
    return rawFailure(env, wasmline::WasmlineErrorCode::TRANSPORT_FAILURE,
                      "JNI raw memory scalar operation returned no response.");
  }
  jbyteArray result = newByteArray(env, output, outLength);
  wasmline_free_memory(output);
  return result;
}

static jbyteArray coreMemoryTransfer(JNIEnv *env, jstring sessionKeyStr,
                                     jlong memoryOffset, jbyteArray buffer,
                                     jint bufferOffset, jint length,
                                     bool read) {
  if (!env)
    return nullptr;
  if (!sessionKeyStr || !buffer) {
    return rawFailure(env, wasmline::WasmlineErrorCode::TRANSPORT_FAILURE,
                      "JNI raw memory transfer received a null input.");
  }
  const jsize bufferSize = env->GetArrayLength(buffer);
  if (memoryOffset < 0 || bufferOffset < 0 || length < 0 ||
      bufferOffset > bufferSize || length > bufferSize - bufferOffset) {
    return rawFailure(env, wasmline::WasmlineErrorCode::MEMORY_OUT_OF_BOUNDS,
                      "JNI raw memory transfer range is invalid.");
  }

  const JniUtf8String sessionKeyUtf8(env, sessionKeyStr);
  if (env->ExceptionCheck())
    return nullptr;
  const char *sessionKey = sessionKeyUtf8.cString();
  if (!sessionKey) {
    return rawFailure(env, wasmline::WasmlineErrorCode::TRANSPORT_FAILURE,
                      "JNI raw memory session key could not be read.");
  }
  jbyte *data =
      length > 0 ? env->GetByteArrayElements(buffer, nullptr) : nullptr;
  if (env->ExceptionCheck()) {
    if (data)
      env->ReleaseByteArrayElements(buffer, data, JNI_ABORT);
    return nullptr;
  }
  if (length > 0 && !data) {
    return rawFailure(env, wasmline::WasmlineErrorCode::TRANSPORT_FAILURE,
                      "JNI raw memory buffer could not be accessed.");
  }

  bool success = false;
  size_t failureLength = 0;
  void *range = data ? static_cast<void *>(data + bufferOffset) : nullptr;
  char *failure =
      read ? wasmline_core_memory_read_into(
                 sessionKey, static_cast<uint64_t>(memoryOffset), range,
                 static_cast<uint64_t>(length), &success, &failureLength)
           : wasmline_core_memory_write_from(
                 sessionKey, static_cast<uint64_t>(memoryOffset), range,
                 static_cast<uint64_t>(length), &success, &failureLength);
  if (data)
    env->ReleaseByteArrayElements(buffer, data,
                                  read && success ? 0 : JNI_ABORT);

  if (success) {
    if (failure)
      wasmline_free_memory(failure);
    return nullptr;
  }
  if (!failure) {
    return rawFailure(
        env, wasmline::WasmlineErrorCode::TRANSPORT_FAILURE,
        "Native raw memory transfer returned no failure response.");
  }
  jbyteArray result = newByteArray(env, failure, failureLength);
  wasmline_free_memory(failure);
  return result;
}

JNIEXPORT jbyteArray JNICALL
Java_crow_wasmline_JniWasmlineBindings_nativeCoreMemorySize(
    JNIEnv *env, jclass thiz, jstring sessionKeyStr, jboolean pages) {
  return coreMemoryScalarCarrier(env, sessionKeyStr, pages, 0, false);
}

JNIEXPORT jbyteArray JNICALL
Java_crow_wasmline_JniWasmlineBindings_nativeCoreMemoryReadInto(
    JNIEnv *env, jclass thiz, jstring sessionKeyStr, jlong sourceOffset,
    jbyteArray destination, jint destinationOffset, jint length) {
  return coreMemoryTransfer(env, sessionKeyStr, sourceOffset, destination,
                            destinationOffset, length, true);
}

JNIEXPORT jbyteArray JNICALL
Java_crow_wasmline_JniWasmlineBindings_nativeCoreMemoryWriteFrom(
    JNIEnv *env, jclass thiz, jstring sessionKeyStr, jbyteArray source,
    jint sourceOffset, jlong destinationOffset, jint length) {
  return coreMemoryTransfer(env, sessionKeyStr, destinationOffset, source,
                            sourceOffset, length, false);
}

JNIEXPORT jbyteArray JNICALL
Java_crow_wasmline_JniWasmlineBindings_nativeCoreMemoryGrow(
    JNIEnv *env, jclass thiz, jstring sessionKeyStr, jlong deltaPages) {
  return coreMemoryScalarCarrier(env, sessionKeyStr, JNI_FALSE, deltaPages,
                                 true);
}

JNIEXPORT jbyteArray JNICALL
Java_crow_wasmline_JniWasmlineBindings_nativeInvokeComponent(
    JNIEnv *env, jclass thiz, jstring keyStr, jstring exportStr,
    jbyteArray inputBytes) {
  return invokeTypedCommon(env, keyStr, exportStr, inputBytes,
                           wasmline::TypedInvocationKind::COMPONENT);
}

JNIEXPORT jbyteArray JNICALL
Java_crow_wasmline_JniWasmlineBindings_nativeInvokeComponentInstance(
    JNIEnv *env, jclass thiz, jstring instanceKeyStr, jstring exportStr,
    jbyteArray inputBytes) {
  return invokeTypedCommon(env, instanceKeyStr, exportStr, inputBytes,
                           wasmline::TypedInvocationKind::COMPONENT, true);
}

JNIEXPORT jboolean JNICALL
Java_crow_wasmline_JniWasmlineBindings_nativeInstantiateComponent(
    JNIEnv *env, jclass thiz, jstring artifactKeyStr, jstring instanceKeyStr,
    jobject jDispatcher) {
  if (!env || !artifactKeyStr || !instanceKeyStr || !jDispatcher)
    return JNI_FALSE;
  const JniUtf8String artifactKeyUtf8(env, artifactKeyStr);
  if (env->ExceptionCheck())
    return JNI_FALSE;
  const char *artifactKey = artifactKeyUtf8.cString();
  const JniUtf8String instanceKeyUtf8(env, instanceKeyStr);
  if (env->ExceptionCheck())
    return JNI_FALSE;
  const char *instanceKey = instanceKeyUtf8.cString();
  if (!artifactKey || !instanceKey)
    return JNI_FALSE;

  auto handler = std::make_unique<JniComponentHostHandler>(env, jDispatcher);
  const bool instantiated =
      handler->isValid() && wasmline::Api::instantiateComponent(
                                artifactKey, instanceKey, std::move(handler));
  return instantiated ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT void JNICALL
Java_crow_wasmline_JniWasmlineBindings_nativeReleaseComponentInstance(
    JNIEnv *env, jclass thiz, jstring instanceKeyStr) {
  if (!env || !instanceKeyStr)
    return;
  const JniUtf8String instanceKeyUtf8(env, instanceKeyStr);
  if (env->ExceptionCheck())
    return;
  const char *instanceKey = instanceKeyUtf8.cString();
  if (!instanceKey)
    return;
  wasmline::Api::releaseComponentInstance(instanceKey);
}

JNIEXPORT jbyteArray JNICALL
Java_crow_wasmline_JniWasmlineBindings_nativeDropComponentResource(
    JNIEnv *env, jclass thiz, jstring instanceKeyStr,
    jbyteArray resourceBytes) {
  const auto invalid = [&](const char *message) {
    return newByteArray(env,
                        wasmline::encodeResourceDropOutcome(
                            wasmline::ResourceDropOutcome::rejected(
                                wasmline::WasmlineErrorCode::INVALID_PAYLOAD,
                                message)));
  };
  if (!env)
    return nullptr;
  if (!instanceKeyStr || !resourceBytes)
    return invalid("Component resource drop received a null input.");
  const JniUtf8String instanceKeyUtf8(env, instanceKeyStr);
  if (env->ExceptionCheck())
    return nullptr;
  const char *instanceKey = instanceKeyUtf8.cString();
  if (!instanceKey)
    return invalid("Component resource drop could not read its instance key.");
  const jsize length = env->GetArrayLength(resourceBytes);
  if (length < 0)
    return invalid("Component resource drop could not read its carrier.");
  jbyte *bytes =
      length > 0 ? env->GetByteArrayElements(resourceBytes, nullptr) : nullptr;
  if (env->ExceptionCheck()) {
    if (bytes)
      env->ReleaseByteArrayElements(resourceBytes, bytes, JNI_ABORT);
    return nullptr;
  }
  if (length > 0 && !bytes) {
    return invalid("Component resource drop could not read its carrier.");
  }
  const auto *input = reinterpret_cast<const uint8_t *>(bytes);
  std::vector<wasmline::ComponentValue> values;
  std::string error;
  const std::string_view payload =
      length == 0 ? std::string_view{}
                  : std::string_view(reinterpret_cast<const char *>(input), static_cast<size_t>(length));
  const bool decoded = wasmline::TypedInvocationCodec::decodeComponentArguments(
      payload,
      &values, &error);
  jbyteArray carrier = nullptr;
  if (decoded && values.size() == 1 &&
      values.front().kind() == wasmline::ComponentValue::Kind::RESOURCE) {
    carrier = newByteArray(
        env,
        wasmline::encodeResourceDropOutcome(
            wasmline::Api::dropComponentResource(
                instanceKey, values.front().resourceValue())));
  } else {
    carrier = invalid("Component resource drop payload is invalid.");
  }
  if (bytes)
    env->ReleaseByteArrayElements(resourceBytes, bytes, JNI_ABORT);
  return carrier;
}

JNIEXPORT jbyteArray JNICALL
Java_crow_wasmline_JniWasmlineBindings_nativeCreateComponentHostResource(
    JNIEnv *env, jclass thiz, jstring instanceKeyStr, jstring interfaceIdStr,
    jstring resourceNameStr, jint representation) {
  if (!env || !instanceKeyStr || !interfaceIdStr || !resourceNameStr ||
      representation == 0)
    return nullptr;
  const JniUtf8String instanceKeyUtf8(env, instanceKeyStr);
  if (env->ExceptionCheck())
    return nullptr;
  const char *instanceKey = instanceKeyUtf8.cString();
  const JniUtf8String interfaceIdUtf8(env, interfaceIdStr);
  if (env->ExceptionCheck())
    return nullptr;
  const char *interfaceId = interfaceIdUtf8.cString();
  const JniUtf8String resourceNameUtf8(env, resourceNameStr);
  if (env->ExceptionCheck())
    return nullptr;
  const char *resourceName = resourceNameUtf8.cString();
  if (!instanceKey || !interfaceId || !resourceName)
    return nullptr;
  wasmline::ComponentResourceReference reference;
  const bool created = wasmline::Api::createComponentHostResource(
      instanceKey, interfaceId, resourceName,
      static_cast<uint32_t>(representation), &reference);
  if (!created)
    return nullptr;
  return newByteArray(
      env, wasmline::TypedInvocationCodec::encodeComponentArguments(
               {wasmline::ComponentValue::resource(std::move(reference))}));
}

JNIEXPORT jboolean JNICALL
Java_crow_wasmline_JniWasmlineBindings_nativeTrySetOutboundHandler(
    JNIEnv *env, jclass thiz, jstring keyStr, jstring codecStr,
    jobject jDispatcher) {
  if (!env || !keyStr || !codecStr || !jDispatcher)
    return JNI_FALSE;
  const JniUtf8String keyUtf8(env, keyStr);
  if (env->ExceptionCheck())
    return JNI_FALSE;
  const char *key = keyUtf8.cString();
  const JniUtf8String codecUtf8(env, codecStr);
  if (env->ExceptionCheck())
    return JNI_FALSE;
  const char *codec = codecUtf8.cString();
  if (!key || !codec)
    return JNI_FALSE;
  auto handler = std::make_unique<JniHostHandler>(env, jDispatcher);
  if (!handler->isValid())
    return JNI_FALSE;
  return wasmline::Api::setOutboundHandler(key, codec, std::move(handler))
             ? JNI_TRUE
             : JNI_FALSE;
}

JNIEXPORT void JNICALL
Java_crow_wasmline_JniWasmlineBindings_nativeSetOutboundHandler(
    JNIEnv *env, jclass thiz, jstring keyStr, jstring codecStr,
    jobject jDispatcher) {
  (void)Java_crow_wasmline_JniWasmlineBindings_nativeTrySetOutboundHandler(
      env, thiz, keyStr, codecStr, jDispatcher);
}

JNIEXPORT jboolean JNICALL
Java_crow_wasmline_JniWasmlineBindings_nativeSetComponentHostHandler(
    JNIEnv *env, jclass thiz, jstring keyStr, jobject jDispatcher) {
  if (!env || !keyStr || !jDispatcher)
    return JNI_FALSE;
  const JniUtf8String keyUtf8(env, keyStr);
  if (env->ExceptionCheck())
    return JNI_FALSE;
  const char *key = keyUtf8.cString();
  if (!key)
    return JNI_FALSE;

  auto handler = std::make_unique<JniComponentHostHandler>(env, jDispatcher);
  if (!handler->isValid())
    return JNI_FALSE;
  const bool installed =
      wasmline::Api::setComponentHostHandler(key, std::move(handler));
  return installed ? JNI_TRUE : JNI_FALSE;
}
}
