package ui.components

/**
 * Text in an open cell or field that is not what it holds. [data] is what entering it would give, null while the
 * text makes nothing that can be used.
 */
class UnenteredText<out T : Any>(val data: T?) {
    fun <R : Any> map(change: (T) -> R?): UnenteredText<R> = UnenteredText(data?.let(change))
}
