package chat.popopx.common.profile

// The two in-process facts `ProfileReaderHost` keeps on iOS, for the same reasons:
//
//   burned keys   the burn path calls `forgetRead`, after which `readState` answers Unread again — without this
//                 ledger the card would grow its "not opened yet" door back within the same session. Nothing is
//                 promised across launches: the DB row deletion is the durable half.
//   session       one reader window at a time; a second tap while a card is open is refused with a sentence.

object PopopxProfileBurnLedger {
  private val burned = HashSet<String>()
  private val lock = Any()

  private fun storageKey(chatId: Long, itemId: Long): String = "$chatId:$itemId"

  fun isBurned(chatId: Long, itemId: Long): Boolean =
    synchronized(lock) { burned.contains(storageKey(chatId, itemId)) }

  fun markBurned(chatId: Long, itemId: Long) {
    synchronized(lock) { burned.add(storageKey(chatId, itemId)) }
  }
}

object PopopxProfileReaderSession {
  @Volatile
  var isPresented: Boolean = false
}
