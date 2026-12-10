package chat.popopx.common.platform

/**
 * Durable operational log for flows whose failures otherwise leave no trace in a packaged app:
 * desktop `Log.e` is stdout, which a Finder launch discards, so a mint rollback lived only as a
 * generic on-screen line. The desktop entry point installs a sink that appends to the crash log
 * file; every other target (and tests) leaves the sink unset and only pays the [Log.e] line.
 *
 * Messages must never carry secrets: counts, error classes and stage names only.
 */
object PopopxOpsLog {
  private var sink: ((String) -> Unit)? = null

  fun install(sink: ((String) -> Unit)?) {
    this.sink = sink
  }

  fun log(message: String) {
    Log.e(TAG, "ops: $message")
    runCatching { sink?.invoke(message) }
  }
}
