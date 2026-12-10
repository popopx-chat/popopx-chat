package chat.popopx.common.platform

/** JNI entry points exported by the Android `libapp-lib` (cpp/android/popopx-api.c). */
private object PopopxPresetNodesJni {
  external fun nativeSmpPresetNodes(): ByteArray?
  external fun nativeXftpPresetNodes(): ByteArray?
}

actual object PopopxPresetNodes {
  actual fun smp(): List<String> =
    popopxPresetNodesRead("smp") { PopopxPresetNodesJni.nativeSmpPresetNodes() }

  actual fun xftp(): List<String> =
    popopxPresetNodesRead("xftp") { PopopxPresetNodesJni.nativeXftpPresetNodes() }

  actual fun smpPins(): Map<String, String> =
    popopxPresetNodePinsRead("smp") { PopopxPresetNodesJni.nativeSmpPresetNodes() }
}
