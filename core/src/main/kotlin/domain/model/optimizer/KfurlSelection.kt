package domain.model.optimizer

/**
 * Which KFURL table the Optimizer reads. The definition file may hold the same table twice (the 551M
 * XDF has two at one address, one with half the scale of the other); MxT does not guess between them: the table
 * the car's setup assigns is used, a single definition is used, and two or more with none assigned leave
 * the PLSOL and VE checks unjudged.
 */
sealed interface KfurlSelection<out T> {
    /** The car's setup names this table. */
    data class Assigned<T>(val chosen: T) : KfurlSelection<T>

    /** The definition file holds one KFURL. */
    data class Single<T>(val chosen: T) : KfurlSelection<T>

    /** The definition file holds no KFURL: the scalar setting is used, as before. */
    data object NoneDefined : KfurlSelection<Nothing>

    /** [count] definitions and none assigned. */
    data class DefinedTwice(val count: Int) : KfurlSelection<Nothing>

    val table: T? get() = when (this) {
        is Assigned -> chosen
        is Single -> chosen
        else -> null
    }

    val definedTwice: Boolean get() = this is DefinedTwice

    companion object {
        fun <T> of(candidates: List<T>, assigned: T?): KfurlSelection<T> = when {
            assigned != null && assigned in candidates -> Assigned(assigned)
            candidates.isEmpty() -> NoneDefined
            candidates.size == 1 -> Single(candidates.single())
            else -> DefinedTwice(candidates.size)
        }
    }
}
