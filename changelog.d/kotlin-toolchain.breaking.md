- Every klib's `unique_name` is now `org.meshtastic:mqtt-client-<module>` instead of
  `MQTTastic-Client-KMP:<module>`. Source consumers recompile as before; a prebuilt Native klib
  compiled against an earlier release fails to link with `IrLinkageError` until it is rebuilt.
