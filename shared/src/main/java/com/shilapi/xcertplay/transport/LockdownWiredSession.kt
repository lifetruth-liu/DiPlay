package com.shilapi.xcertplay.transport

/** Re-pair only when the iPhone explicitly rejects the saved pairing record. */
internal inline fun LockdownCarKitClient.openWiredSession(
    label: String,
    saved: LockdownPairRecord?,
    pair: () -> LockdownPairRecord,
    onRejection: (String) -> Unit,
    beforeOpen: () -> Unit,
): BlockingDuplexByteStream {
    val record = saved ?: pair()
    beforeOpen()
    try {
        return open(record, label)
    } catch (error: Exception) {
        if (saved == null) throw error
        val rejection = generateSequence<Throwable>(error) { it.cause }.mapNotNull { cause ->
            listOf("InvalidPairRecord", "InvalidHostID").firstOrNull {
                cause.message.orEmpty().contains(it, ignoreCase = true)
            }
        }.firstOrNull() ?: throw error
        onRejection(rejection)
        return open(pair(), label)
    }
}
