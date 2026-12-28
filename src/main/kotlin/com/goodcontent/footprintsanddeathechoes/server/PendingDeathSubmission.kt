package com.goodcontent.footprintsanddeathechoes.server

/** A failed validation is not authority to consume a pending capture. */
internal inline fun <K, V : Any, R> validateAndConsumeCapture(pending: java.util.concurrent.ConcurrentMap<K, V>,
                                                          key: K, validate: (V) -> R): R {
    val capture = pending[key] ?: throw IllegalArgumentException("death echo request is absent or expired")
    val accepted = validate(capture)
    require(pending.remove(key, capture)) { "death echo request was already consumed" }
    return accepted
}
